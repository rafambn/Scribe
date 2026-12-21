plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinSerialization)
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":scribe-slf4j"))
}

application {
    mainClass = "com.rafambn.scribe.benchmarks.MainKt"
}
