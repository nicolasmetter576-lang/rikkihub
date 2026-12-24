import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("rikkihub.jvm.library")
    application
    alias(libs.plugins.kotlin.serialization)
}

application {
    mainClass.set("me.rerere.rikkihub.desktop.DesktopMainKt")
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
    compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
}

tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("app/src/main/assets/html/mermaid.min.js")) {
        into("desktop-assets/html")
    }
    from(rootProject.file("app/src/main/assets/icons")) {
        into("desktop-assets/icons")
    }
}

dependencies {
    implementation(project(":ai"))
    implementation(project(":web"))
    implementation(project(":common"))
    implementation(project(":lansync"))

    implementation(libs.sqlite.jdbc)
    implementation(libs.slf4j.simple)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation("io.ktor:ktor-server-test-host:${libs.versions.ktor.get()}")
}
