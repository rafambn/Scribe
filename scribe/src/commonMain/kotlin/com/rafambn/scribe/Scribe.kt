package com.rafambn.scribe

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Independent structured log writer that creates [Scroll]s and dispatches [Entry] snapshots to configured archivists.
 *
 * Create an object that extends this type and override its configuration:
 *
 * ```
 * object AppScribe : Scribe() {
 *     override val bufferCapacity = 1_024
 *     override val bufferOverflow = BufferOverflow.DROP_OLDEST
 *     override val archivists = listOf<Archivist>(Archivist { entry -> println(entry) })
 * }
 * ```
 */
@OptIn(ExperimentalAtomicApi::class)
abstract class Scribe {
    /**
     * Archivists receiving structured logs emitted by this instance.
     *
     * Read once, on the first sealed entry or [hire], to give each archivist its own buffer.
     */
    protected open val archivists: List<Archivist> = emptyList()

    /** Maximum number of entries waiting in the private buffer of each archivist. */
    protected open val bufferCapacity: Int = 1_024

    /** Overflow behavior used when the private buffer of an archivist is full. */
    protected open val bufferOverflow: BufferOverflow = BufferOverflow.DROP_OLDEST

    /**
     * Callback invoked when a field cannot be serialized, an archivist fails to write, a full buffer drops entries,
     * or JVM shutdown times out.
     *
     * It may run on any thread, including the one that is logging. Avoid logging to this same instance from it,
     * because a repeated failure would call it again.
     */
    protected open val onError: ((ScribeError) -> Unit)? = { println(it) }

    /**
     * Fields copied into every [Scroll] created by this instance.
     */
    protected open val imprint: Map<String, JsonElement> = emptyMap()

    /**
     * Optional lifecycle enrichment for scrolls created by this instance.
     */
    protected open val margins: Margin? = null

    /**
     * Optional uncaught exception callback.
     *
     * It is registered on the first [hire] and unregistered during [retire].
     * Although configured on an instance, uncaught exception handling is a
     * platform-global hook and should normally be owned by the application.
     */
    protected open val onIgnition: ((Throwable) -> Unit)? = null

    private val queues: List<ArchivistQueue> by lazy {
        archivists.map { archivist ->
            ArchivistQueue(archivist, bufferCapacity, bufferOverflow, ownedScope, processingEnabled, ::reportError)
        }
    }
    private val ownedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val intakeOpen = AtomicBoolean(true)
    private val processingEnabled = MutableStateFlow(false)
    private val retiring = AtomicBoolean(false)
    private val ignitionRegistration = AtomicReference<(() -> Unit)?>(null)
    private val ignitionRegistrationInFlight = AtomicBoolean(false)
    private val retirementCompleted = CompletableDeferred<Unit>()
    private val processorJob: Job by lazy {
        ownedScope.launch {
            try {
                coroutineScope {
                    queues.forEach { queue -> launch { queue.deliver() } }
                }
            } finally {
                processingEnabled.value = false
            }
        }
    }

    /** Whether new entries are currently accepted into the private buffer. */
    val isIntakeOpen: Boolean
        get() = intakeOpen.load() && !retiring.load()

    /** Whether buffered entries are currently being processed. */
    val isProcessing: Boolean
        get() = processingEnabled.value

    /**
     * Starts or resumes delivery from this instance's private buffer.
     *
     * Entries can be accepted before this method is called. Calling this method while processing
     * is already active has no effect. After [dismiss], this method resumes processing.
     */
    fun hire() {
        require(queues.isNotEmpty()) { "At least one archivist is required." }
        check(!retiring.load()) { "This Scribe has been retired." }
        val exceptionHandler = onIgnition
        if (exceptionHandler != null) {
            while (ignitionRegistration.load() == null) {
                check(!retiring.load()) { "This Scribe has been retired." }
                if (!ignitionRegistrationInFlight.compareAndSet(false, true)) {
                    continue
                }

                try {
                    val uninstall = registerGlobalIgnitionHandler(exceptionHandler)
                    if (ignitionRegistration.compareAndSet(null, uninstall)) {
                        if (retiring.load()) {
                            removeIgnitionRegistration()
                            check(!retiring.load()) { "This Scribe has been retired." }
                        }
                    } else {
                        uninstall()
                    }
                } finally {
                    ignitionRegistrationInFlight.store(false)
                }
            }
        }

        val processor = processorJob
        check(!retiring.load()) { "This Scribe has been retired." }
        processingEnabled.value = true
        check(!retiring.load()) { "This Scribe has been retired." }
        if (processor.isCompleted) {
            processingEnabled.value = false
            error("The Scribe processor has terminated and cannot be restarted.")
        }
        check(!retiring.load()) { "This Scribe has been retired." }
    }

