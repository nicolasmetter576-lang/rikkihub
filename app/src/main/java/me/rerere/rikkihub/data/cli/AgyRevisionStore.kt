package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.utils.JsonInstant
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import me.rerere.ai.ui.UIMessage
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeDelete
import okio.ByteString.Companion.toByteString
import okio.ByteString.Companion.decodeBase64
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Only the conversation row can publish a completed revision to readers. */
internal class AgyRevisionStore(private val privateDir: File) {
    private fun parent(id: Uuid) = checked(checked(privateDir.canonicalFile, "agy-revisions"), id.toString())

    private fun root(id: Uuid, key: String): File {
        require(Uuid.parse(key).toString() == key)
        return checked(parent(id), key)
    }

    fun linux(id: Uuid, cli: ConversationCliSession): File =
        checked(resolve(id, cli).first, "linux").also { require(it.isDirectory) }

    fun window(id: Uuid, cli: ConversationCliSession): AgyWindow? = resolve(id, cli).second

    /** Use the same committed user steps as the editor, including entries still in the WAL. */
    fun userTurns(
        sourceLinux: File,
        sid: String,
        window: AgyWindow? = null,
        allowTrailingAppends: Boolean = false,
    ): Int {
        val root = sourceLinux.canonicalFile
        val data = AgyProfileStore.cliDataDir(root)
        val steps = AgyHistoryRewriter.mixedReplay(data, sid, allowTrailingAppends = allowTrailingAppends)
        if (window == null) return steps.count { it.explicitUser }
        val appended = steps.asSequence().drop(window.sealedSteps).count { it.explicitUser }
        val fullDir = root.parentFile?.let { File(it, "full") }
        val prefixTurns = if (fullDir != null && fullDir.isDirectory && !Files.isSymbolicLink(fullDir.toPath())) {
            AgyHistoryRewriter.mixedReplay(fullDir, sid).count { it.explicitUser }
        } else window.count / 2
        return prefixTurns + appended
    }

    /** Read the proof sealed during preparation. Never mint a new baseline from a later file. */
    fun replayProof(linux: File, sid: String): String {
        val dir = revision(linux, sid)
        val file = checked(dir, "replay.sha256")
        require(regular(file).st_size in 66..85)
        val proof = file.readText()
        verifyReplay(linux, sid, proof)
        return proof
    }

    fun verifyReplay(linux: File, sid: String, proof: String): List<Pair<Boolean, String>> =
        verified(linux, sid, proof, prefix = false).text

    /** Only the sealed prefix is proven. Appended steps never become evidence for an older turn. */
    fun verifyReplayPrefix(
        linux: File,
        sid: String,
        proof: String,
        allowTrailingAppends: Boolean = false,
    ): List<Pair<Boolean, String>> =
        verified(linux, sid, proof, prefix = true, allowTrailingAppends = allowTrailingAppends).text

    fun verified(
        linux: File,
        sid: String,
        proof: String,
        prefix: Boolean,
        allowTrailingAppends: Boolean = false,
    ): Replay {
        val binding = replayBinding(linux, sid)
        val steps = AgyHistoryRewriter.mixedReplay(
            AgyProfileStore.cliDataDir(linux),
            sid,
            allowTrailingAppends = allowTrailingAppends,
        )
        return binding.verify(proof, steps, prefix)
    }

    /** A cancelled send can persist just the question, or a partial answer. Never repeat the prompt. */
    fun stoppedTurn(
        linux: File,
        sid: String,
        proof: String?,
        cursor: AgyProfileStore.Companion.TranscriptCursor,
        prompt: String,
        displayedAnswer: String,
        expectedMedia: List<String> = emptyList(),
    ): Boolean {
        val data = AgyProfileStore.cliDataDir(linux)
        if (cursor.sessionId != sid) return false
        val delta = AgyProfileStore.transcriptSince(data, cursor) ?: return false
        val steps = AgyHistoryRewriter.mixedReplay(data, sid)
        val start = cursor.step + 1
        if (steps.size != start + delta.steps.size) return false
        if (proof != null) {
            if (start < ReplayBinding.physical(proof)) return false
            replayBinding(linux, sid).verify(proof, steps.take(start), prefix = true)
        }
        val turn = steps.drop(start)
        val question = turn.singleOrNull { it.explicitUser } ?: return false
        val body = question.payload.message(19) ?: return false
        val rendered = body.text(2).orEmpty()
        val bodyText = body.messages(3).joinToString("") { it.text(1).orEmpty() }
        val strippedPrompt = prompt.replace("\u200B", "").replace("\u2060", "")
        val textMatches = rendered == prompt || bodyText == prompt ||
            (strippedPrompt != prompt && (rendered == strippedPrompt || bodyText == strippedPrompt)) ||
            (prompt.isEmpty() && expectedMedia.isNotEmpty() && rendered.isEmpty() && bodyText.isEmpty())
        if (!textMatches) return false
        val media = body.messages(9)
        if (media.size != expectedMedia.size) return false
        val brainDir = File(data, "brain/$sid")
        for ((i, item) in media.withIndex()) {
            val expectedDigest = expectedMedia[i]
            if (expectedDigest.isEmpty()) continue
            val rawPath = item.text(5)
            val candidate = resolveSessionMediaFile(data, brainDir, rawPath)
            if (candidate != null) {
                val actual = runCatching { candidate.readBytes().toByteString().sha256().hex() }.getOrNull()
                if (actual != null && actual != expectedDigest) return false
            }
        }
        val response = turn.lastOrNull { it.kind == 15 && !it.payload.message(20)?.text(1).isNullOrEmpty() }
            ?: return displayedAnswer.isEmpty()
        val text = response.payload.message(20)?.text(1).orEmpty()
        val normalizedDisplayed = displayedAnswer.removePrefix("\n\n")
        return displayedAnswer == text || displayedAnswer == "\n\n$text" ||
            text.startsWith(normalizedDisplayed) || normalizedDisplayed.startsWith(text)
    }

    private fun resolveSessionMediaFile(data: File, brainDir: File, rawPath: String?): File? {
        if (rawPath.isNullOrBlank()) return null
        val brainRoot = runCatching { brainDir.canonicalFile }.getOrNull() ?: return null
        val dataRoot = runCatching { data.canonicalFile }.getOrNull() ?: return null
        val marker = "/brain/"
        val relativeToBrain = rawPath.indexOf(marker).takeIf { it >= 0 }?.let { idx ->
            rawPath.substring(idx + 1)
        }
        if (relativeToBrain != null) {
            val direct = runCatching {
                val f = File(dataRoot, relativeToBrain).canonicalFile
                if (f.path.startsWith(dataRoot.path + File.separator) && Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) f else null
            }.getOrNull()
            if (direct != null) return direct
        }
        val name = rawPath.substringAfterLast('/')
        if (name.isNotBlank() && name != "." && name != "..") {
            val uploaded = runCatching {
                val f = File(brainRoot, ".user_uploaded/$name").canonicalFile
                if (f.path.startsWith(brainRoot.path + File.separator) && Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) f else null
            }.getOrNull()
            if (uploaded != null) return uploaded
        }
        return null
    }

