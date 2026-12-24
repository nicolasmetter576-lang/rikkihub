import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("rikkihub.jvm.library")
    alias(libs.plugins.kotlin.serialization)
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
    compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
}

dependencies {
    // okhttp
    api(libs.okhttp)
    api(libs.okhttp.sse)

    // kotlinx
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}