    /** Allows new entries to be accepted into the private buffer. */
    fun openIntake() {
        check(!retiring.load()) { "This Scribe has been retired." }
        intakeOpen.store(true)
    }

    /** Stops accepting new entries without changing processing of entries already buffered. */
    fun closeIntake() {
        intakeOpen.store(false)
    }

    /**
     * Creates a new scroll, optionally with a custom unique [id].
     *
     * @param id optional custom scroll id. When null, a unique id is generated.
     */
    fun newScroll(id: String? = null): Scroll {
        val resolvedId = id ?: newScrollId()
        val scroll = mutableMapOf<String, JsonElement>()
        scroll["scroll_id"] = JsonPrimitive(resolvedId)
        imprint.forEach { (key, value) ->
            scroll[key] = value
        }
        margins?.header(scroll)
        return scroll
    }

    /**
     * Cooperatively pauses delivery, preserving queued entries.
     * Intake remains independently controlled by [openIntake] and [closeIntake]. Call [hire] to
     * resume processing. Has no effect once [retire] has started.
     */
    fun dismiss() {
        if (retiring.load()) return
        processingEnabled.value = false
        if (retiring.load()) processingEnabled.value = true
    }

    /**
     * Permanently closes intake, drains every accepted entry, and releases the owned runtime.
     * This is the terminal lifecycle operation; neither intake nor processing can restart afterward.
     */
    suspend fun retire() {
        val callerJob = currentCoroutineContext()[Job]
        check(!isProcessorFamily(processorJob, callerJob)) {
            "retire() cannot be called from an archivist; request it from the lifecycle owner."
        }

        if (retiring.compareAndSet(expectedValue = false, newValue = true)) {
            intakeOpen.store(false)
            removeIgnitionRegistration()
            processingEnabled.value = true
            queues.forEach { it.close() }

            val processor = processorJob
            ownedScope.launch {
                try {
                    processor.join()
                    queues.forEach { it.reportDropped() }
                    retirementCompleted.complete(Unit)
                } catch (error: Throwable) {
                    retirementCompleted.completeExceptionally(error)
                } finally {
                    ownedScope.cancel()
                }
            }
        }

        retirementCompleted.await()
    }

    /**
     * Checks if the caller job is the processor itself or a descendant.
     * Traverses from caller up through parents to handle any nesting depth.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun isProcessorFamily(root: Job, target: Job?): Boolean {
        if (target == null) return false
        var current: Job? = target
        while (current != null) {
            if (current === root) return true
            current = current.parent
        }
        return false
    }

    internal fun applyFooter(scroll: Scroll) {
        margins?.footer(scroll)
    }

    internal fun reportSerializationErrors(scroll: Scroll) {
        val errors = scroll.remove(SERIALIZATION_ERRORS_KEY) as? JsonObject ?: return
        val scrollId = (scroll["scroll_id"] as? JsonPrimitive)?.content
        errors.forEach { [field, message] ->
            val value = scroll[field]
            val replaced = value != null && value != SERIALIZATION_ERROR
            if (message is JsonPrimitive && !replaced) {
                reportError(ScribeError.SerializationFailed(scrollId, field, message.content))
            }
        }
    }

    internal fun enqueue(entry: Entry) {
        if (isIntakeOpen) queues.forEach { it.offer(entry) }
    }

    private fun removeIgnitionRegistration() {
        while (true) {
            val uninstall = ignitionRegistration.load() ?: return
            if (ignitionRegistration.compareAndSet(uninstall, null)) {
                uninstall()
                return
            }
        }
    }

    /** Delivers [error] to [onError], ignoring callback failures to keep logging alive. */
    protected fun reportError(error: ScribeError) {
        try {
            onError?.invoke(error)
        } catch (_: Throwable) {
            return
        }
    }
}