    /** The cursor was captured immediately before the write, after the active history was verified. */
    fun deliveryHistory(
        id: Uuid,
        cli: ConversationCliSession,
        cursor: AgyProfileStore.Companion.TranscriptCursor,
        linux: File = linux(id, cli),
    ): Pair<List<Pair<Boolean, String>>, List<Pair<Boolean, String>>> {
        val sid = requireNotNull(cli.acpSessionId)
        val data = AgyProfileStore.cliDataDir(linux)
        require(cursor.sessionId == sid && (cursor.fileName.isEmpty() || cursor.fileName == "transcript_full.jsonl"))
        val delta = requireNotNull(AgyProfileStore.transcriptSince(data, cursor))
        require(delta.steps.size >= 2 && delta.steps.first().str("type") == "USER_INPUT" &&
            delta.steps.last().str("type") == "PLANNER_RESPONSE" &&
            (1 until delta.steps.lastIndex).all { index ->
                val step = delta.steps[index]
                step.str("type") == "ERROR_MESSAGE" ||
                    step.str("type") == "PLANNER_RESPONSE" && step.str("status") == "ERROR"
            })
        val steps = receiptSteps(data, sid)
        val boundary = cursor.step + 1
        require(steps.size == boundary + delta.steps.size)
        val previous = steps.take(boundary)
        if (cli.agyRevision != null) {
            replayBinding(linux, sid).verify(requireNotNull(cli.agyRevisionProof), previous, prefix = true)
        }
        val before = Replay.mixed(previous).text
        return before to before + receipt(steps.drop(boundary))
    }

    @kotlinx.serialization.Serializable
    private class ClosedStep(val kind: Int, val row: JsonObject, val payload: String)

    private fun verifiedTail(linux: File, pending: AgyPendingTurn): List<AgyHistoryRewriter.Step>? {
        val cursor = pending.cursor ?: return null
        val sid = cursor.sessionId
        if (sid != pending.candidate.acpSessionId) return null
        val data = AgyProfileStore.cliDataDir(linux)
        val first = cursor.step + 1
        val steps = receiptSteps(data, sid, first)
        if (steps.size < first) return null
        pending.candidate.agyRevisionProof?.let { proof ->
            replayBinding(linux, sid).verify(proof, steps.take(first), prefix = true)
        }
        if (first == steps.size) return emptyList()
        val delta = AgyProfileStore.transcriptSince(data, cursor, singleInput = false) ?: return null
        if (first + delta.steps.size != steps.size || delta.steps.firstOrNull()?.str("type") != "USER_INPUT") return null
        val tail = steps.drop(first)
        val next = tail.filter { it.explicitUser }.getOrNull(pending.continuations.size + 1)?.index ?: steps.size
        return tail.take(next - first)
    }

