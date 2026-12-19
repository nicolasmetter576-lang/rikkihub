package me.rerere.rikkihub.data.creator

import android.content.Context
import android.system.Os
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.files.BuiltinSkillPublisher
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.SkillFrontmatterParser
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.files.listSkillDirs
import me.rerere.rikkihub.data.files.writeSkillFileTextAtomically
import me.rerere.rikkihub.data.management.adapters.skills.SkillCollections
import me.rerere.rikkihub.data.management.adapters.skills.SkillStoreOp
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.common.ReadSet
import me.rerere.rikkihub.data.management.common.ReadSetEntry
import me.rerere.rikkihub.data.management.common.RetentionNote
import me.rerere.rikkihub.data.management.common.RiskLevel
import me.rerere.rikkihub.data.management.coordinator.PlannedMutation
import me.rerere.rikkihub.data.management.ports.SettingsRestoreOp
import me.rerere.rikkihub.data.management.ports.SkillsManagementPort
import me.rerere.rikkihub.data.management.ports.StoreKind
import me.rerere.rikkihub.data.management.ports.StoreOperationCodec
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import kotlin.uuid.Uuid

@Serializable
internal data class SkillUndo private constructor(
    private val sessionId: String,
    private val operation: SkillStoreOp,
    private val directory: String,
    private val enabledBefore: Set<String>,
    private val targetEnabledBefore: Set<String>,
    private val createdParents: List<String>,
    private val replacedFile: Boolean,
) {
    @Serializable
    private data class Restored(val path: String, val identity: String, val relocated: Boolean)

    companion object {
        // A directory survives both an atomic file replacement and a skill rename. Keep its identity
        // outside the skill contents, including when restoring a deleted tree from a private copy.
        private const val IDENTITY = "user.rikkihub.skill"

        private fun File.marker() = runCatching { Os.getxattr(path, IDENTITY).decodeToString() }.getOrNull()

        private fun File.identity(): String = marker()
            ?: Files.readAttributes(toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()?.toString() ?: name

        private fun File.setMarker(value: String) {
            runCatching { Os.setxattr(path, IDENTITY, value.encodeToByteArray(), 0) }
        }

        private fun File.writeRecord(text: String) {
            val temp = File(parentFile, "$name.tmp")
            temp.outputStream().use { output ->
                output.write(text.encodeToByteArray())
                output.fd.sync()
            }
            Files.move(temp.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }

        private fun File.child(path: String): File {
            val file = resolve(path).absoluteFile.normalize()
            check(file.startsWith(this) && file != this && file.canonicalFile == file) { "Invalid skill path: $path" }
            return file
        }

        private fun File.skillName(): String? {
            val header = resolve("SKILL.md")
            if (!Files.isRegularFile(header.toPath(), NOFOLLOW_LINKS)) return null
            return SkillFrontmatterParser.parse(header.readText())["name"]
        }

        private fun backup(source: File, destination: File) {
            Files.walk(source.toPath()).use { paths ->
                paths.forEach { path ->
                    val target = destination.resolve(source.toPath().relativize(path).toString())
                    if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                            target.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
                        }
                    } else Files.copy(path, target.toPath(), NOFOLLOW_LINKS)
                }
            }
            if (source.isDirectory) source.marker()?.let { destination.setMarker(it) }
        }

        fun capture(context: Context, proposal: Proposal, folder: File, settings: Settings): SkillUndo {
            val op = proposal.steps.map { StoreOperationCodec.decode(it.opJson) }
                .single { it.store == StoreKind.USER_FILES } as SkillStoreOp
            val files = context.filesDir.canonicalFile
            return BuiltinSkillPublisher.locked(files) {
                val root = files.child(FileFolders.SKILLS)
                val original = folder.resolve("previous")
                var name: String? = null
                var targetName: String? = null
                val createdParents = mutableListOf<String>()
                fun trackParents(dir: File, target: File) {
                    var parent = target.parentFile
                    while (parent != null && parent != dir && !parent.exists()) {
                        createdParents += parent.relativeTo(dir).invariantSeparatorsPath
                        parent = parent.parentFile
                    }
                }
                val directory = when (op) {
                    is SkillStoreOp.PublishTree -> {
                        name = op.objectRefs.single().id.removePrefix("skill:")
                        op.dirName
                    }
                    is SkillStoreOp.PutFile -> {
                        val dir = root.child(op.dirName)
                        val file = dir.child(op.path)
                        if (file.isFile) backup(file, original)
                        trackParents(dir, file)
                        op.dirName
                    }
                    is SkillStoreOp.DeleteFile -> {
                        val file = root.child(op.dirName).child(op.path)
                        backup(if (op.summaryKey == "skill.rmdir") file.parentFile!! else file, original)
                        op.dirName
                    }
                    is SkillStoreOp.RenamePath -> {
                        val dir = root.child(op.dirName)
                        trackParents(dir, dir.child(op.toPath))
                        op.dirName
                    }
                    is SkillStoreOp.DeleteTree -> {
                        name = op.effectiveName
                        backup(root.child(op.dirName), original)
                        op.dirName
                    }
                    is SkillStoreOp.RenameSkillTree -> {
                        name = op.objectRefs.first().id.removePrefix("skill:")
                        targetName = op.newName
                        op.toDir
                    }
                    is SkillStoreOp.CascadeEnabledSkillsRename -> error("Missing skill tree operation")
                }
                fun owners(raw: String?): Set<String> {
                    if (raw == null) return emptySet()
                    val key = SkillManager.userKey(raw)
                    return settings.assistants.filter { key in it.enabledSkills }.mapTo(mutableSetOf()) { it.id.toString() }
                }
                SkillUndo(proposal.sessionId, op, directory, owners(name), owners(targetName), createdParents,
                    replacedFile = op is SkillStoreOp.PutFile && original.isFile)
            }
        }
    }

    fun recordApplied(context: Context, folder: File) {
        val record = folder.resolve("identity")
        if (record.isFile && record.length() > 0) return
        val files = context.filesDir.canonicalFile
        BuiltinSkillPublisher.locked(files) {
            val root = files.child(FileFolders.SKILLS)
            val dir = when (operation) {
                is SkillStoreOp.DeleteTree -> folder.resolve("previous")
                is SkillStoreOp.PublishTree -> {
                    val name = operation.objectRefs.single().id.removePrefix("skill:")
                    // The publisher can choose a different directory if a draft arrived after planning.
                    root.child(directory).takeIf { it.skillName() == name }
                        ?: listSkillDirs(root).single { it.skillName() == name }
                }
                else -> root.child(directory)
            }
            if (dir.marker() == null) dir.setMarker(Uuid.random().toString())
            record.writeRecord(dir.identity())
        }
    }

    private fun locate(root: File, folder: File): File? {
        val identity = folder.resolve("identity").readText()
        val expected = root.child(directory)
        return expected.takeIf { it.isDirectory && it.identity() == identity }
            ?: listSkillDirs(root).firstOrNull { it.identity() == identity }
    }

    fun editedCreation(context: Context, folder: File): Boolean {
        if (operation !is SkillStoreOp.PublishTree && (operation !is SkillStoreOp.PutFile || replacedFile)) return false
        val files = context.filesDir.canonicalFile
        return BuiltinSkillPublisher.locked(files) {
            locate(files.child(FileFolders.SKILLS), folder)?.let { editedCreation(it) } ?: false
        }
    }

    private fun editedCreation(dir: File): Boolean = when (operation) {
        is SkillStoreOp.PublishTree -> !dir.matches(operation.files)
        is SkillStoreOp.PutFile -> {
            val file = dir.child(operation.path)
            if (operation.summaryKey == "skill.mkdir") {
                val created = file.parentFile!!
                created.exists() && !created.matches(mapOf(".keep" to ""))
            } else !replacedFile && file.exists() && !file.sameBytes(operation.content)
        }
        else -> false
    }

    fun restoredPath(folder: File): String? = folder.resolve("restored").takeIf { it.isFile }?.let {
        JsonInstant.decodeFromString<Restored>(it.readText()).takeIf { result -> result.relocated }?.path
    }

    suspend fun restore(context: Context, runtime: ManagementRuntime, folder: File, confirmed: Boolean): Boolean {
        val files = context.filesDir.canonicalFile
        val root = files.child(FileFolders.SKILLS)
        val saved = folder.resolve("previous")
        val removed = folder.resolve("removed")
        val op = operation
        val dir = BuiltinSkillPublisher.locked(files) { locate(root, folder) }
        if (op is SkillStoreOp.DeleteTree) {
            val restored = BuiltinSkillPublisher.locked(files) {
                dir ?: run {
                    check(listSkillDirs(root).none { it.skillName() == op.effectiveName }) {
                        context.getString(R.string.configuration_skill_occupied, op.effectiveName)
                    }
                    moveBack(root, folder, saved, root.child(directory))
                }
            }
            try {
                restoreBindings(runtime, op.effectiveName, add = true)
            } catch (e: Exception) {
                if (dir == null) BuiltinSkillPublisher.locked(files) {
                    Files.move(restored.toPath(), folder.resolve("rolled-back-${Uuid.random()}").toPath())
                }
                throw e
            }
            return true
        }
        if (dir == null && op is SkillStoreOp.PublishTree) {
            removed.skillName()?.let { name ->
                if (listSkillDirs(root).none { it.skillName() == name }) restoreBindings(runtime, name, add = false)
            }
            return true
        }
        checkNotNull(dir) { context.getString(R.string.configuration_skill_missing, directory) }
        if (op is SkillStoreOp.RenameSkillTree) {
            restoreName(context, runtime, dir, op, folder)
            return true
        }
        var deletedName: String? = null
        val done = BuiltinSkillPublisher.locked(files) {
            if (!confirmed && editedCreation(dir)) return@locked false
            when (op) {
                is SkillStoreOp.PublishTree -> {
                    deletedName = dir.skillName()
                    Files.move(dir.toPath(), removed.toPath())
                }
                is SkillStoreOp.PutFile -> {
                    val file = dir.child(op.path)
                    if (replacedFile) {
                        moveBack(root, folder, saved, file)
                    } else if (op.summaryKey == "skill.mkdir") {
                        val created = file.parentFile!!
                        if (created.exists()) Files.move(created.toPath(), removed.toPath())
                    } else if (file.exists()) Files.move(file.toPath(), removed.toPath())
                }
                is SkillStoreOp.DeleteFile -> {
                    val file = dir.child(op.path)
                    val target = if (op.summaryKey == "skill.rmdir") file.parentFile!! else file
                    moveBack(root, folder, saved, target)
                }
                is SkillStoreOp.RenamePath -> moveBack(root, folder, dir.child(op.toPath), dir.child(op.fromPath))
                is SkillStoreOp.DeleteTree, is SkillStoreOp.RenameSkillTree,
                is SkillStoreOp.CascadeEnabledSkillsRename -> error("Unexpected skill operation")
            }
            createdParents.forEach { path -> dir.child(path).takeIf { it.isDirectory }?.delete() }
            true
        }
        val name = deletedName
        if (name != null && (name == "rikkihub-creator" ||
                listSkillDirs(files.child(FileFolders.BUILTIN_SKILLS)).none { it.skillName() == name })) {
            try {
                restoreBindings(runtime, name, add = false)
            } catch (e: Exception) {
                BuiltinSkillPublisher.locked(files) { Files.move(removed.toPath(), dir.toPath()) }
                throw e
            }
        }
        return done
    }

    private fun available(target: File, isDirectory: Boolean): File {
        if (!Files.exists(target.toPath(), NOFOLLOW_LINKS)) return target
        val extension = if (isDirectory || target.nameWithoutExtension.isEmpty()) ""
            else target.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        val base = target.name.removeSuffix(extension)
        val skillDir = operation is SkillStoreOp.RenameSkillTree || operation is SkillStoreOp.DeleteTree
        return generateSequence(2) { it + 1 }
            .map { number ->
                val suffix = "-$number$extension"
                val stem = if (skillDir) base.take(64 - suffix.length).trimEnd { it.isHighSurrogate() } else base
                File(target.parentFile, stem + suffix)
            }
            .first { !Files.exists(it.toPath(), NOFOLLOW_LINKS) }
    }

    private fun moveBack(root: File, folder: File, from: File, desired: File): File {
        val record = folder.resolve("restored")
        if (record.isFile) {
            val prior = JsonInstant.decodeFromString<Restored>(record.readText())
            val target = root.child(prior.path)
            if (target.exists() && target.identity() == prior.identity) return target
        }
        val target = if (replacedFile && !desired.isDirectory) desired else available(desired, from.isDirectory)
        target.parentFile!!.mkdirs()
        // Publish a copy. The sole before-image stays private until the result itself is durable.
        val staging = if (operation is SkillStoreOp.RenamePath) from else folder.resolve("publish-${Uuid.random()}")
        try {
            if (operation is SkillStoreOp.PutFile && operation.path == "SKILL.md" && desired.isFile) {
                // A file edit never renames the skill. Keep a later rename and its assistant bindings.
                val original = from.readBytes()
                val before = original.decodeToString()
                val current = desired.readText()
                val name = SkillFrontmatterParser.parse(current)["name"]
                if (name != null && name != SkillFrontmatterParser.parse(before)["name"]) {
                    val range = SkillFrontmatterParser.nameRange(before)
                    val start = before.substring(0, range.first).encodeToByteArray().size
                    val end = start + before.substring(range).encodeToByteArray().size
                    staging.outputStream().use { output ->
                        output.write(original, 0, start)
                        output.write(current.substring(SkillFrontmatterParser.nameRange(current)).encodeToByteArray())
                        output.write(original, end, original.size - end)
                        output.fd.sync()
                    }
                } else backup(from, staging)
            } else if (staging != from) backup(from, staging)
            record.writeRecord(JsonInstant.encodeToString(Restored(
                target.relativeTo(root).invariantSeparatorsPath, staging.identity(), target != desired,
            )))
            if (replacedFile && target == desired) Files.move(staging.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            else Files.move(staging.toPath(), target.toPath())
        } finally {
            if (staging != from && staging.exists()) WorkspaceSafeDelete.deleteTreeNoFollow(staging)
        }
        return target
    }

    private fun File.sameBytes(text: String): Boolean {
        if (!Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) return false
        val bytes = text.encodeToByteArray()
        return length() == bytes.size.toLong() && readBytes().contentEquals(bytes)
    }

    private fun File.matches(expected: Map<String, String>): Boolean {
        val entries = expected.keys.toMutableSet()
        for (path in expected.keys) {
            var parent = File(path).parentFile
            while (parent != null) {
                entries += parent.invariantSeparatorsPath
                parent = parent.parentFile
            }
        }
        return Files.walk(toPath()).use { stream ->
            stream.allMatch { path ->
                val file = path.toFile()
                val relative = file.relativeTo(this).invariantSeparatorsPath
                relative == "" || entries.remove(relative) &&
                    (expected[relative]?.let { file.sameBytes(it) } ?: Files.isDirectory(path, NOFOLLOW_LINKS))
            } && entries.isEmpty()
        }
    }

    private suspend fun restoreBindings(runtime: ManagementRuntime, name: String, add: Boolean) {
        val key = SkillManager.userKey(name)
        val snapshot = runtime.settingsPort.atomicSettingsSnapshot()
        val changes = buildMap {
            for (assistant in snapshot.settings.assistants) {
                val id = assistant.id.toString()
                val skills = assistant.enabledSkills
                if (add && id in enabledBefore && key !in skills) put(id, skills + key)
                if (!add && id !in enabledBefore && key in skills) put(id, skills - key)
            }
        }
        if (changes.isEmpty()) return
        val ref = Uuid.random().toString()
        val bindings = JsonObject(mapOf(SkillCollections.BINDINGS to JsonInstant.encodeToJsonElement(changes)))
        runtime.settingsPort.mutateCaptured(
            listOf(SettingsRestoreOp(ref, changes.keys.map { ObjectRef(ManagementDomain.ASSISTANT, it) })),
            listOf(ReadSetEntry.Collection(SkillCollections.BINDINGS, snapshot.collections.getValue(SkillCollections.BINDINGS))),
            "config:undo:$ref", mapOf(ref to bindings),
        )
    }

    private suspend fun restoreName(
        context: Context,
        runtime: ManagementRuntime,
        dir: File,
        op: SkillStoreOp.RenameSkillTree,
        folder: File,
    ) {
        val original = op.objectRefs.first().id.removePrefix("skill:")
        val current = checkNotNull(dir.skillName()) { context.getString(R.string.configuration_skill_missing, dir.name) }
        val root = dir.parentFile!!
        val destination = if (current == original || dir.name == op.fromDir) dir
            else available(root.child(op.fromDir), isDirectory = true)
        if (current != original) {
            check(listSkillDirs(root).none { it.skillName() == original }) {
                context.getString(R.string.configuration_skill_occupied, original)
            }
            val source = Provenance(sessionId, "config:undo:${Uuid.random()}", Uuid.random().toString())
            val before = ObjectRef(ManagementDomain.USER_SKILL, "skill:$current")
            val after = ObjectRef(ManagementDomain.USER_SKILL, "skill:$original")
            val header = dir.child("SKILL.md").readText()
            val inverse = SkillStoreOp.RenameSkillTree(
                dir.name, destination.name, original, listOf(before, after),
                originalNameToken = header.substring(SkillFrontmatterParser.nameRange(header)),
                originalDigest = SkillsManagementPort.sha256(header.encodeToByteArray()),
            )
            val snapshot = runtime.settingsPort.atomicSettingsSnapshot()
            val from = SkillManager.userKey(current)
            val to = SkillManager.userKey(original)
            val bindings = buildMap {
                for (assistant in snapshot.settings.assistants) {
                    val id = assistant.id.toString()
                    val skills = assistant.enabledSkills
                    val keep = current == op.newName && id in targetEnabledBefore
                    val restored = when {
                        from in skills && !keep -> skills.mapTo(linkedSetOf()) { if (it == from) to else it }
                        id in enabledBefore -> skills + to
                        else -> skills
                    }
                    if (restored != skills) put(id, restored)
                }
            }
            val refs = bindings.keys.map { ObjectRef(ManagementDomain.ASSISTANT, it) }
            val cascade = if (bindings.isEmpty()) null else {
                val ref = "skill-undo-${Uuid.random()}"
                val body = JsonObject(mapOf(SkillCollections.BINDINGS to JsonInstant.encodeToJsonElement(bindings)))
                val stored = runtime.store.store(ref, body.toString().encodeToByteArray(), containsSecrets = true)
                check(stored.encrypted && !stored.incomplete)
                SettingsRestoreOp(ref, refs)
            }
            val readSet = ReadSet(listOf(
                ReadSetEntry.Object(before, checkNotNull(runtime.skillsPort.currentToken(before))),
                ReadSetEntry.Collection(SkillCollections.CATALOG, runtime.skillsPort.collectionToken(SkillCollections.CATALOG)),
                ReadSetEntry.Collection(SkillCollections.BINDINGS, snapshot.collections.getValue(SkillCollections.BINDINGS)),
            ))
            val plan = PlannedMutation(readSet, listOfNotNull(inverse, cascade), emptyList(), RiskLevel.HIGH,
                RetentionNote(), refs, false, emptyMap())
            val undo = runtime.proposals.previewPlan(ManagementDomain.USER_SKILL, "{}", plan, source)
            val result = runtime.applyConfiguration(undo)
            check(result.status == ProposalStatus.APPLIED) { result.statusReason ?: result.status.name }
        }
        if (destination.name != op.fromDir) {
            folder.resolve("restored").writeRecord(JsonInstant.encodeToString(Restored(destination.name, destination.identity(), true)))
        }
        val token = op.originalNameToken ?: return
        val header = destination.child("SKILL.md")
        val text = header.readText()
        val restored = text.replaceRange(SkillFrontmatterParser.nameRange(text), token)
        if (restored != text) check(writeSkillFileTextAtomically(header, restored)) {
            context.getString(R.string.configuration_skill_write_failed, header.name)
        }
    }
}
