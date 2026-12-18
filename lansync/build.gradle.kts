plugins {
    id("rikkihub.jvm.library")
}

tasks.withType<Test>().configureEach {
    val configured = providers.environmentVariable("LANSYNC_SYNCTHING").orNull
    val binary = file(configured ?: "../../../debug-artifacts/lansync/dist/syncthing-linux-amd64-v2.1.7/syncthing")
    // A cached run without the integration fixture must not satisfy a run with it.
    val available = binary.isFile && binary.canExecute()
    inputs.property("syncthingAvailable", available)
    if (available) {
        inputs.file(binary).withPathSensitivity(PathSensitivity.NONE)
        val version = providers.exec { commandLine(binary, "--version") }.standardOutput.asText
        doFirst {
            val actual = version.get().trim().removePrefix("syncthing ").substringBefore(' ')
            check(actual == "v2.1.7") {
                "Expected Syncthing v2.1.7, got $actual. Set LANSYNC_SYNCTHING to the test binary."
            }
        }
    } else {
        logger.lifecycle("Syncthing integration cases will be skipped. Set LANSYNC_SYNCTHING to v2.1.7.")
    }
}

dependencies {
    implementation(libs.bcprov.jdk18on)
    implementation(libs.bcpkix.jdk18on)
    implementation(libs.bctls.jdk18on)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.serialization.json)
}