    /** A closed, superseded session needs the new execution and its files, not its copied prefix. */
    private fun archiveTurn(id: Uuid, pending: AgyPendingTurn): Boolean {
        val parent = parent(id)
        val dest = checked(parent, "receipt-${pending.reply}")
        if (dest.isDirectory) return true
        val linux = linux(id, pending.candidate)
        val steps = verifiedTail(linux, pending) ?: return false
        val sid = checkNotNull(pending.candidate.acpSessionId)
        val data = AgyProfileStore.cliDataDir(linux)
        val folder = Files.createTempDirectory(parent.toPath(), ".receipt-").toFile()
        try {
            val rows = steps.map { step ->
                val path = "brain/$sid/.system_generated/steps/${step.index}"
                val assets = checked(data, path)
                if (assets.isDirectory) copyTree(assets, File(folder, path))
                for (item in step.payload.message(19)?.messages(9).orEmpty()) {
                    val name = item.text(5)?.substringAfterLast('/') ?: continue
                    if (!name.startsWith("uploaded_media_")) continue
                    val media = "brain/$sid/.user_uploaded/$name"
                    if (!File(folder, media).exists()) copyFile(checked(data, media), File(folder, media))
                }
                ClosedStep(step.kind, step.row, step.payload.rewrite().toByteString().base64())
            }
            AgyRestoreOwnership.write(File(folder, "steps"), JsonInstant.encodeToString(rows))
            Files.move(folder.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(parent)
            return true
        } finally {
            if (folder.exists()) WorkspaceSafeDelete.deleteTreeNoFollow(folder)
        }
    }

    /** Only results linked to a model call in this execution can complete its card. */
    fun completedTurn(id: Uuid, linux: File?, pending: AgyPendingTurn, previous: UIMessage?): UIMessage? {
        val sid = pending.candidate.acpSessionId ?: return null
        val archive = checked(parent(id), "receipt-${pending.reply}")
        val data: File
        val tail = if (archive.isDirectory) {
            data = archive
            JsonInstant.decodeFromString<List<ClosedStep>>(checked(archive, "steps").readText()).mapIndexed { index, row ->
                AgyHistoryRewriter.Step(index, row.kind, row.row, AgyProto(checkNotNull(row.payload.decodeBase64()).toByteArray()))
            }
        } else {
            if (linux == null) return null
            data = AgyProfileStore.cliDataDir(linux)
            verifiedTail(linux, pending) ?: return null
        }
        val steps = tail.mapIndexed { index, step -> step.copy(index = index) }
        val input = steps.firstOrNull()?.takeIf { it.explicitUser } ?: return null
        val body = input.payload.message(19) ?: return null
        val text = body.messages(3).joinToString("") { it.text(1).orEmpty() }
        if (pending.promptHash != CliPrompts.hash(text) && pending.promptHash != CliPrompts.hash(body.text(2).orEmpty())) return null
        val media = body.messages(9)
        if (media.size != pending.media.size) return null
        for ((i, item) in media.withIndex()) {
            val name = item.text(5)?.substringAfterLast('/') ?: return null
            if (!name.startsWith("uploaded_media_")) return null
            val file = checked(data, "brain/$sid/.user_uploaded/$name")
            if (file.readBytes().toByteString().sha256().hex() != pending.media[i]) return null
        }
        val turns = steps.filter { it.explicitUser }
        if (turns.size < 1 + pending.continuations.size) return null
        var reply = previous ?: UIMessage.assistant("").copy(id = pending.reply, parts = emptyList())
        val result = StringBuilder()
        for (segment in 0..pending.continuations.size) {
            val start = turns[segment]
            val end = turns.getOrNull(segment + 1)?.index ?: steps.size
            val run = steps.subList(start.index + 1, end)
            val execution = start.payload.message(5)?.text(12) ?: return null
            val last = run.lastOrNull { it.kind != 101 } ?: return null
            if (last.kind != 15 || last.row.str("source") != "MODEL" || start.row.str("status") != "DONE") return null
            if (last.payload.message(5)?.text(12) != execution || last.row.str("status") != "DONE") return null
            val response = last.payload.message(20) ?: return null
            if (response.messages(7).isNotEmpty() || response.text(1) != last.row.str("content") ||
                segment == pending.continuations.size && response.number(12) != 2L) return null
            val answer = response.text(1)?.takeIf { it.hasVisibleAgyText() } ?: return null
            val calls = run.flatMap { it.payload.message(20)?.messages(7).orEmpty() }
            for (call in calls) {
                val id = call.text(1) ?: return null
                val existing = reply.getTools().singleOrNull { it.toolCallId == id }
                if (existing != null && existing.isExecuted && AcpParts.unconfirmedWorkspace(existing) == null) continue
                val receipt = run.singleOrNull {
                    val meta = it.payload.message(5)
                    it.kind == 132 && meta?.text(12) == execution && meta.message(4)?.text(1) == id
                } ?: continue
                val name = call.text(2) ?: continue
                val status = when (receipt.row.str("status")) {
                    "DONE" -> "completed"
                    "ERROR", "INVALID" -> "failed"
                    else -> continue
                }
                val output = receipt.payload.message(140)?.message(2)?.text(1)?.takeIf { it.isNotEmpty() }
                    ?: receipt.row.str("error") ?: receipt.row.str("content") ?: continue
                reply = AcpParts.fold(reply, buildJsonObject {
                    put("sessionUpdate", "tool_call")
                    put("toolCallId", id)
                    put("name", name)
                    put("status", status)
                    call.text(3)?.let { put("rawInput", JsonInstant.parseToJsonElement(it)) }
                    put("rawOutput", output)
                })
            }
            if (segment == 0) result.append(answer) else {
                val anchor = pending.continuations[segment - 1]
                if (!result.endsWith(anchor) || !answer.startsWith(anchor) ||
                    start.payload.message(19)?.text(2)?.contains("continue_truncated_text") != true) return null
                result.append(answer.drop(anchor.length))
            }
        }
        val boundary = reply.parts.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
        val visible = reply.parts.drop(boundary + 1).filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (!result.startsWith(visible)) return null
        return if (result.length == visible.length) reply else reply.copy(
            parts = reply.parts + UIMessagePart.Text(result.substring(visible.length)))
    }

    private fun receiptSteps(data: File, sid: String, boundary: Int = -1) =
        AgyHistoryRewriter.withCopy(data, sid, SQLiteDatabase.OPEN_READONLY) { copy ->
            val steps = copy.steps()
            if (steps.size == boundary) return@withCopy steps
            val last = steps.last()
            val executor = AgyProto(copy.blob("executor_metadata", "data", copy.rowCount("executor_metadata") - 1))
            require(executor.number(3) == last.index.toLong() && executor.text(9) == last.payload.message(5)?.text(12))
            steps
        }

    /** A lost reply must belong to the pending request. Tool effects are never inferred from a receipt. */
    private fun receipt(steps: List<AgyHistoryRewriter.Step>): List<Pair<Boolean, String>> {
        val rows = mutableListOf<Pair<Boolean, String>>()
        var pending: String? = null
        val executions = mutableSetOf<String>()
        for (step in steps) {
            val row = step.row
            val body = step.payload
            val execution = requireNotNull(body.message(5)?.text(12))
            if (step.kind == 17 || step.kind == 15 && row.str("status") == "ERROR") {
                require(execution == pending && row.str("content").isNullOrEmpty() && "tool_calls" !in row)
                continue
            }
            val assistant = pending != null
            require(step.kind == (if (assistant) 15 else 14) && row.str("status") == "DONE")
            if (assistant) {
                require(row.str("source") == "MODEL" && row.str("type") == "PLANNER_RESPONSE")
                require(execution == pending && executions.add(execution))
                val message = requireNotNull(body.message(20))
                require(message.number(12) == 2L && message.messages(7).isEmpty() && message.text(1) == row.str("content"))
                pending = null
            } else {
                require(row.str("source") == "USER_EXPLICIT" && row.str("type") == "USER_INPUT")
                require(execution.isNotBlank())
                pending = execution
            }
            rows.add(assistant to AgyHistoryText.replay(body, assistant))
        }
        require(pending == null && rows.size == 2)
        return rows
    }

    /** Recover a missing public answer only. This never acknowledges a hook or authorizes execution. */
    fun completedReply(
        id: Uuid,
        cli: ConversationCliSession,
        selected: List<AgyHistoryRewriter.Entry>,
    ): String? = synchronized(lock(id)) {
        if (cli.agentId != CliAgent.AGY || !cli.needsHistorySeed ||
            !cli.agyRevisionPending || cli.hostKey.isNullOrBlank() ||
            cli.agyRevision == null || selected.size < 2 || selected.last().assistant
        ) return@synchronized null
        val sid = cli.acpSessionId ?: return@synchronized null
        val proof = cli.agyRevisionProof ?: return@synchronized null
        val size = selected.lastIndex
        try {
            require(ReplayBinding.size(proof) == size && window(id, cli) == null)
            val linux = linux(id, cli)
            val marker = checked(revision(linux, sid), "replay.sha256")
            require(regular(marker).st_size == proof.length.toLong() && marker.readText() == proof)
            selected.forEach { entry -> require(entry.before == entry.after) }
            val steps = receiptSteps(AgyProfileStore.cliDataDir(linux), sid)
            replayBinding(linux, sid).verify(proof, steps, prefix = true)
            val prior = steps.take(ReplayBinding.physical(proof))
            AgyMixedHistory.verifyTurns(prior, selected.dropLast(1))
            val answer = receipt(steps.drop(ReplayBinding.physical(proof)))
            require(answer.first() == (false to selected.last().before))
            answer.last().second.takeIf { UIMessage.assistant(it).agyNotificationPreview() != null }
        } catch (_: Exception) {
            null
        }
    }

    private fun replayBinding(linux: File, sid: String): ReplayBinding {
        val dir = revision(linux, sid)
        val id = Uuid.parse(requireNotNull(dir.parentFile).name)
        require(root(id, dir.name) == dir)
        return ReplayBinding(id, dir.name, sid)
    }

    /** Historical tools and media stay in the native session. ACP need only replay the visible text. */
    class Replay private constructor(
        val text: List<Pair<Boolean, String>>,
        val mediaContinuation: List<Pair<Boolean, String>>? = null,
        val hasAdditionalUser: Boolean? = null,
        val diagnosticIds: Set<String> = emptySet(),
    ) {
        companion object {
            fun plain(rows: List<Pair<Boolean, String>>) = Replay(rows)

            fun mixed(steps: List<AgyHistoryRewriter.Step>, physical: Int = steps.size): Replay {
                val rows = mutableListOf<Pair<Boolean, String>>()
                val diagnostics = mutableSetOf<String>()
                var assistantText = false
                var continuation: Int? = null
                val nextUser = (physical until steps.size).firstOrNull { steps[it].explicitUser }
                for ((index, step) in steps.withIndex()) {
                    // An ERROR_MESSAGE may be silent or appear as a separate assistant chunk.
                    // Only its native step ID distinguishes it from an assistant quoting an error.
                    if (step.kind == 17) {
                        diagnostics.add("step-${step.index}")
                        continue
                    }
                    if (index >= physical && continuation == null) {
                        // AGY emits no ACP user chunk for an image-only request. In this case
                        // match its native continuation instead of accepting an unattributed answer.
                        if (index != nextUser) continue
                        val input = requireNotNull(step.payload.message(19))
                        if (input.messages(9).isEmpty() || input.messages(3).any { !it.text(1).isNullOrEmpty() }) break
                        continuation = rows.size
                    }
                    when (step.kind) {
                        14 -> {
                            val input = step.payload.message(19) ?: continue
                            val parts = input.messages(3)
                            val text = parts.joinToString("") { it.text(1).orEmpty() }
                            if (text.isNotEmpty()) rows.add(false to text)
                            if (text.isNotEmpty() || parts.any { 2 in it.fields() }) assistantText = false
                        }
                        15 -> {
                            val text = step.payload.message(20)?.text(1)
                            if (!text.isNullOrEmpty()) {
                                rows.add(true to if (assistantText) "\n\n$text" else text)
                                assistantText = true
                            }
                        }
                    }
                }
                val appended = nextUser != null
                return if (continuation == null) Replay(rows, hasAdditionalUser = appended, diagnosticIds = diagnostics)
                    else Replay(rows.take(continuation), rows.drop(continuation), appended, diagnostics)
            }
        }
    }

    internal class ReplayBinding(private val id: Uuid, private val key: String, private val sid: String) {
        fun proof(rows: List<Pair<Boolean, String>>): String = digest(rows, rows.size.toString())

        fun mixedProof(size: Int, steps: List<AgyHistoryRewriter.Step>): String =
            digest(Replay.mixed(steps).text, "m$size.${steps.size}", AgyWindow.hash(steps, legacy = false))

        fun verify(proof: String, steps: List<AgyHistoryRewriter.Step>, prefix: Boolean): Replay {
            val size = size(proof)
            val physical = physical(proof)
            require(if (prefix) steps.size >= physical else steps.size == physical)
            val replay = Replay.mixed(steps, physical)
            val actual = if (proof.startsWith('m')) {
                // Both the model's plain body and the text chunks returned by ACP matter.
                val native = AgyWindow.hash(steps.subList(0, physical), legacy = false)
                digest(replay.text, "m$size.$physical", native)
            } else {
                steps.take(physical).filter { it.explicitUser }.forEach { step ->
                    val input = requireNotNull(step.payload.message(19))
                    require(input.text(2).orEmpty() == input.messages(3).joinToString("") { it.text(1).orEmpty() })
                }
                proof(replay.text)
            }
            require(actual == proof)
            return replay
        }

        private fun digest(rows: List<Pair<Boolean, String>>, count: String, native: String? = null): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
                hash.update(AgyProto.varint(bytes.size))
                hash.update(bytes)
            }
            add(if (native == null) "agy-public-replay-v1" else "agy-mixed-replay-v2")
            add(id.toString())
            add(key)
            add(sid)
            if (native != null) {
                add(count)
                add(native)
            }
            hash.update(AgyProto.varint(rows.size))
            for ((assistant, text) in rows) {
                hash.update(if (assistant) 1.toByte() else 0.toByte())
                add(text)
            }
            return "$count.${hash.digest().toByteString().hex()}"
        }

