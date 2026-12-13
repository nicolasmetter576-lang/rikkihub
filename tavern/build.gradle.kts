import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.ZipFile
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
    id("rikkihub.jvm.library")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.jtokkit)
    implementation(libs.quickjs)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}

// Keep the original ranks, but decode the Base64 vocabulary once at build time.
@CacheableTask
abstract class PackCl100k : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceJar: RegularFileProperty

    @get:OutputFile
    abstract val dictionary: RegularFileProperty

    @TaskAction
    fun pack() {
        val lengths = ByteArrayOutputStream()
        val words = ByteArrayOutputStream()
        ZipFile(sourceJar.get().asFile).use { jar ->
            val entry = jar.getEntry("com/knuddels/jtokkit/cl100k_base.tiktoken")
            jar.getInputStream(entry).bufferedReader().forEachLine { line ->
                val space = line.indexOf(' ')
                val token = Base64.getDecoder().decode(line.substring(0, space))
                check(line.substring(space + 1).toInt() == lengths.size() && token.size in 1..255) {
                    "Unexpected cl100k_base vocabulary at rank ${lengths.size()}"
                }
                lengths.write(token.size)
                words.write(token)
            }
        }
        DataOutputStream(dictionary.get().asFile.outputStream().buffered()).use { out ->
            out.writeInt(lengths.size())
            out.writeInt(words.size())
            lengths.writeTo(out)
            words.writeTo(out)
        }
    }
}

val jtokkitJar = configurations.detachedConfiguration(libs.jtokkit.get()).apply {
    isTransitive = false
}
val packCl100k = tasks.register<PackCl100k>("packCl100k") {
    sourceJar.set(layout.file(jtokkitJar.elements.map { it.single().asFile }))
    dictionary.set(layout.buildDirectory.file("generated/tokenizer/rikkihub-cl100k.bpe"))
}

tasks.named<ProcessResources>("processResources") {
    from(packCl100k)
}
