package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.ai.tools.QUBAGU_RULES_SKILL
import me.rerere.rikkihub.data.files.SkillFileEntry
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.files.filesForProjection
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * The assistant's enabled skills as a per-conversation folder bound at [GUEST_DIR], for CLI turns that
 * can read files but whose workspace does not mount `/skills` (or confines the chat to a FILES subdirectory).
 * The folder holds copies, so the agent never touches the skill library; it is refreshed before every turn.
 */
object CliSkills {
    const val GUEST_DIR = "/.rkskills"
    internal const val NATIVE_GUEST_DIR = "${AgyProfileStore.GUEST_DIR}/skills"
    private const val STATE_FILE = ".rikkihub-skills"

    /** One skill as it appears in the folder: [dir] is its folder name under [GUEST_DIR]. */
    data class Entry(val skill: SkillMetadata, val dir: String) {
        val guestPath get() = "$GUEST_DIR/$dir/SKILL.md"
    }

    /**
     * The enabled skills (a user skill wins over a builtin of the same name; the Qubagu rule pack is not a
     * readable skill) with distinct folder names, user skills first, as the prompt lists them.
     */
    fun layout(enabledSkills: Set<String>, allSkills: List<SkillMetadata>): List<Entry> {
        val taken = HashSet<String>()
        return allSkills.sortedBy { it.isBuiltin }.distinctBy { it.name }
            .filter { it.name in enabledSkills && it.name != QUBAGU_RULES_SKILL }
            .map { skill ->
                val base = skill.skillDir.name
                var dir = base
                var n = 2
                while (!taken.add(dir)) dir = "$base-${n++}"
                Entry(skill, dir)
            }
    }

    /**
     * Brings [dir] in line with [skills] (each with its files from [me.rerere.rikkihub.data.files.SkillManager.listSkillFiles]):
     * a skill folder is copied again only when a file's path or contents changed; folders of skills
     * no longer enabled are removed. [dir] itself is the bind target and is never removed.
     */
    fun sync(dir: File, skills: List<Pair<Entry, List<SkillFileEntry>>>) {
        val root = dir.toPath()
        Files.createDirectories(root)
        val stateFile = File(dir.parentFile, STATE_FILE)
        val previous = stateFile.takeIf { it.isFile }?.readLines()
            ?.mapNotNull { line -> line.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            ?.toMap().orEmpty()
        val wanted = LinkedHashMap<String, String>()
        for ((entry, files) in skills) {
            val stamp = fingerprint(files)
            wanted[entry.dir] = stamp
            val target = root.resolve(entry.dir)
            if (previous[entry.dir] == stamp && Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) continue
            CliHistory.deleteTree(target)
            for (file in files) {
                val to = target.resolve(file.path).normalize()
                if (!to.startsWith(target)) continue
                Files.createDirectories(to.parent)
                Files.copy(file.file.toPath(), to, StandardCopyOption.REPLACE_EXISTING)
            }
            Files.createDirectories(target)
        }
        Files.list(root).use { children ->
            children.toList().filter { it.fileName.toString() !in wanted }.forEach(CliHistory::deleteTree)
        }
        stateFile.writeText(wanted.entries.joinToString("") { "${it.key}\t${it.value}\n" })
    }

    /** Whether a tool call an agent asks permission for only reads inside [GUEST_DIR] (allowed without asking). */
    fun isSkillsRead(toolCall: JsonObject): Boolean =
        CliHistory.isReadInside(toolCall, GUEST_DIR) || CliHistory.isReadInside(toolCall, NATIVE_GUEST_DIR)

    internal fun files(entries: List<Entry>): List<Pair<Entry, List<SkillFileEntry>>> =
        entries.map { entry ->
            val files = entry.skill.filesForProjection(Int.MAX_VALUE)
            check(files.any { it.path == "SKILL.md" }) { "Skill changed: ${entry.skill.name}" }
            entry to files
        }

    internal fun fingerprint(files: List<SkillFileEntry>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        for (file in files.sortedBy { it.path }) {
            hash.update("${file.path}\u0000${file.size}\u0000".toByteArray())
            Files.newInputStream(file.file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val size = input.read(buffer)
                    if (size == -1) break
                    hash.update(buffer, 0, size)
                }
            }
        }
        return hash.digest().toHexString()
    }
}