        fun matches(expected: String, rows: List<Pair<Boolean, String>>): Boolean =
            expected == proof(rows)

        companion object {
            private val format = Regex("(0|[1-9][0-9]{0,8})[.][0-9a-f]{64}")
            private val mixed = Regex("m(0|[1-9][0-9]{0,8})[.](0|[1-9][0-9]{0,8})[.][0-9a-f]{64}")
            fun size(proof: String): Int = requireNotNull(format.matchEntire(proof) ?: mixed.matchEntire(proof))
                .groupValues[1].toInt()
            fun physical(proof: String): Int = mixed.matchEntire(proof)?.groupValues?.get(2)?.toInt()
                ?: size(proof).coerceAtLeast(1)
        }
    }

    private fun resolve(id: Uuid, cli: ConversationCliSession): Pair<File, AgyWindow?> {
        val key = requireNotNull(cli.agyRevision)
        val dir = root(id, key)
        val owner = checked(dir, "owner")
        require(regular(owner).st_size in 1..1024)
        val parts = owner.readLines()
        require(parts.size in 5..6)
        val window = parts.getOrNull(5)?.let(AgyWindow::decode)
        require(AgyRestoreOwnership.matches(owner, ownerText(id, key, cli, window)))
        val full = checked(dir, "full")
        require(if (window != null) full.isDirectory else absent(full))
        return dir to window
    }

    private fun ownerText(id: Uuid, key: String, cli: ConversationCliSession, window: AgyWindow?) =
        ownership(id, key, cli) + (window?.let { "\n" + it.encode() } ?: "")

    /** The deletion marker is local-only. A restored backup must not inherit the old owner. */
    fun rememberDeletion(id: Uuid, stamp: String) = synchronized(lock(id)) {
        createDirectory(checked(privateDir.canonicalFile, "agy-revisions"))
        val directory = parent(id)
        createDirectory(directory)
        AgyRestoreOwnership.write(checked(directory, "deleted"), stamp)
    }

    fun ownsDeletion(id: Uuid, stamp: String): Boolean = synchronized(lock(id)) {
        val marker = checked(parent(id), "deleted")
        !absent(marker) && regular(marker).st_size == stamp.length.toLong() && marker.readText() == stamp
    }

    fun prepareRestoredOwner(id: Uuid, cli: ConversationCliSession, binding: String) = synchronized(lock(id)) {
        val key = requireNotNull(cli.agyRevision)
        val (directory, window) = resolve(id, cli)
        AgyRestoreOwnership.stage(
            checked(directory, "owner"),
            ownerText(id, key, cli, window),
            ownerText(id, key, cli.copy(localBinding = binding), window),
        )
    }

    fun storedIds(): List<String> =
        checked(privateDir.canonicalFile, "agy-revisions").list().orEmpty().filter { name ->
            Uuid.parseOrNull(name)?.toString() == name
        }

    fun prepare(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        revoke: Boolean = false,
        keepTurns: Int? = null,
    ): String = prepare(id, cli, sourceLinux, entries, null, revoke, keepTurns)

    fun prepareWindow(
        id: Uuid,
        cli: ConversationCliSession,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int,
    ): String {
        require(entries.all { it.before == it.after })
        return prepare(id, cli, linux(id, cli), entries, start, false)
    }

    /** Copy an existing AGY native prefix into an isolated revision for a forked conversation. */
    fun prepareFork(
        sourceId: Uuid,
        targetId: Uuid,
        sourceCli: ConversationCliSession,
        targetCli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        keepTurns: Int,
        allowTrailingAppends: Boolean = false,
    ): String = synchronized(lock(targetId)) {
        require(sourceId != targetId && keepTurns > 0)
        val sid = requireNotNull(sourceCli.acpSessionId)
        require(targetCli.acpSessionId == sid)
        val key = Uuid.random().toString()
        ownership(targetId, key, targetCli)
        val origin = sourceLinux.canonicalFile
        require(origin.isDirectory && !Files.isSymbolicLink(sourceLinux.toPath()))
        val archive = checked(privateDir.canonicalFile, "agy-revisions")
        val previous = sourceCli.agyRevision?.let { resolve(sourceId, sourceCli) }
        fun verifySource() {
            require(sourceLinux.canonicalFile == origin)
            if (sourceCli.agyRevision == null) require(!origin.startsWith(archive))
            else {
                val (dir, window) = resolve(sourceId, sourceCli)
                require(origin == checked(dir, "linux") && window?.encode() == previous?.second?.encode())
            }
        }
        verifySource()
        val from = AgyProfileStore.cliDataDir(origin)
        if (!from.isDirectory || from.canonicalFile != from) {
            throw MissingNativeSessionException("Source AGY data directory absent for $sid")
        }
        if (absent(checked(from, "conversations/$sid.db"))) {
            throw MissingNativeSessionException("Source AGY conversation DB absent for $sid")
        }
        createDirectory(archive)
        val parent = parent(targetId)
        createDirectory(parent)
        val staging = checked(parent, ".pending-$key")
        val destination = root(targetId, key)
        require(staging.mkdir())
        var moved = false
        try {
            val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
            val snapshot = Snapshot(from, sid, allowTrailingAppends = allowTrailingAppends)
            val archived = previous?.second?.let { prior ->
                val original = Snapshot(checked(previous.first, "full"), sid)
                original.copy(target)
                val fullHash = if (prior.legacy) original.legacyDigest()
                    else AgyWindow.hash(AgyHistoryRewriter.mixedReplay(target, sid), legacy = false)
                require(fullHash == prior.fullHash)
                val tail = File(staging, "active")
                snapshot.copy(tail)
                prior.merge(target, tail, sid, entries)
                require(WorkspaceSafeDelete.deleteTreeNoFollow(tail))
                original
            }
            if (archived == null) snapshot.copy(target)
            AgyHistoryRewriter.rewrite(target, sid, entries, keepTurns = keepTurns)
            val binding = ReplayBinding(targetId, key, sid)
            val steps = AgyHistoryRewriter.mixedReplay(target, sid)
            val targetBrain = File(target, "brain/$sid")
            for (userStep in steps.filter { it.explicitUser }) {
                for (mediaItem in userStep.payload.message(19)?.messages(9).orEmpty()) {
                    val rawPath = mediaItem.text(5)
                    if (!rawPath.isNullOrBlank()) {
                        requireNotNull(resolveSessionMediaFile(target, targetBrain, rawPath)) {
                            "Forked turn media unreadable: $rawPath"
                        }
                    }
                }
            }
            val turns = AgyMixedHistory.assignTurns(entries)
            val survivingCount = entries.indices.count { turns[it] < keepTurns && !entries[it].deleted }
            val proof = binding.mixedProof(survivingCount, steps)
            FileOutputStream(File(staging, "replay.sha256")).use {
                it.write(proof.encodeToByteArray())
                it.fd.sync()
            }
            for (relative in listOf("cache", "annotations", "brain/$sid/.system_generated/messages")) {
                val directory = File(target, relative)
                if (!directory.isDirectory) require(directory.mkdirs())
            }
            FileOutputStream(File(staging, "owner")).use {
                it.write(ownerText(targetId, key, targetCli, null).encodeToByteArray())
                it.fd.sync()
            }
            staging.walkBottomUp().filter(File::isDirectory).forEach(::syncDirectory)
            verifySource()
            archived?.verify()
            snapshot.verify()
            require(destination.canonicalFile == destination && !Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true
            syncDirectory(parent)
            key
        } catch (failure: Throwable) {
            cleanup(if (moved) destination else staging, failure)
            throw failure
        }
    }

    /**
     * Verify a freshly forked native session against the sealed source prefix and atomically stage
     * it under a new revision key so the previous revision stays intact until Room commits.
     */
    fun adoptForkedSession(
        id: Uuid,
        oldCli: ConversationCliSession,
        newCli: ConversationCliSession,
    ): Pair<String, String> = synchronized(lock(id)) {
        val oldKey = requireNotNull(oldCli.agyRevision)
        val (oldDir, window) = resolve(id, oldCli)
        require(window == null)
        val newSid = requireNotNull(newCli.acpSessionId)
        val oldSid = requireNotNull(oldCli.acpSessionId)
        require(newSid != oldSid && Uuid.parse(newSid).toString() == newSid)
        val oldLinux = checked(oldDir, "linux")
        val oldData = AgyProfileStore.cliDataDir(oldLinux)
        val oldProof = requireNotNull(oldCli.agyRevisionProof)
        val oldSteps = AgyHistoryRewriter.mixedReplay(oldData, oldSid)
        replayBinding(oldLinux, oldSid).verify(oldProof, oldSteps, prefix = false)
        val newSteps = AgyHistoryRewriter.mixedReplay(oldData, newSid)
        val extraCopiedAssets = verifyForkedPrefix(oldData, oldSid, oldSteps, newSid, newSteps)

        val newKey = Uuid.random().toString()
        val stagedCli = newCli.copy(agyRevision = newKey, agyForkFromSid = null)
        ownership(id, newKey, stagedCli)
        val parent = parent(id)
        createDirectory(parent)
        val staging = checked(parent, ".pending-$newKey")
        val destination = root(id, newKey)
        require(staging.mkdir())
        var moved = false
        try {
            val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
            val snapshot = Snapshot(oldData, newSid)
            snapshot.copy(target)
            for (relative in extraCopiedAssets) {
                val src = checked(oldData, relative)
                val dst = File(target, relative)
                if (!dst.exists()) copyFile(src, dst)
            }
            val verifiedSteps = AgyHistoryRewriter.mixedReplay(target, newSid)
            verifyForkedPrefix(target, oldSid, oldSteps, newSid, verifiedSteps, sourceData = oldData)
            val survivingCount = ReplayBinding.size(oldProof)
            val proof = ReplayBinding(id, newKey, newSid).mixedProof(survivingCount, verifiedSteps)
            FileOutputStream(File(staging, "replay.sha256")).use {
                it.write(proof.encodeToByteArray())
                it.fd.sync()
            }
            for (relative in listOf("cache", "annotations", "brain/$newSid/.system_generated/messages")) {
                val directory = File(target, relative)
                if (!directory.isDirectory) require(directory.mkdirs())
            }
            FileOutputStream(File(staging, "owner")).use {
                it.write(ownerText(id, newKey, stagedCli, null).encodeToByteArray())
                it.fd.sync()
            }
            staging.walkBottomUp().filter(File::isDirectory).forEach(::syncDirectory)
            snapshot.verify()
            require(destination.canonicalFile == destination && !Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true
            syncDirectory(parent)
            newKey to proof
        } catch (failure: Throwable) {
            cleanup(if (moved) destination else staging, failure)
            throw failure
        }
    }

    /**
     * Confirm that a forked native session preserves the exact selected prefix: roles, order,
     * start/end boundaries, target versions, tool calls/results, and readable uploaded media digests.
     * Returns any extra relative asset paths under [sourceData] referenced by [newSteps].
     */
    private fun verifyForkedPrefix(
        data: File,
        oldSid: String,
        oldSteps: List<AgyHistoryRewriter.Step>,
        newSid: String,
        newSteps: List<AgyHistoryRewriter.Step>,
        sourceData: File = data,
    ): Set<String> {
        val oldReplay = Replay.mixed(oldSteps)
        val newReplay = Replay.mixed(newSteps)
        require(oldReplay.text == newReplay.text) {
            "Forked session replay text mismatch: expected ${oldReplay.text.size} entries, got ${newReplay.text.size}"
        }
        val oldUsers = oldSteps.filter { it.explicitUser }
        val newUsers = newSteps.filter { it.explicitUser }
        require(oldUsers.size == newUsers.size) {
            "Forked session user turn count mismatch: expected ${oldUsers.size}, got ${newUsers.size}"
        }
        fun toolSignature(steps: List<AgyHistoryRewriter.Step>): List<String> = buildList {
            for (step in steps) {
                if (step.kind == 15) {
                    for (call in step.payload.message(20)?.messages(7).orEmpty()) {
                        add("call:${call.text(1).orEmpty()}:${call.text(2).orEmpty()}")
                    }
                } else if (step.kind == 132) {
                    val callId = step.payload.message(5)?.message(4)?.text(1).orEmpty()
                    val status = step.row.str("status").orEmpty()
                    val output = step.payload.message(140)?.message(2)?.text(1)
                        ?: step.row.str("error") ?: step.row.str("content").orEmpty()
                    add("result:$callId:$status:${CliPrompts.hash(output)}")
                }
            }
        }
        require(toolSignature(oldSteps) == toolSignature(newSteps)) {
            "Forked session tool call/result sequence mismatch"
        }
        val extraAssets = linkedSetOf<String>()
        val oldBrain = File(sourceData, "brain/$oldSid")
        val newBrain = File(data, "brain/$newSid")
        val dataRoot = data.canonicalFile
        for (i in oldUsers.indices) {
            val oldMedia = oldUsers[i].payload.message(19)?.messages(9).orEmpty()
            val newMedia = newUsers[i].payload.message(19)?.messages(9).orEmpty()
            require(oldMedia.size == newMedia.size) {
                "Forked session media count mismatch at turn $i: expected ${oldMedia.size}, got ${newMedia.size}"
            }
            for (m in oldMedia.indices) {
                val oldFile = resolveSessionMediaFile(sourceData, oldBrain, oldMedia[m].text(5))
                if (oldFile != null) {
                    val expectedSha = oldFile.readBytes().toByteString().sha256().hex()
                    val newFile = requireNotNull(resolveSessionMediaFile(data, newBrain, newMedia[m].text(5))) {
                        "Forked session missing uploaded media at turn $i item $m"
                    }
                    val actualSha = newFile.readBytes().toByteString().sha256().hex()
                    require(actualSha == expectedSha) {
                        "Forked session media digest mismatch at turn $i item $m"
                    }
                    val rel = newFile.canonicalFile.relativeTo(dataRoot).path
                    if (!rel.startsWith("brain/$newSid/")) extraAssets += rel
                }
            }
        }
        return extraAssets
    }

    private fun prepare(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        windowStart: Int?,
        revoke: Boolean,
        keepTurns: Int? = null,
    ): String = synchronized(lock(id)) {
        val start = windowStart ?: 0
        require(start in 0..entries.size)
        val sid = requireNotNull(cli.acpSessionId)
        val key = Uuid.random().toString()
        ownership(id, key, cli)
        val origin = sourceLinux.canonicalFile
        require(origin.isDirectory && !Files.isSymbolicLink(sourceLinux.toPath()))
        val archive = checked(privateDir.canonicalFile, "agy-revisions")
        val previous = cli.agyRevision?.let { resolve(id, cli) }
        fun verifySource() {
            require(sourceLinux.canonicalFile == origin)
            if (cli.agyRevision == null) require(!origin.startsWith(archive))
            else {
                val (dir, window) = resolve(id, cli)
                require(origin == checked(dir, "linux") && window?.encode() == previous?.second?.encode())
            }
        }
        verifySource()
        val from = AgyProfileStore.cliDataDir(origin)
        require(from.isDirectory && from.canonicalFile == from)
        createDirectory(archive)
        val parent = parent(id)
        createDirectory(parent)
        val staging = checked(parent, ".pending-$key")
        val destination = root(id, key)
        require(staging.mkdir())
        var moved = false
        try {
            val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
            val snapshot = Snapshot(from, sid)
            val archived = previous?.second?.let { prior ->
                val original = Snapshot(checked(previous.first, "full"), sid)
                original.copy(target)
                val fullHash = if (prior.legacy) original.legacyDigest()
                    else AgyWindow.hash(AgyHistoryRewriter.mixedReplay(target, sid), legacy = false)
                require(fullHash == prior.fullHash)
                val tail = File(staging, "active")
                snapshot.copy(tail)
                prior.merge(target, tail, sid, entries)
                require(WorkspaceSafeDelete.deleteTreeNoFollow(tail))
                original
            }
            if (archived == null) snapshot.copy(target)
            if (keepTurns == null && windowStart == null) {
                AgyMixedHistory.verifyTurns(AgyHistoryRewriter.mixedReplay(target, sid), entries)
            }
            if (keepTurns != null) {
                AgyHistoryRewriter.rewrite(target, sid, entries, keepTurns = keepTurns)
            } else if (windowStart == null && entries.any { it.deleted || it.changed || revoke && it.selectionChanged }) {
                AgyHistoryRewriter.rewrite(target, sid, entries, revoke = revoke, conversationId = id)
            }
            val window = if (start == 0 && (windowStart == null || entries.firstOrNull()?.earlier == null)) null else {
                val hash = AgyWindow.hash(AgyHistoryRewriter.mixedReplay(target, sid), legacy = false)
                Snapshot(target, sid).copy(File(staging, "full"))
                AgyHistoryRewriter.rewrite(target, sid, entries, start, revoke = true, conversationId = id)
                AgyWindow.capture(target, sid, entries.size, start, hash)
            }
            val binding = ReplayBinding(id, key, sid)
            val steps = AgyHistoryRewriter.mixedReplay(target, sid)
            val survivingCount = if (keepTurns != null) {
                val turns = AgyMixedHistory.assignTurns(entries)
                entries.indices.count { turns[it] < keepTurns && !entries[it].deleted }
            } else {
                entries.drop(start).count { !it.deleted }
            }
            val proof = binding.mixedProof(survivingCount, steps)
            FileOutputStream(File(staging, "replay.sha256")).use {
                it.write(proof.encodeToByteArray())
                it.fd.sync()
            }
            for (relative in listOf("cache", "annotations", "brain/$sid/.system_generated/messages")) {
                val directory = File(target, relative)
                if (!directory.isDirectory) require(directory.mkdirs())
            }
            FileOutputStream(File(staging, "owner")).use {
                it.write(ownerText(id, key, cli, window).encodeToByteArray())
                it.fd.sync()
            }
            staging.walkBottomUp().filter(File::isDirectory).forEach(::syncDirectory)
            verifySource()
            archived?.verify()
            snapshot.verify()
            require(destination.canonicalFile == destination && !Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true
            syncDirectory(parent)
            key
        } catch (failure: Throwable) {
            cleanup(if (moved) destination else staging, failure)
            throw failure
        }
    }

    fun saveUndo(id: Uuid, token: Uuid, expires: Long, content: String) = synchronized(lock(id)) {
        createDirectory(checked(privateDir.canonicalFile, "agy-revisions"))
        val dir = parent(id)
        createDirectory(dir)
        AgyRestoreOwnership.write(checked(dir, "undo-$expires-$token"), content)
    }

    fun readUndo(id: Uuid, token: Uuid): String? = synchronized(lock(id)) {
        val file = parent(id).listFiles()?.singleOrNull {
            it.name.startsWith("undo-") && it.name.endsWith("-$token")
        } ?: return@synchronized null
        file.readText()
    }

    fun removeUndo(id: Uuid, token: Uuid, expires: Long) = synchronized(lock(id)) {
        Files.deleteIfExists(checked(parent(id), "undo-$expires-$token").toPath())
    }

    fun saveAnswer(id: Uuid, save: AgyReplySave) = synchronized(lock(id)) {
        createDirectory(checked(privateDir.canonicalFile, "agy-revisions"))
        val dir = parent(id)
        createDirectory(dir)
        AgyRestoreOwnership.write(checked(dir, "answer-${save.reply.id}"), JsonInstant.encodeToString(save))
    }

    fun answer(id: Uuid, reply: Uuid): AgyReplySave? = synchronized(lock(id)) {
        val file = checked(parent(id), "answer-$reply")
        if (absent(file)) null else JsonInstant.decodeFromString<AgyReplySave>(file.readText())
    }

    fun prune(
        id: Uuid,
        cli: ConversationCliSession?,
        mounted: Set<String>,
        before: Long = Long.MAX_VALUE,
        extraKeep: Set<String> = emptySet(),
    ) = synchronized(lock(id)) {
        val keep = (mounted + extraKeep).toMutableSet()
        cli?.agyRevision?.let(keep::add)
        val directory = parent(id)
        val now = System.currentTimeMillis()
        for (name in directory.list().orEmpty()) {
            if (!name.startsWith("undo-")) continue
            val expires = name.substringAfter("undo-").substringBefore('-').toLongOrNull() ?: Long.MAX_VALUE
            if (expires >= now) {
                runCatching {
                    val obj = JsonInstant.parseToJsonElement(checked(directory, name).readText()) as? JsonObject
                    (obj?.get("beforeCli") as? JsonObject)?.str("agyRevision")?.let(keep::add)
                }
            }
        }
        for (encoded in cli?.pendingTurns().orEmpty()) {
            val pending = JsonInstant.decodeFromString<AgyPendingTurn>(encoded)
            keep += "answer-${pending.reply}"
            keep += "receipt-${pending.reply}"
            val key = pending.candidate.agyRevision ?: continue
            if (key in keep || encoded == cli?.agyPendingTurn || before != Long.MAX_VALUE ||
                !runCatching { archiveTurn(id, pending) }.getOrDefault(false)
            ) keep += key
        }
        for (name in directory.list().orEmpty()) {
            val key = name.removePrefix(".pending-")
            if (key in keep || name in keep) continue
            if (name.startsWith("undo-") && (name.substringAfter("undo-").substringBefore('-').toLongOrNull()
                    ?: Long.MAX_VALUE) < now) Files.deleteIfExists(checked(directory, name).toPath())
            if (Uuid.parseOrNull(key)?.toString() == key || name.startsWith("answer-") ||
                name.startsWith("receipt-") || name.startsWith(".receipt-") || name.startsWith(".agy-read-")
            ) {
                val file = checked(directory, name)
                if (file.lastModified() < before) WorkspaceSafeDelete.deleteTreeNoFollow(file)
            }
        }
    }

    fun discard(id: Uuid, key: String) = synchronized(lock(id)) {
        WorkspaceSafeDelete.deleteTreeNoFollow(root(id, key))
    }

    fun delete(id: Uuid) = synchronized(lock(id)) {
        WorkspaceSafeDelete.deleteTreeNoFollow(parent(id))
    }

    private fun ownership(id: Uuid, key: String, cli: ConversationCliSession): String {
        val sid = requireNotNull(cli.acpSessionId)
        val binding = requireNotNull(cli.localBinding)
        require(Uuid.parse(sid).toString() == sid && binding.isNotBlank() && binding.length <= 128 && '\n' !in binding)
        return listOf(OWNER_FORMAT, id.toString(), key, sid, binding).joinToString("\n")
    }

    private data class Identity(
        val device: Long,
        val inode: Long,
        val size: Long,
        val modified: Long,
        val changed: Long,
        val modifiedNanos: Long,
        val changedNanos: Long,
    ) {
        constructor(stat: StructStat) : this(
            stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime,
            if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L,
            if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else 0L,
        )
    }

    internal class MissingNativeSessionException(message: String, cause: Throwable? = null) :
        IllegalStateException(message, cause)

    internal class ConcurrentNativeWriteException(message: String, cause: Throwable? = null) :
        IllegalStateException(message, cause)

    /** The owner has stopped its CLI writer, or [allowTrailingAppends] tolerates unrelated later appends. */
    private class Snapshot(
        private val from: File,
        sid: String,
        private val allowTrailingAppends: Boolean = false,
    ) {
        private val db = "conversations/$sid.db"
        private val wal = "$db-wal"
        private val brain = "brain/$sid"
        private val generated = "$brain/.system_generated"
        private val logs = "$generated/logs"
        private val files = nativeFiles()

        private fun nativeFiles(): Map<String, Identity> = buildMap {
            val journal = checked(from, "$db-journal")
            val journalOk = absent(journal) || runCatching { AgyHistoryRewriter.emptyJournal(journal) }.getOrDefault(false)
            if (!journalOk) {
                if (allowTrailingAppends) throw ConcurrentNativeWriteException("Active rollback journal for $db")
                else require(false)
            }
            val dbFile = checked(from, db)
            if (absent(dbFile)) throw MissingNativeSessionException("Source AGY conversation DB absent: $db")
            put(db, Identity(regular(dbFile)))
            for (name in listOf(wal, "$logs/transcript_full.jsonl", "$logs/transcript.jsonl")) {
                val file = checked(from, name)
                if (absent(file)) continue
                val stat = try {
                    regular(file)
                } catch (missing: java.nio.file.NoSuchFileException) {
                    if (allowTrailingAppends) throw ConcurrentNativeWriteException("Auxiliary file rotated during snapshot: $name", missing)
                    throw missing
                } catch (missing: java.io.FileNotFoundException) {
                    if (allowTrailingAppends) throw ConcurrentNativeWriteException("Auxiliary file rotated during snapshot: $name", missing)
                    throw missing
                }
                val identity = Identity(stat)
                if (name != wal || identity.size > 0) put(name, identity)
            }
        }

        fun copy(target: File, includeAssets: Boolean = true) {
            if (includeAssets) {
                val source = checked(from, brain)
                if (!absent(source)) copyTree(
                    source,
                    File(target, brain),
                    setOf(
                        File(from, "$logs/transcript_full.jsonl"),
                        File(from, "$logs/transcript.jsonl"),
                        File(from, "$generated/messages"),
                    ),
                    tolerateMissing = allowTrailingAppends,
                )
            }
            for ((path, identity) in files) {
                val out = File(target, path)
                val source = checked(from, path)
                try {
                    val limit = if (allowTrailingAppends && path != db) identity.size else null
                    copyFile(source, out, maxBytes = limit)
                } catch (missing: java.nio.file.NoSuchFileException) {
                    if (allowTrailingAppends && path != db && !absent(checked(from, db))) {
                        throw ConcurrentNativeWriteException("Auxiliary file rotated while copying $path", missing)
                    }
                    throw missing
                } catch (missing: java.io.FileNotFoundException) {
                    if (allowTrailingAppends && path != db && !absent(checked(from, db))) {
                        throw ConcurrentNativeWriteException("Auxiliary file rotated while copying $path", missing)
                    }
                    throw missing
                }
                if (out.length() != identity.size) {
                    if (allowTrailingAppends) {
                        throw ConcurrentNativeWriteException("Snapshot size drifted for $path (${out.length()} != ${identity.size})")
                    }
                    require(false)
                }
            }
            verify()
            if (wal in files) AgyWal.recover(checked(target, db))
        }

        fun verify() {
            if (!allowTrailingAppends) {
                require(files == nativeFiles())
                return
            }
            val current = nativeFiles()
            val expectedDb = files.getValue(db)
            val actualDb = current[db] ?: throw MissingNativeSessionException("Source AGY conversation DB removed: $db")
            if (actualDb != expectedDb) {
                throw ConcurrentNativeWriteException("Source DB changed during fork snapshot")
            }
            val expectedWal = files[wal]
            if (expectedWal != null) {
                val actualWal = current[wal]
                    ?: throw ConcurrentNativeWriteException("Source WAL checkpointed during fork snapshot")
                if (actualWal.device != expectedWal.device || actualWal.inode != expectedWal.inode || actualWal.size < expectedWal.size) {
                    throw ConcurrentNativeWriteException("Source WAL reset during fork snapshot")
                }
            }
        }

        // Published legacy windows included both transcripts and their chunk files in this digest.
        fun legacyDigest(): String {
            val paths = files.keys.toMutableSet()
            for (name in listOf("transcript", "transcript_full")) {
                val folder = checked(from, "$logs/chunks/$name")
                for (file in folder.listFiles().orEmpty()) {
                    if (file.name.matches(Regex("[0-9]{8}[.]jsonl"))) paths.add("$logs/chunks/$name/${file.name}")
                }
            }
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(128 * 1024)
            for (path in paths.sorted()) {
                hash.update(path.encodeToByteArray())
                hash.update(0.toByte())
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(checked(from, path).toPath(), LinkOption.NOFOLLOW_LINKS).use {
                    while (true) {
                        val n = it.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                hash.update(digest.digest())
            }
            return hash.digest().toByteString().hex()
        }
    }

    companion object {
        // Kept as the on-disk owner format for compatibility with existing local revisions.
        private const val OWNER_FORMAT = "1.6.0"
        private val locks = Array(32) { Any() }

        private fun lock(id: Uuid) = locks[id.hashCode() and locks.lastIndex]

        /** Copy opaque assets without following a link or importing another session's cached prompts. */
        internal fun copyTree(
            from: File,
            to: File,
            skip: Set<File> = emptySet(),
            tolerateMissing: Boolean = false,
        ) {
            if (Files.isSymbolicLink(from.toPath())) return
            require(from.canonicalFile == from && to.canonicalFile == to)
            Files.walkFileTree(from.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val source = dir.toFile()
                    if (source in skip) return FileVisitResult.SKIP_SUBTREE
                    val target = File(to, source.relativeTo(from).path)
                    if (!target.isDirectory) require(target.mkdirs())
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val source = file.toFile()
                    if (attrs.isRegularFile && source !in skip) {
                        try {
                            copyFile(source, File(to, source.relativeTo(from).path))
                        } catch (missing: java.nio.file.NoSuchFileException) {
                            if (!tolerateMissing) throw missing
                        } catch (missing: java.io.FileNotFoundException) {
                            if (!tolerateMissing) throw missing
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    if (tolerateMissing && (exc is java.nio.file.NoSuchFileException || exc is java.io.FileNotFoundException)) {
                        return FileVisitResult.CONTINUE
                    }
                    throw exc
                }
            })
        }

        private fun copyFile(source: File, target: File, maxBytes: Long? = null) {
            require(source.canonicalFile == source && target.canonicalFile == target)
            requireNotNull(target.parentFile).mkdirs()
            require(target.createNewFile())
            Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var remaining = maxBytes
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val toRead = if (remaining == null) buffer.size else minOf(buffer.size.toLong(), remaining).toInt()
                        if (toRead <= 0) break
                        val count = input.read(buffer, 0, toRead)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        if (remaining != null) remaining -= count
                    }
                    out.fd.sync()
                }
            }
        }

        // Even a read-only SQLite connection may write the shared-memory index. Keep
        // recovery and SQLite-created side files outside the guest's mounted directories.
        internal fun <T> withCommittedSnapshot(
            root: File,
            sid: String,
            allowTrailingAppends: Boolean = false,
            read: (File) -> T,
        ): T {
            val source = Snapshot(root, sid, allowTrailingAppends = allowTrailingAppends)
            val staging = Files.createTempDirectory(root.toPath().parent, ".agy-read-").toFile().canonicalFile
            try {
                source.copy(staging, includeAssets = false)
                val result = read(staging)
                source.verify()
                check(WorkspaceSafeDelete.deleteTreeNoFollow(staging))
                return result
            } catch (error: Throwable) {
                cleanup(staging, error)
                throw error
            }
        }

        private fun checked(parent: File, relative: String): File {
            val file = File(parent, relative)
            require(file.canonicalFile == file && !Files.isSymbolicLink(file.toPath()))
            return file
        }

        private fun absent(file: File) = try {
            Os.lstat(file.path)
            false
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
            true
        }

        private fun regular(file: File) = Os.lstat(file.path).also {
            require(OsConstants.S_ISREG(it.st_mode) && it.st_nlink == 1L)
        }

        private fun createDirectory(file: File) {
            if (file.mkdir()) syncDirectory(requireNotNull(file.parentFile))
            require(file.canonicalFile == file && file.isDirectory)
        }

        private fun syncDirectory(file: File) {
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            try {
                require(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }

        private fun cleanup(dir: File, failure: Throwable) {
            if (!WorkspaceSafeDelete.deleteTreeNoFollow(dir)) {
                failure.addSuppressed(IllegalStateException("Failed to remove the unpublished revision"))
            }
        }

        private fun revision(linux: File, sid: String): File {
            require(Uuid.parse(sid).toString() == sid)
            require(linux.name == "linux" && linux.isDirectory && linux.canonicalFile == linux)
            val dir = requireNotNull(linux.parentFile)
            val parent = requireNotNull(dir.parentFile)
            require(parent.parentFile?.name == "agy-revisions")
            require(Uuid.parse(parent.name).toString() == parent.name && Uuid.parse(dir.name).toString() == dir.name)
            val owner = checked(dir, "owner")
            require(regular(owner).st_size in 1..1024)
            val parts = owner.readLines()
            require(parts.size in 5..6 && parts[0] == OWNER_FORMAT && parts[1] == parent.name &&
                parts[2] == dir.name && parts[3] == sid && parts[4].isNotBlank())
            return dir
        }

        fun mounts(linux: File, sid: String): List<WorkspaceBindMount> {
            revision(linux, sid)
            val data = AgyProfileStore.cliDataDir(linux)
            require(data.isDirectory && data.canonicalFile == data)
            regular(checked(data, "conversations/$sid.db"))
            val dirs = listOf("brain", "conversations", "cache", "annotations")
            val files = listOf("conversation_summaries.db", "conversation_summaries.db-wal", "conversation_summaries.db-shm")
            return (dirs + files).map { name ->
                val file = checked(data, name)
                if (name in files) {
                    file.createNewFile()
                    regular(file)
                } else require(file.isDirectory)
                WorkspaceBindMount(file, "/root/.gemini/antigravity-cli/$name", required = true)
            }
        }

        fun inbox(linux: File, sid: String): File {
            val parent = revision(linux, sid)
            val events = checked(parent, "events")
            createDirectory(events)
            val generation = checked(events, Uuid.random().toString())
            require(generation.mkdir())
            try {
                val root = checked(generation, sid)
                for (dir in listOf(root, File(root, "inbox"), File(root, "notices"))) {
                    require(dir.mkdir() && dir.canonicalFile == dir)
                    Os.chmod(dir.path, 448)
                }
                return root
            } catch (failure: Throwable) {
                cleanup(generation, failure)
                throw failure
            }
        }
    }
}

/** A staged undo must not invalidate the current owner if Room rolls back or the process exits. */
internal object AgyRestoreOwnership {
    private fun read(file: File): String? {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() !in 1..1024) return null
        return file.readText()
    }

    private fun slot(owner: File, n: Int) = File(owner.parentFile, "${owner.name}.undo-$n")

    private fun proof(original: String, owner: String): String =
        MessageDigest.getInstance("SHA-256").digest("agy-undo-v1\u0000$original\u0000$owner".encodeToByteArray())
            .toByteString().hex()

    fun matches(owner: File, binding: String): Boolean {
        val original = read(owner) ?: return false
        return original == binding || (0..1).any { read(slot(owner, it)) == proof(original, binding) }
    }

    fun stage(owner: File, current: String, next: String) {
        val original = requireNotNull(read(owner))
        val previous = proof(original, current)
        val keep = (0..1).firstOrNull { read(slot(owner, it)) == previous }
        require(original == current || keep != null)
        write(slot(owner, if (keep == 0) 1 else 0), proof(original, next))
    }

    fun write(target: File, digest: String) {
        val parent = requireNotNull(target.parentFile)
        require(parent.canonicalFile == parent && parent.isDirectory)
        val temp = File.createTempFile(".undo-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(digest.encodeToByteArray())
                stream.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            java.nio.channels.FileChannel.open(parent.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }
}
