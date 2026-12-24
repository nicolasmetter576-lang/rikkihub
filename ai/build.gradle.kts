import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("rikkihub.jvm.library")
    alias(libs.plugins.kotlin.serialization)
}

sourceSets {
    named("main") {
        java.srcDirs(
            rootDir.resolve("cc-disguise/src/main/java"),
            rootDir.resolve("claudelife/src/main/java"),
        )
    }
    named("test") {
        java.srcDirs(
            rootDir.resolve("cc-disguise/src/test/java"),
            rootDir.resolve("claudelife/src/test/java"),
        )
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
    compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
}

dependencies {
    implementation(project(":common"))
    implementation(libs.slf4j.api)

    // okhttp
    api(libs.okhttp)
    api(libs.okhttp.sse)
    api(libs.okhttp.logging)

    // kotlinx
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.datetime)

    // apache commons text (StringEscapeUtils in GoogleProvider)
    implementation(libs.commons.text)

    // tests
    testImplementation(libs.junit)
    testImplementation(libs.slf4j.simple)
}
