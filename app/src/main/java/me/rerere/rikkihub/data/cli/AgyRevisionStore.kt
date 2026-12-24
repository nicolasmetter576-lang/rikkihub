package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.MediaSlot
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.WorkingCopy
import me.rerere.rikkihub.service.agyRevisionText
import me.rerere.rikkihub.service.attachmentDigest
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
import java.util.concurrent.ConcurrentHashMap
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
        owner: ConversationCliSession? = null,
    ): Int {
        val root = sourceLinux.canonicalFile
        val data = AgyProfileStore.cliDataDir(root)
        val steps = AgyHistoryRewriter.mixedReplay(data, sid, allowTrailingAppends = allowTrailingAppends)
        val continuations = owner?.let { stoppedContinuations(root, it, steps).size } ?: 0
        if (window == null) return steps.count { it.explicitUser } - continuations
        val appended = steps.asSequence().drop(window.sealedSteps).count { it.explicitUser }
        val fullDir = checked(requireNotNull(root.parentFile), "full")
        if (!fullDir.isDirectory) throw MissingNativeSessionException("Source AGY history unavailable for $sid")
        val prefixTurns = AgyHistoryRewriter.mixedReplay(fullDir, sid).count { it.explicitUser }
        return prefixTurns + appended - continuations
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

    sealed interface Coverage {
        data class Present(val steps: List<Int>) : Coverage
        data object Missing : Coverage
        data class Different(val steps: List<Int>, val matchedBytes: Int) : Coverage
        data object Unknown : Coverage
    }

    /** A sealed prefix remains attributable after adoption, even before the first new write.
     * A later question can carry the missing text independently of its editable answer. */
    fun inspectStoppedPrefix(
        id: Uuid,
        cli: ConversationCliSession,
        history: List<UIMessage>,
        rows: (Int) -> List<AgyHistoryRewriter.Entry>,
    ): Map<Uuid, Coverage> {
        val sid = cli.acpSessionId ?: return emptyMap()
        val proof = cli.agyRevisionProof ?: return emptyMap()
        val replies = history.withIndex().filter { it.value.stopped != null }
        if (replies.isEmpty() || cli.agyRevision == null) return emptyMap()
        return try {
            val linux = linux(id, cli)
            AgyHistoryRewriter.withCopy(AgyProfileStore.cliDataDir(linux), sid, SQLiteDatabase.OPEN_READONLY) { copy ->
                val steps = copy.steps()
                replayBinding(linux, sid).verify(proof, steps, prefix = true)
                val sealed = ReplayBinding.physical(proof)
                val users = steps.filter { it.explicitUser }
                if (users.isEmpty()) return@withCopy emptyMap()
                val entries = rows(users.size)
                AgyMixedHistory.verifyTurns(steps, entries)
                val positions = entries.indices.filter { entries[it].assistant && entries[it].stoppedByUser }
                if (positions.size != replies.size) return@withCopy emptyMap()
                val turns = AgyMixedHistory.assignTurns(entries)
                val answers = entries.indices.filter { entries[it].assistant }.groupBy { turns[it] }
                val questions = entries.filterNot { it.assistant }
                buildMap {
                    for ((i, index) in positions.withIndex()) {
                        val (position, reply) = replies[i]
                        val turn = turns[index]
                        val question = users.getOrNull(turn) ?: continue
                        if (answers[turn]?.singleOrNull() != index || reply.agyRevisionText() != entries[index].before ||
                            question.payload.number(4) != 3L || question.index >= sealed
                        ) continue
                        val end = users.getOrNull(turn + 1)?.index ?: steps.size
                        if (end > sealed) continue
                        val text = entries[index].before
                        val segment = steps.subList(question.index, end)
                        val coverage = copy.stoppedCoverage(steps, segment, reply, listOf(text)).single()
                        if (coverage != Coverage.Missing) {
                            put(reply.id, coverage)
                            continue
                        }
                        val host = (turn + 1 until users.size).firstOrNull { next ->
                            questions[next].historyCopy != null && AgyEarlierHistory.carriesStopped(
                                requireNotNull(users[next].payload.message(19)), questions[next], id, position + 1, text,
                            )
                        }
                        put(reply.id, if (host == null) Coverage.Missing else Coverage.Present(listOf(users[host].index)))
                    }
                }
            }
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** A receipt for the input alone says nothing about the assistant text in the next request. */
    fun inspectStopped(linux: File, pending: AgyPendingTurn, reply: UIMessage): Map<Int, Coverage> {
        val stopped = reply.stopped ?: return emptyMap()
        val slots = stopped.bodySlots
        if (slots.isEmpty()) return emptyMap()
        val unknown = slots.associateWith { Coverage.Unknown }
        if (stopped.origin != pending.reply || !pending.stoppedByUser) return unknown
        val sourceSlots = reply.sourceSlots
        val text = slots.map { slot ->
            val index = sourceSlots?.indexOf(slot) ?: slot
            (reply.parts.getOrNull(index) as? UIMessagePart.Text)?.text ?: return unknown
        }
        return try {
            withVerifiedTail(linux, pending) { steps, tail ->
                val question = tail.firstOrNull() ?: return@withVerifiedTail unknown
                if (!matchesInput(AgyProfileStore.cliDataDir(linux), pending, question)) return@withVerifiedTail unknown
                val ranges = continuationRanges(tail, pending)
                if (ranges.isNotEmpty()) {
                    val indices = ranges.flatMap { it.toList() }
                    return@withVerifiedTail slots.associateWith { Coverage.Different(indices, 0) }
                }
                val turn = tail.take(1) + tail.drop(1).takeWhile { !it.explicitUser }
                val original = reply.takeIf { pending.continuations.isEmpty() && !pending.attemptId.isNullOrBlank() }
                slots.zip(stoppedCoverage(steps, turn, original, text)).toMap()
            } ?: unknown
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            unknown
        }
    }

    private fun WorkingCopy.stoppedCoverage(
        steps: List<Step>,
        turn: List<Step>,
        original: UIMessage?,
        text: List<String>,
    ): List<Coverage> {
        val prose = AgyMixedHistory.stoppedProse(turn) ?: return List(text.size) { Coverage.Unknown }
        val stopped = original?.stopped
        val frozen = original != null && stopped != null && stopped.origin == original.id &&
            original.stopReason == MessageStopReason.INCOMPLETE &&
            original.parts.none { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
        if (prose.isEmpty()) return List(text.size) {
            if (frozen && turn.size == 1) Coverage.Missing else Coverage.Unknown
        }
        val expected = text.joinToString("")
        val actual = prose.joinToString("\n\n") { it.payload.message(20)?.text(1).orEmpty() }
        val indices = prose.map { it.index }
        if (actual == expected) {
            val valid = prose.all { it.payload.number(4) == 3L && it.payload.bytes(31) == null && it.row.str("status") == "DONE" }
            if (valid) return List(text.size) { Coverage.Present(indices) }
            // A cancelled response can be replayed by session/load yet omitted from the next model input.
            if (frozen && stopped.bodySlots.size == 1 && original.agyRevisionText() == expected &&
                expected.hasVisibleAgyText() && turn.last().cancelledBody(expected) && closedCancellation(steps, turn)
            ) return listOf(Coverage.Missing)
            return List(text.size) { Coverage.Unknown }
        }
        // A shared prefix is useful for locating a repair, never a receipt for the rest of the slot.
        val matched = expected.commonPrefixWith(actual).length
        var offset = 0
        return text.map { value ->
            val length = (matched - offset).coerceIn(0, value.length)
            offset += value.length
            Coverage.Different(indices, value.encodeToByteArray(0, length).size)
        }
    }

    private fun Step.cancelledBody(expected: String): Boolean {
        val meta = payload.message(5) ?: return false
        val body = payload.message(20) ?: return false
        val error = payload.message(31) ?: return false
        return kind == 15 && payload.fields() == setOf(1, 4, 5, 20, 31) &&
            payload.number(1) == 15L && payload.number(4) == 7L && meta.number(3) == 2L && 9 !in meta.fields() &&
            body.fields() == setOf(1, 8, 12) && body.number(12) == 18L && body.text(1) == expected && body.text(8) == expected &&
            error.fields() == setOf(2, 7) && error.number(7) == 2L && error.text(2) == "context canceled by user" &&
            row.str("type") == "PLANNER_RESPONSE" && row.str("source") == "MODEL" && row.str("status") == "ERROR" &&
            row["error_code"] == JsonPrimitive(2) && row.str("error") == error.text(2) && row.str("content") == expected &&
            "tool_calls" !in row
    }

    private fun Step.restartNotice(sid: String, execution: String): Boolean {
        val meta = payload.message(5) ?: return false
        val notification = payload.message(114) ?: return false
        val event = notification.message(4) ?: return false
        val notice = "[Notice] All your subagents and background tasks have been stopped due to server restart. " +
            "If you want a subagent to continue working, it needs to be revived by sending it a new message. " +
            "If resuming work, please check on status and restart as needed."
        val rendered = notification.text(1) ?: return false
        return kind == 101 && payload.fields() == setOf(1, 4, 5, 114) &&
            payload.number(1) == 101L && payload.number(4) == 3L && meta.number(3) == 5L && meta.text(12) == execution &&
            event.fields() == setOf(1, 2, 3, 4, 5, 6, 11) && event.text(2) == sid && event.text(3) == "system" &&
            event.number(5) == 1L && event.number(11) == 1L && event.text(4) == notice &&
            rendered.endsWith(" sender=system priority=MESSAGE_PRIORITY_LOW content=$notice") &&
            row.str("type") == "SYSTEM_MESSAGE" && row.str("source") == "SYSTEM" && row.str("status") == "DONE" &&
            row.str("content")?.endsWith("\n$rendered\n</SYSTEM_MESSAGE>") == true
    }

    private fun WorkingCopy.closedCancellation(steps: List<Step>, turn: List<Step>): Boolean {
        val question = turn.first()
        val answer = turn.last()
        val meta = question.payload.message(5) ?: return false
        val execution = meta.text(12) ?: return false
        if (turn.size != 2 && !(turn.size == 3 && turn[1].restartNotice(sessionId, execution))) return false
        if (question.payload.number(1) != 14L || question.payload.number(4) != 3L || meta.number(3) != 4L ||
            question.payload.bytes(31) != null || question.row.str("type") != "USER_INPUT" ||
            question.row.str("source") != "USER_EXPLICIT" || question.row.str("status") != "DONE"
        ) return false
        if (steps.any {
                it.index > answer.index && it.kind == 23 ||
                    it.index !in question.index..answer.index && it.payload.message(5)?.text(12) == execution
            }
        ) return false
        // Check this execution's own end, even if a later turn has already closed.
        val executor = db.rawQuery(
            "SELECT idx,length(data) FROM executor_metadata WHERE instr(data, CAST(? AS BLOB)) > 0",
            arrayOf(execution),
        ).use {
            if (it.count != 1 || !it.moveToFirst()) return false
            AgyProto(blob("executor_metadata", "data", it.getInt(0), it.getInt(1)))
        }
        if (executor.text(9) != execution || executor.number(3) != answer.index.toLong() || executor.number(1) != 2L) return false
        return db.rawQuery(
            "SELECT status,error_details FROM steps WHERE idx BETWEEN ? AND ? AND has_subtrajectory=0 ORDER BY idx",
            arrayOf(question.index.toString(), answer.index.toString()),
        ).use { rows ->
            turn.all { step ->
                rows.moveToNext() && rows.getLong(0) == step.payload.number(4) &&
                    if (step === answer) rows.getBlob(1).contentEquals(step.payload.bytes(31)) else rows.isNull(1)
            }
        }
    }

    private fun continuationRanges(tail: List<Step>, pending: AgyPendingTurn): List<IntRange> {
        if (pending.continuations.isEmpty()) return emptyList()
        val users = tail.indices.filter { tail[it].explicitUser }
        if (users.size == 1) return emptyList()
        val task = requireNotNull(pending.workId)
        val header = "Content of rikkihub://work/$task/continuation:\n"
        val first = requireNotNull(AgyMixedHistory.stoppedProse(tail.take(users[1])))
        val accepted = StringBuilder(first.joinToString("") { it.payload.message(20)?.text(1).orEmpty() })
        return buildList {
            for (index in 1 until users.size) {
                val start = users[index]
                val end = users.getOrNull(index + 1) ?: tail.size
                val question = tail[start]
                val input = requireNotNull(question.payload.message(19))
                val rendered = input.text(2).orEmpty()
                if (!rendered.startsWith(header)) break
                val resource = JsonInstant.parseToJsonElement(rendered.removePrefix(header)) as JsonObject
                val anchor = pending.continuations[index - 1]
                require(resource.str("source") == "RikkiHub" && resource.str("task") == task &&
                    resource.str("type") == "continue_truncated_text" && resource.str("anchor") == anchor &&
                    anchor.isNotEmpty() && accepted.endsWith(anchor) && input.messages(9).isEmpty() &&
                    question.payload.number(4) == 3L && question.row.str("status") == "DONE")
                val prose = requireNotNull(AgyMixedHistory.stoppedProse(tail.subList(start, end)))
                if (index < users.lastIndex) {
                    val answer = prose.joinToString("") { it.payload.message(20)?.text(1).orEmpty() }
                    require(answer.startsWith(anchor))
                    accepted.append(answer, anchor.length, answer.length)
                }
                add(question.index..tail[end - 1].index)
            }
        }
    }

    private fun stoppedContinuations(linux: File, cli: ConversationCliSession, steps: List<Step>): List<IntRange> =
        cli.pendingTurns().flatMap { encoded ->
            val pending = JsonInstant.decodeFromString<AgyPendingTurn>(encoded)
            val owner = pending.candidate
            if (!pending.stoppedByUser || pending.continuations.isEmpty() ||
                owner.acpSessionId != cli.acpSessionId || owner.agyRevision != cli.agyRevision ||
                owner.agyRevisionProof != cli.agyRevisionProof || owner.localBinding != cli.localBinding ||
                owner.hostKey != cli.hostKey || owner.runtimeGeneration != cli.runtimeGeneration ||
                owner.agyLoginSource != cli.agyLoginSource || owner.agyBindingId != cli.agyBindingId
            ) return@flatMap emptyList()
            val tail = requireNotNull(verifiedTail(linux, pending))
            require(matchesInput(AgyProfileStore.cliDataDir(linux), pending, tail.first()))
            val ranges = continuationRanges(tail, pending)
            if (ranges.isNotEmpty()) {
                val end = ranges.last().last + 1
                val start = tail.first().index
                require(AgyWindow.contentHash(steps.subList(start, end)) == AgyWindow.contentHash(tail.take(end - start)))
            }
            ranges
        }

    private fun matchesInput(
        data: File,
        pending: AgyPendingTurn,
        input: AgyHistoryRewriter.Step,
    ): Boolean {
        val sid = pending.candidate.acpSessionId ?: return false
        if (!input.explicitUser || input.payload.number(4) != 3L || input.row.str("status") != "DONE") return false
        val body = input.payload.message(19) ?: return false
        val text = body.messages(3).joinToString("") { it.text(1).orEmpty() }
        if (pending.promptHash != CliPrompts.hash(text) && pending.promptHash != CliPrompts.hash(body.text(2).orEmpty())) {
            return false
        }
        val media = body.messages(9)
        if (media.size != pending.media.size) return false
        val brain = checked(data, "brain/$sid")
        for ((i, item) in media.withIndex()) {
            val file = resolveSessionMediaFile(data, brain, item.text(5)) ?: return false
            if (file.parentFile != File(brain, ".user_uploaded") || file.attachmentDigest() != pending.media[i]) return false
        }
        return true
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
            if (expectedDigest.isEmpty()) return false
            val rawPath = item.text(5)
            val candidate = resolveSessionMediaFile(data, brainDir, rawPath) ?: return false
            if (candidate.parentFile != File(brainDir, ".user_uploaded") ||
                runCatching { candidate.attachmentDigest() }.getOrNull() != expectedDigest
            ) return false
        }
        val prose = AgyMixedHistory.stoppedProse(turn) ?: return false
        return prose.all { it.payload.number(4) == 3L && it.payload.bytes(31) == null } &&
            displayedAnswer == prose.joinToString("\n\n") { it.payload.message(20)?.text(1).orEmpty() }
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
    private class ClosedStep(
        val kind: Int,
        val row: JsonObject,
        val payload: String,
        val index: Int? = null,
        val attempt: String? = null,
    )

    private fun verifiedTail(linux: File, pending: AgyPendingTurn): List<Step>? =
        withVerifiedTail(linux, pending) { _, tail -> tail }

    private fun <T> withVerifiedTail(
        linux: File,
        pending: AgyPendingTurn,
        read: WorkingCopy.(List<Step>, List<Step>) -> T,
    ): T? {
        val cursor = pending.cursor ?: return null
        val sid = cursor.sessionId
        if (sid != pending.candidate.acpSessionId) return null
        val data = AgyProfileStore.cliDataDir(linux)
        val first = cursor.step + 1
        if (pending.candidate.agyRevision != null) {
            val owner = Uuid.parse(requireNotNull(revision(linux, sid).parentFile).name)
            if (this.linux(owner, pending.candidate) != linux || pending.candidate.agyRevisionProof == null) return null
        }
        return AgyHistoryRewriter.withCopy(data, sid, SQLiteDatabase.OPEN_READONLY) { copy ->
            val steps = copy.receiptSteps(first)
            if (steps.size < first) return@withCopy null
            pending.candidate.agyRevisionProof?.let { proof ->
                replayBinding(linux, sid).verify(proof, steps.take(first), prefix = true)
            }
            if (first == steps.size) return@withCopy copy.read(steps, emptyList())
            val delta = AgyProfileStore.transcriptSince(data, cursor, singleInput = false) ?: return@withCopy null
            if (first + delta.steps.size != steps.size || delta.steps.firstOrNull()?.str("type") != "USER_INPUT") {
                return@withCopy null
            }
            val tail = steps.drop(first)
            val next = tail.filter { it.explicitUser }.getOrNull(pending.continuations.size + 1)?.index ?: steps.size
            copy.read(steps, tail.take(next - first))
        }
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
                if (assets.isDirectory) copyStepAssets(assets, File(folder, path))
                for (item in step.payload.message(19)?.messages(9).orEmpty()) {
                    val name = item.text(5)?.substringAfterLast('/') ?: continue
                    if (!name.startsWith("uploaded_media_")) continue
                    val media = "brain/$sid/.user_uploaded/$name"
                    if (!File(folder, media).exists()) copyFile(checked(data, media), File(folder, media))
                }
                ClosedStep(step.kind, step.row, step.payload.rewrite().toByteString().base64(), step.index, pending.attemptId)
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
        if (pending.stoppedByUser || previous?.stopped != null || previous != null && previous.id != pending.reply) return null
        val sid = pending.candidate.acpSessionId ?: return null
        val archive = checked(parent(id), "receipt-${pending.reply}")
        val data: File
        val tail = if (archive.isDirectory) {
            data = archive
            JsonInstant.decodeFromString<List<ClosedStep>>(checked(archive, "steps").readText()).mapIndexed { index, row ->
                if (row.attempt != null && row.attempt != pending.attemptId) return null
                val original = row.index ?: pending.cursor?.let { it.step + 1 + index } ?: return null
                AgyHistoryRewriter.Step(original, row.kind, row.row, AgyProto(checkNotNull(row.payload.decodeBase64()).toByteArray()))
            }
        } else {
            if (linux == null) return null
            data = AgyProfileStore.cliDataDir(linux)
            verifiedTail(linux, pending) ?: return null
        }
        if (!matchesInput(data, pending, tail.firstOrNull() ?: return null)) return null
        val turns = tail.indices.filter { tail[it].explicitUser }
        if (turns.size != 1 + pending.continuations.size) return null
        var reply = previous ?: UIMessage.assistant("").copy(id = pending.reply, parts = emptyList())
        val notices = mutableListOf<UIMessage.CliNotice>()
        val result = StringBuilder()
        for (segment in 0..pending.continuations.size) {
            val start = tail[turns[segment]]
            val end = turns.getOrNull(segment + 1) ?: tail.size
            val run = tail.subList(turns[segment] + 1, end)
            val execution = start.payload.message(5)?.text(12) ?: return null
            val last = run.lastOrNull { it.kind != 101 && it.kind != 23 } ?: return null
            if (last.kind != 15 || last.row.str("source") != "MODEL" || start.row.str("status") != "DONE") return null
            if (last.payload.message(5)?.text(12) != execution || last.row.str("status") != "DONE") return null
            val response = last.payload.message(20) ?: return null
            if (response.messages(7).isNotEmpty() || response.text(1) != last.row.str("content") ||
                segment == pending.continuations.size && response.number(12) != 2L) return null
            val answer = response.text(1)?.takeIf { it.hasVisibleAgyText() } ?: return null
            pending.attemptId?.let { attempt ->
                for (step in run) {
                    if (step.kind == 23 && AgyGenerationEvidence.checkpoint(step, execution)) {
                        notices += UIMessage.CliNotice(attempt, segment, "compacted", step.index)
                    }
                }
            }
            val calls = run.filter {
                it.kind == 15 && it.payload.message(5)?.text(12) == execution && it.row.str("source") == "MODEL"
            }.flatMap { it.payload.message(20)?.messages(7).orEmpty() }
            for (call in calls) {
                val id = call.text(1) ?: return null
                if (calls.count { it.text(1) == id } != 1) continue
                val existing = reply.getTools().singleOrNull { it.toolCallId == id }
                if (existing != null && (existing.approvalState is ToolApprovalState.Denied ||
                        existing.isExecuted && !AcpParts.hasPlaceholderOutput(existing) &&
                        AcpParts.unconfirmedWorkspace(existing) == null)
                ) continue
                val receipt = run.singleOrNull { it.receiptOf(call, execution) } ?: continue
                val name = call.text(2) ?: continue
                val args = call.text(3)?.let(JsonInstant::parseToJsonElement)
                if (existing != null && (existing.toolName.removePrefix(AcpParts.TOOL_PREFIX) != name ||
                        args != null && existing.inputAsJson() != args)
                ) continue
                val status = when (receipt.terminalResult) {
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
                    args?.let { put("rawInput", it) }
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
        if (notices.isNotEmpty()) reply = reply.copy(cliNotices = UIMessage.CliNotice.merge(reply.cliNotices, notices))
        return if (result.length == visible.length) reply else reply.copy(
            parts = reply.parts + UIMessagePart.Text(result.substring(visible.length)))
    }

    private fun receiptSteps(data: File, sid: String) =
        AgyHistoryRewriter.withCopy(data, sid, SQLiteDatabase.OPEN_READONLY) { it.receiptSteps() }

    private fun WorkingCopy.receiptSteps(boundary: Int = -1): List<Step> {
        val steps = steps()
        if (steps.size == boundary) return steps
        val last = steps.last()
        val executor = AgyProto(blob("executor_metadata", "data", rowCount("executor_metadata") - 1))
        require((executor.number(3) ?: 0L) == last.index.toLong() && executor.text(9) == last.payload.message(5)?.text(12))
        return steps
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
            digest(Replay.mixed(steps).text, "s$size.${steps.size}", AgyWindow.contentHash(steps))

        fun verify(proof: String, steps: List<AgyHistoryRewriter.Step>, prefix: Boolean): Replay {
            val size = size(proof)
            val physical = physical(proof)
            require(if (prefix) steps.size >= physical else steps.size == physical)
            val replay = Replay.mixed(steps, physical)
            val actual = if (proof.startsWith('m') || proof.startsWith('s')) {
                val sealed = steps.subList(0, physical)
                val native = if (proof.startsWith('s')) AgyWindow.contentHash(sealed) else AgyWindow.hash(sealed, legacy = false)
                digest(replay.text, "${proof.first()}$size.$physical", native)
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
            private val mixed = Regex("[ms](0|[1-9][0-9]{0,8})[.](0|[1-9][0-9]{0,8})[.][0-9a-f]{64}")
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
        start: Int = 0,
    ): String = stage(
        id, cli, sourceLinux, entries, start, archive = if (keepTurns == null) null else Archive.SELECTION,
        revoke = revoke, keepTurns = keepTurns,
    ).first

    /** Reinsert the deleted rows in their original trajectory, then preserve the later questions. */
    fun prepareUndo(
        id: Uuid,
        cli: ConversationCliSession,
        beforeCli: ConversationCliSession,
        beforeLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        tailStart: Int,
        start: Int = 0,
    ): String {
        require(cli.acpSessionId == beforeCli.acpSessionId && cli.localBinding == beforeCli.localBinding &&
            cli.hostKey == beforeCli.hostKey && cli.runtimeGeneration == beforeCli.runtimeGeneration &&
            cli.agyLoginSource == beforeCli.agyLoginSource && cli.agyBindingId == beforeCli.agyBindingId)
        val boundary = if (beforeCli.agyRevision == cli.agyRevision) entries.size else tailStart
        return stage(id, beforeCli, beforeLinux, entries, start, revoke = true, targetCli = cli, tailStart = boundary).first
    }

    fun prepareWindow(
        id: Uuid,
        cli: ConversationCliSession,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int,
    ): String {
        require(entries.none {
            it.deleted || it.before != it.after || it.removedToolIds.isNotEmpty() ||
                it.toolOutputChanges.isNotEmpty() || it.mediaChanged
        })
        return stage(id, cli, linux(id, cli), entries, start, archive = Archive.SUFFIX, revoke = true).first
    }

    /** Keep the unfiltered source outside the mount for undo and one-turn selections. */
    fun prepareSelection(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int = 0,
    ): String = stage(id, cli, sourceLinux, entries, start, archive = Archive.SELECTION, revoke = true).first

    /** The caller has stopped the source writer and checked the original host and login. */
    fun sealForBinding(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int,
    ): ConversationCliSession = synchronized(lock(id)) {
        val (key, proof) = stage(id, cli, sourceLinux, entries, start, archive = Archive.BINDING, revoke = true)
        cli.copy(agyRevision = key, agyRevisionProof = proof, agyRevisionPending = true, agyForkFromSid = null)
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
        start: Int = 0,
    ): String {
        require(sourceId != targetId && targetCli.acpSessionId == sourceCli.acpSessionId)
        require(keepTurns > 0 || keepTurns == 0 && entries.firstOrNull()?.assistant == true)
        val sourceKey = sourceCli.agyRevision
        val lease = Uuid.random().toString()
        if (sourceKey != null) synchronized(lock(sourceId)) {
            prepared.getOrPut(sourceId) { mutableMapOf() }[lease] = sourceKey
        }
        try {
            return stage(
                sourceId, sourceCli, sourceLinux, entries, start, archive = Archive.SELECTION,
                keepTurns = keepTurns, revoke = true, targetId = targetId, targetCli = targetCli,
                allowTrailingAppends = allowTrailingAppends,
            ).first
        } finally {
            if (sourceKey != null) releasePrepared(sourceId, lease)
        }
    }

    private enum class Archive { SUFFIX, SELECTION, BINDING }

    private class BindingCopy(val source: String?, val restore: AgyWindow?) {
        var adopted: String? = null
    }

    private fun stage(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int = 0,
        archive: Archive? = null,
        revoke: Boolean = false,
        keepTurns: Int? = null,
        targetId: Uuid = id,
        targetCli: ConversationCliSession = cli,
        allowTrailingAppends: Boolean = false,
        tailStart: Int? = null,
    ): Pair<String, String> = synchronized(lock(targetId)) {
        require(start in 0..entries.size)
        val sid = requireNotNull(cli.acpSessionId)
        val key = Uuid.random().toString()
        ownership(targetId, key, targetCli)
        val origin = sourceLinux.canonicalFile
        if (!origin.isDirectory) throw MissingNativeSessionException("Source AGY environment unavailable")
        require(!Files.isSymbolicLink(sourceLinux.toPath()))
        val revisions = checked(privateDir.canonicalFile, "agy-revisions")
        val previous = cli.agyRevision?.let { resolve(id, cli) }
        fun verifySource() {
            require(sourceLinux.canonicalFile == origin)
            if (cli.agyRevision == null) require(!origin.startsWith(revisions))
            else {
                val (dir, window) = resolve(id, cli)
                require(origin == checked(dir, "linux") && window?.encode() == previous?.second?.encode())
            }
        }
        verifySource()
        val from = AgyProfileStore.cliDataDir(origin)
        require(from.canonicalFile == from)
        if (!from.isDirectory) throw MissingNativeSessionException("Source AGY data directory absent for $sid")
        val snapshot = Snapshot(from, sid, allowTrailingAppends)
        val prior = previous?.second
        createDirectory(revisions)
        val parent = parent(targetId)
        createDirectory(parent)
        val staging = checked(parent, ".pending-$key")
        require(staging.mkdir())
        try {
            val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
            val active = if (prior == null) target else File(staging, "active")
            snapshot.copy(active)
            val verified = if (previous != null || cli.pendingTurns().isNotEmpty()) {
                val steps = AgyHistoryRewriter.mixedReplay(active, sid)
                if (previous != null) replayBinding(origin, sid).verify(requireNotNull(cli.agyRevisionProof), steps, prefix = true)
                val segments = stoppedContinuations(origin, cli, steps)
                if (segments.isEmpty()) steps else AgyHistoryRewriter.editCopy(active, sid) { copy ->
                    require(segments.all { it.first >= (prior?.sealedSteps ?: 0) })
                    AgyMixedHistory.removeStoppedContinuations(copy, steps, segments)
                    copy.steps()
                }
            } else null
            val archived = prior?.let {
                val archived = Snapshot(checked(previous.first, "full"), sid)
                archived.copy(target)
                if (prior.legacy) require(archived.legacyDigest() == prior.fullHash)
                else prior.verifyFull(AgyHistoryRewriter.mixedReplay(target, sid))
                val priorRows = if (tailStart == null) entries else entries.subList(0, tailStart)
                prior.merge(target, active, sid, priorRows, id, keepTurns)
                require(WorkspaceSafeDelete.deleteTreeNoFollow(active))
                archived
            }
            val tail = if (tailStart == null) emptyList() else entries.drop(tailStart)
            if (tail.isNotEmpty()) {
                val added = tail.map { it.copy(turnIndex = null) }
                val linux = linux(id, targetCli)
                val binding = replayBinding(linux, sid)
                AgyMixedHistory.merge(target, AgyProfileStore.cliDataDir(linux), sid, added, null, id, history = entries) { steps ->
                    binding.verify(requireNotNull(targetCli.agyRevisionProof), steps, prefix = true)
                }
            }
            val full = when {
                keepTurns != null -> null
                prior == null && verified != null && tail.isEmpty() -> verified
                else -> AgyHistoryRewriter.mixedReplay(target, sid)
            }
            if (full != null) AgyMixedHistory.verifyTurns(full, entries)
            val count = if (keepTurns == null) entries.size else AgyMixedHistory.assignTurns(entries).count { it < keepTurns }
            require(start <= count)
            val prefix = stageMedia(
                target, sid, entries.subList(0, count), full, previous?.first, staging.takeIf { targetId == id },
            )
            val project = start > 0 || prefix.any {
                it.deleted || it.changed || it.stoppedByUser || revoke && it.selectionChanged
            }
            val fullHash = if (archive != null && project) {
                // Never mount the recovery source. A child owns only the prefix up to the click.
                val closed = File(staging, if (archive == Archive.BINDING) "source" else "full")
                Snapshot(target, sid).copy(closed)
                val baseline = if (archive == Archive.BINDING && prefix.any { it.historyAccess != null }) {
                    AgyHistoryRewriter.editCopy(closed, sid) { copy ->
                        val originals = prefix.map { it.original().copy(historyAccess = it.historyAccess) }
                        AgyMixedHistory.rewrite(copy, originals, 0, false, id)
                        copy.steps()
                    }
                } else if (keepTurns == null) requireNotNull(full) else {
                    AgyHistoryRewriter.editCopy(closed, sid) { copy ->
                        val originals = prefix.map { it.forkOriginal ?: it.original() }
                        AgyMixedHistory.truncate(copy, originals, keepTurns, id)
                        copy.steps()
                    }
                }
                AgyWindow.contentHash(baseline)
            } else null
            val tools = full?.any { it.kind == 132 || it.kind == 15 && it.payload.message(20)?.messages(7).orEmpty().isNotEmpty() } == true
            if (keepTurns != null || project || tools) {
                AgyHistoryRewriter.rewrite(target, sid, prefix, start, revoke, id, keepTurns)
            }
            val steps = if (!project && !tools && full != null) full else AgyHistoryRewriter.mixedReplay(target, sid)
            val window = fullHash?.let {
                val hidden = prefix.indices.filter { index -> prefix[index].forkOriginal?.deleted == true }
                AgyWindow.capture(steps, count - hidden.size, start - hidden.count { index -> index < start },
                    it, archive != Archive.SUFFIX)
            }
            val size = prefix.subList(start, count).count { !it.deleted }
            if (archive != null || prefix.any { it.restoreMedia != null }) verifyMedia(target, sid, steps)
            val ownerWindow = if (archive == Archive.BINDING) null else window
            val published = publish(targetId, key, targetCli, staging, ownerWindow, size, steps) {
                verifySource()
                archived?.verify()
                snapshot.verify()
            }
            if (archive == Archive.BINDING) {
                bindingCopies.getOrPut(id) { mutableMapOf() }[key] = BindingCopy(cli.agyRevision, window)
            } else if (targetId != id || tailStart != null) {
                prepared.getOrPut(targetId) { mutableMapOf() }[key] = targetCli.agyRevision
            }
            published
        } catch (failure: Throwable) {
            cleanup(staging, failure)
            throw failure
        }
    }

    @kotlinx.serialization.Serializable
    private data class MediaSource(
        val execution: String,
        val slots: List<MediaSlot>,
        val items: List<String>,
        val log: JsonObject,
        val references: Map<Int, List<String>>,
    ) {
        fun indices(selected: List<MediaSlot>, matches: (Int, Int) -> Boolean = { _, _ -> true }): List<Int> {
            var first = 0
            return selected.mapIndexed { index, slot ->
                val last = slots.size - selected.size + index
                (first..last).single { slots[it] == slot && matches(index, it) }.also { first = it + 1 }
            }
        }
    }

    /** Keep only the original attachment blocks and their files outside the mount. The current
     * question, context, later answers and permissions are never taken from an old revision. */
    private fun stageMedia(
        data: File,
        sid: String,
        entries: List<Entry>,
        full: List<Step>?,
        previous: File?,
        staging: File?,
    ): List<Entry> {
        val sources = previous?.let { checked(it, "media") }?.takeIf { it.isDirectory }
        if (sources == null && entries.none { it.mediaChanged || it.forkOriginal?.mediaChanged == true ||
                staging == null && it.media.isNotEmpty() }) return entries
        val users = (full ?: AgyHistoryRewriter.mixedReplay(data, sid)).filter { it.explicitUser }
        val uploads = checked(data, "brain/$sid/.user_uploaded")
        var turn = -1
        return entries.map { entry ->
            if (entry.assistant) return@map entry
            val step = users[++turn]
            if (entry.deleted && entry.forkOriginal == null) return@map entry
            val execution = step.payload.message(5)?.text(12)
            val name = execution?.takeIf { it.isNotBlank() }?.let(CliPrompts::hash)
            val source = if (name == null || sources == null) null else checked(sources, name).takeIf { it.isDirectory }
            val dest = if (name == null || staging == null) null else checked(staging, "media/$name")
            if (source != null && dest != null) copyTree(source, dest)
            if (!entry.mediaChanged && entry.forkOriginal?.mediaChanged != true &&
                (staging != null || entry.media.isEmpty())) return@map entry
            val input = requireNotNull(step.payload.message(19))
            val media = input.messages(9)
            val actual = verifyMedia(data, sid, listOf(step))
            val binary = entry.media.filter { it.reference == null }.map { it.digest } == actual
            if (staging == null && entry.media.isNotEmpty()) require(binary)
            val parts = input.messages(3)
            val references = if (entry.media.none { it.reference != null }) emptyMap() else {
                AgyHistoryText.referenceSlots(parts, entry.originalTextParts).mapValues { (_, slots) ->
                    slots.map { parts[it].rewrite().toByteString().base64() }
                }
            }
            if (source == null && dest != null && entry.retainedMedia != null && binary && entry.media.isNotEmpty() &&
                references.keys == entry.media.indices.filterTo(hashSetOf()) { entry.media[it].reference != null }
            ) {
                val record = MediaSource(requireNotNull(execution), entry.media, media.map { it.rewrite().toByteString().base64() },
                    AgyHistoryLogs.mediaRecord(step.row), references)
                require(dest.mkdirs())
                for ((i, item) in media.withIndex()) {
                    val file = checked(uploads, requireNotNull(item.text(5)).substringAfterLast('/'))
                    val saved = checked(dest, actual[i])
                    if (absent(saved)) copyFile(file, saved)
                    require(saved.attachmentDigest() == actual[i])
                }
                val encoded = JsonInstant.encodeToString(record)
                AgyRestoreOwnership.write(checked(dest, "${CliPrompts.hash(encoded)}.json"), encoded)
            }
            fun recover(change: Entry): Entry {
                val selected = change.restoreMedia ?: return change
                require(source != null && binary)
                val manifest = checked(source, requireNotNull(source.list()).single { it.endsWith(".json") })
                val encoded = manifest.readText()
                require(CliPrompts.hash(encoded) == manifest.nameWithoutExtension)
                val record = JsonInstant.decodeFromString<MediaSource>(encoded)
                val binaries = record.slots.indices.filter { it !in record.references }
                require(record.execution == execution && record.items.size == binaries.size)
                val originals = record.items.map { AgyProto(requireNotNull(it.decodeBase64()).toByteArray()) }
                val paths = originals.map { requireNotNull(it.text(5)) }
                fun binaryIndices(slots: List<Int>) = binaries.indices.filter { binaries[it] in slots }
                val activeBinaries = change.media.indices.filter { change.media[it].reference == null }
                val from = record.indices(change.media) { index, slot ->
                    val reference = record.references[slot]
                    if (reference != null) reference == references[index] else {
                        val native = media[activeBinaries.indexOf(index)]
                        originals[binaries.indexOf(slot)].rewrite().contentEquals(native.rewrite())
                    }
                }
                val current = binaryIndices(from)
                require(AgyHistoryLogs.media(record.log, paths, current.associateWith { paths[it] }) ==
                    AgyHistoryLogs.mediaRecord(step.row))
                val to = record.indices(selected)
                val blocks = buildMap {
                    for ((i, slot) in to.withIndex()) {
                        val fields = record.references[slot] ?: continue
                        put(i, fields.map { requireNotNull(it.decodeBase64()).toByteArray() })
                    }
                }
                val wanted = binaryIndices(to)
                val items = wanted.map { slot ->
                    val digest = record.slots[binaries[slot]].digest
                    val file = checked(uploads, paths[slot].substringAfterLast('/'))
                    require(file.parentFile == uploads && paths[slot].endsWith("/brain/$sid/.user_uploaded/${file.name}"))
                    if (absent(file)) copyFile(checked(source, digest), file)
                    require(file.attachmentDigest() == digest)
                    originals[slot].rewrite()
                }
                val log = AgyHistoryLogs.media(record.log, paths, wanted.associateWith { paths[it] })
                return change.copy(restoredMedia = AgyHistoryRewriter.RestoredMedia(items, log, blocks))
            }
            val result = recover(entry)
            for ((slot, name) in result.detachedDocuments) {
                val selected = result.restoreMedia ?: result.media
                val blocks = if (result.restoredMedia == null) {
                    references.getValue(slot).map { requireNotNull(it.decodeBase64()).toByteArray() }
                } else result.restoredMedia.references.getValue(slot)
                val expanded = blocks.joinToString("") { requireNotNull(AgyProto(it).text(1)) }
                val open = "<UploadFile name=\"$name\">\n```\n"
                val close = "\n```\n</UploadFile>"
                require(expanded.startsWith(open) && expanded.endsWith(close) &&
                    CliPrompts.hash(expanded.substring(open.length, expanded.length - close.length)) == selected[slot].digest)
            }
            entry.forkOriginal?.let { result.copy(forkOriginal = recover(it)) } ?: result
        }
    }

    private fun publish(
        id: Uuid,
        key: String,
        cli: ConversationCliSession,
        staging: File,
        window: AgyWindow?,
        size: Int,
        steps: List<AgyHistoryRewriter.Step>,
        verify: () -> Unit,
    ): Pair<String, String> {
        val sid = requireNotNull(cli.acpSessionId)
        val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
        val proof = ReplayBinding(id, key, sid).mixedProof(size, steps)
        for (relative in listOf("cache", "annotations", "brain/$sid/.system_generated/messages")) {
            val directory = File(target, relative)
            if (!directory.isDirectory) require(directory.mkdirs())
        }
        for ((name, value) in listOf("replay.sha256" to proof, "owner" to ownerText(id, key, cli, window))) {
            FileOutputStream(File(staging, name)).use {
                it.write(value.encodeToByteArray())
                it.fd.sync()
            }
        }
        staging.walkBottomUp().filter(File::isDirectory).forEach(::syncDirectory)
        verify()
        val destination = root(id, key)
        require(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS))
        Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        try {
            syncDirectory(parent(id))
        } catch (failure: Throwable) {
            cleanup(destination, failure)
            throw failure
        }
        return key to proof
    }

    /** A fork becomes a candidate only after the writer exits and its committed WAL is included. */
    fun adoptForkedSession(
        id: Uuid,
        oldCli: ConversationCliSession,
        newCli: ConversationCliSession,
    ): Pair<String, String> = synchronized(lock(id)) {
        val oldKey = requireNotNull(oldCli.agyRevision)
        val (oldDir, window) = resolve(id, oldCli)
        val newSid = requireNotNull(newCli.acpSessionId)
        val oldSid = requireNotNull(oldCli.acpSessionId)
        require(newSid != oldSid && Uuid.parse(newSid).toString() == newSid)
        require(window == null || window.selection && oldCli.agyForkFromSid == oldSid)
        val binding = bindingCopies[id]?.get(oldKey)
        val oldLinux = checked(oldDir, "linux")
        val data = AgyProfileStore.cliDataDir(oldLinux)
        val oldProof = requireNotNull(oldCli.agyRevisionProof)
        val oldSnapshot = Snapshot(data, oldSid)
        val (trajectory, original, compact) = AgyHistoryRewriter.withCopy(data, oldSid, SQLiteDatabase.OPEN_READONLY) {
            Triple(it.trajectory, it.steps(), it.logs.rows(preview = true))
        }
        replayBinding(oldLinux, oldSid).verify(oldProof, original, prefix = false)
        val snapshot = Snapshot(data, newSid)
        val key = Uuid.random().toString()
        ownership(id, key, newCli)
        val staging = checked(parent(id), ".pending-$key")
        require(staging.mkdir())
        try {
            val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
            snapshot.copy(target, includeAssets = false)
            val sealed = AgyHistoryRewriter.editCopy(target, newSid) { copy ->
                require(copy.trajectory != trajectory)
                val parents = copy.rowCount("parent_references")
                require((0 until parents).any { index ->
                    val ref = AgyProto(copy.blob("parent_references", "data", index))
                    ref.text(1) == trajectory && ref.text(6) == oldSid
                }) { "Forked session does not reference the selected source" }
                val steps = copy.steps()
                verifyForkedPrefix(original, steps)
                installForkAssets(data, oldSid, original, compact, copy)
                copy.steps()
            }
            require(verifyMedia(data, oldSid, original) == verifyMedia(target, newSid, sealed))
            val restore = (binding?.restore ?: window)?.let { prior ->
                val closed = checked(oldDir, if (binding == null) "full" else "source")
                val full = File(staging, "full")
                Snapshot(target, newSid).copy(full, includeAssets = false)
                val hash = AgyHistoryRewriter.withCopy(closed, oldSid, SQLiteDatabase.OPEN_READONLY) { source ->
                    val baseline = source.steps()
                    prior.verifyFull(baseline)
                    AgyHistoryRewriter.editCopy(full, newSid) { destination ->
                        AgyMixedHistory.copyForkSource(source, destination)
                        installForkAssets(closed, oldSid, baseline, source.logs.rows(preview = true), destination)
                        AgyWindow.contentHash(destination.steps())
                    }
                }
                AgyWindow.capture(sealed, prior.count, prior.start, hash, selection = true)
            }
            val result = publish(id, key, newCli, staging, restore, ReplayBinding.size(oldProof), sealed) {
                oldSnapshot.verify()
                snapshot.verify()
            }
            if (binding != null) binding.adopted = key
            else prepared.getOrPut(id) { mutableMapOf() }[key] = oldKey
            result
        } catch (failure: Throwable) {
            cleanup(staging, failure)
            throw failure
        }
    }

    private fun verifyForkedPrefix(
        source: List<AgyHistoryRewriter.Step>,
        fork: List<AgyHistoryRewriter.Step>,
    ) {
        require(source.size == fork.size && Replay.mixed(source).text == Replay.mixed(fork).text)
        // The fork has no transcript before the first prompt. Compare the ordered native records,
        // including the call arguments, result owner, checkpoint range, and each media slot.
        for (index in source.indices) {
            val before = source[index]
            val after = fork[index]
            require(before.index == index && after.index == index && before.kind == after.kind &&
                before.explicitUser == after.explicitUser &&
                before.payload.rewrite().contentEquals(after.payload.rewrite())
            ) { "Forked session changed step $index" }
        }
    }

    private fun verifyMedia(
        data: File,
        sid: String,
        steps: List<AgyHistoryRewriter.Step>,
    ): List<String> = buildList {
        val brain = File(data, "brain/$sid")
        for (step in steps) {
            if (step.kind != 14) continue
            for (item in step.payload.message(19)?.messages(9).orEmpty()) {
                val path = requireNotNull(item.text(5))
                val expected = item.message(23)?.text(1)
                val file = requireNotNull(resolveSessionMediaFile(data, brain, path)) { "Missing native media at step ${step.index}" }
                require(file.parentFile == File(brain, ".user_uploaded") &&
                    (path.endsWith("/brain/$sid/.user_uploaded/${file.name}") || !expected.isNullOrEmpty()))
                val digest = file.attachmentDigest()
                require(expected.isNullOrEmpty() || expected == digest) { "Native media changed at step ${step.index}" }
                add(digest)
            }
        }
    }

    /** AGY copies the steps verbatim, including references into the old brain, but not its files.
     * Only selected assets and their logs belong under the new mount. */
    private fun installForkAssets(
        data: File,
        oldSid: String,
        source: List<AgyHistoryRewriter.Step>,
        compact: Map<Int, JsonObject>,
        copy: AgyHistoryRewriter.WorkingCopy,
    ) {
        val origin = checked(data, "brain/$oldSid")
        val target = File(copy.root, "brain/${copy.sessionId}")
        val rows = mutableListOf<JsonObject>()
        val previews = mutableListOf<JsonObject>()
        fun rebase(path: String) = path.replace("/brain/$oldSid/", "/brain/${copy.sessionId}/")
        for (original in source) {
            val step = AgyMixedHistory.detachOutput(original)
            var payload = step.payload
            val media = step.payload.message(19)?.messages(9).orEmpty()
            if (media.isNotEmpty()) {
                val input = requireNotNull(payload.message(19))
                val updated = media.map { item ->
                    val path = requireNotNull(item.text(5))
                    val file = requireNotNull(resolveSessionMediaFile(data, origin, path))
                    require(file.parentFile == File(origin, ".user_uploaded"))
                    val dest = File(target, ".user_uploaded/${file.name}")
                    if (!dest.exists()) copyFile(file, dest)
                    var next = item.setBytes(5, rebase(path).encodeToByteArray())
                    item.text(25)?.let { next = AgyProto(next).setBytes(25, rebase(it).encodeToByteArray()) }
                    next
                }
                payload = AgyProto(payload.rewrite(19 to listOf(input.rewrite(9 to updated))))
            }
            if (step.kind == 132) {
                val relative = ".system_generated/steps/${step.index}"
                val assets = checked(origin, relative)
                if (assets.isDirectory) copyStepAssets(assets, File(target, relative))
                val result = payload.message(140)
                val content = result?.message(2)
                val path = content?.text(7)
                if (path != null && "/brain/$oldSid/$relative/" in path) {
                    val name = path.substringAfterLast('/')
                    val old = checked(assets, name)
                    val next = checked(File(target, relative), name)
                    require(old.attachmentDigest() == next.attachmentDigest())
                    val body = content.setBytes(7, rebase(path).encodeToByteArray())
                    payload = AgyProto(payload.setBytes(140, result.setBytes(2, body)))
                }
            }
            if (payload !== original.payload) {
                copy.db.execSQL("UPDATE steps SET step_payload=?,render_info=NULL WHERE idx=?", arrayOf(payload.rewrite(), step.index))
            }
            if (step.row.isEmpty()) continue
            val row = if (media.isEmpty()) step.row else {
                val paths = media.map { requireNotNull(it.text(5)) }
                AgyHistoryLogs.media(step.row, paths, paths.indices.associateWith { rebase(paths[it]) })
            }
            rows += row
            previews += if (media.isEmpty() && step === original) compact[step.index] ?: AgyHistoryLogs.preview(row, null)
                else AgyHistoryLogs.preview(row, null)
        }
        copy.logs.write(rows, previews)
    }

    private fun saveRecord(id: Uuid, name: String, content: String): String {
        createDirectory(checked(privateDir.canonicalFile, "agy-revisions"))
        val dir = parent(id)
        createDirectory(dir)
        val file = checked(dir, name)
        val digest = CliPrompts.hash(content)
        AgyRestoreOwnership.write(file, content)
        check(file.attachmentDigest() == digest)
        return digest
    }

    fun saveFork(id: Uuid, token: Uuid, content: String): String = synchronized(lock(id)) {
        saveRecord(id, "fork-$token", content)
    }

    fun readFork(id: Uuid, token: Uuid, digest: String): String? = synchronized(lock(id)) {
        val file = checked(parent(id), "fork-$token")
        if (absent(file)) null else file.readText().takeIf { CliPrompts.hash(it) == digest }
    }

    fun removeFork(id: Uuid, token: Uuid) = synchronized(lock(id)) {
        Files.deleteIfExists(checked(parent(id), "fork-$token").toPath())
    }

    fun saveUndo(id: Uuid, token: Uuid, expires: Long, content: String): String = synchronized(lock(id)) {
        saveRecord(id, "undo-$expires-$token", content)
    }

    fun readUndo(id: Uuid, token: Uuid, digest: String? = null): String? = synchronized(lock(id)) {
        val file = parent(id).listFiles()?.singleOrNull {
            it.name.startsWith("undo-") && it.name.endsWith("-$token") &&
                (it.name.substringAfter("undo-").substringBefore('-').toLongOrNull() ?: 0L) >= System.currentTimeMillis()
        } ?: return@synchronized null
        checked(parent(id), file.name).readText().takeIf { digest == null || CliPrompts.hash(it) == digest }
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
        cli?.agyBindingSource?.agyRevision?.let(keep::add)
        cli?.agyProfileSource?.owner?.agyRevision?.let(keep::add)
        prepared[id]?.forEach { (key, source) ->
            keep.add(key)
            source?.let(keep::add)
        }
        bindingCopies[id]?.forEach { (key, binding) ->
            keep.add(key)
            binding.source?.let(keep::add)
            binding.adopted?.let(keep::add)
        }
        val directory = parent(id)
        val now = System.currentTimeMillis()
        for (name in directory.list().orEmpty()) {
            if (!name.startsWith("undo-")) continue
            val expires = name.substringAfter("undo-").substringBefore('-').toLongOrNull() ?: Long.MAX_VALUE
            if (expires >= now) {
                runCatching {
                    val obj = JsonInstant.parseToJsonElement(checked(directory, name).readText()) as? JsonObject
                    val beforeCli = obj?.get("beforeCli") as? JsonObject
                    beforeCli?.str("agyRevision")?.let(keep::add)
                    beforeCli?.obj("agyBindingSource")?.str("agyRevision")?.let(keep::add)
                    beforeCli?.obj("agyProfileSource")?.obj("owner")?.str("agyRevision")?.let(keep::add)
                }
            }
        }
        for (encoded in cli?.pendingTurns().orEmpty()) {
            val pending = JsonInstant.decodeFromString<AgyPendingTurn>(encoded)
            keep += "answer-${pending.reply}"
            keep += "receipt-${pending.reply}"
            pending.candidate.agyBindingSource?.agyRevision?.let(keep::add)
            pending.candidate.agyProfileSource?.owner?.agyRevision?.let(keep::add)
            val key = pending.candidate.agyRevision ?: continue
            if (key in keep || pending.stoppedByUser || encoded == cli?.agyPendingTurn || before != Long.MAX_VALUE ||
                !runCatching { archiveTurn(id, pending) }.getOrDefault(false)
            ) keep += key
        }
        for (name in directory.list().orEmpty()) {
            val key = name.removePrefix(".pending-")
            if (key in keep || name in keep) continue
            if (before != Long.MAX_VALUE && name.startsWith("fork-")) {
                val record = checked(directory, name)
                if (record.lastModified() < before) {
                    val manifest = runCatching { JsonInstant.parseToJsonElement(record.readText()) as? JsonObject }.getOrNull()
                    val source = manifest?.obj("owner")?.str("agyRevision")
                    if (source != null && source !in keep) Files.deleteIfExists(record.toPath())
                }
            }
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

    fun releasePrepared(id: Uuid, key: String) = synchronized(lock(id)) {
        prepared[id]?.let { copies ->
            copies.remove(key)
            if (copies.isEmpty()) prepared.remove(id)
        }
    }

    fun discard(id: Uuid, key: String) = synchronized(lock(id)) {
        releasePrepared(id, key)
        bindingCopies[id]?.let { copies ->
            copies.remove(key)
            if (copies.isEmpty()) bindingCopies.remove(id)
        }
        WorkspaceSafeDelete.deleteTreeNoFollow(root(id, key))
    }

    fun delete(id: Uuid) = synchronized(lock(id)) {
        prepared.remove(id)
        bindingCopies.remove(id)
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
        private val walHeader = if (allowTrailingAppends && wal in files) readWalHeader() else null

        private fun readWalHeader(): ByteArray {
            val file = checked(from, wal)
            return try {
                Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                    ByteArray(32).also { java.io.DataInputStream(input).readFully(it) }
                }
            } catch (e: java.io.IOException) {
                throw ConcurrentNativeWriteException("Source WAL changed during snapshot", e)
            }
        }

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
                if (absent(file)) {
                    if (name != wal) {
                        val chunks = "$logs/chunks/${file.nameWithoutExtension}"
                        for (chunk in checked(from, chunks).list().orEmpty()) {
                            if (!chunk.matches(Regex("[0-9]{8}[.]jsonl"))) continue
                            val path = "$chunks/$chunk"
                            put(path, Identity(regular(checked(from, path))))
                        }
                    }
                    continue
                }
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
                if (!absent(source)) {
                    val tracked = files.keys.mapTo(mutableSetOf()) { File(from, it) } + File(from, "$generated/messages")
                    val steps = File(from, "$generated/steps")
                    copyTree(source, File(target, brain), tolerateMissing = allowTrailingAppends) { file ->
                        file in tracked || file.name == "output.txt" && file.parentFile?.parentFile == steps
                    }
                }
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
            if (wal in files) {
                try {
                    AgyWal.recover(checked(target, db))
                } catch (e: IllegalArgumentException) {
                    if (allowTrailingAppends && nativeFiles()[wal] != files[wal]) {
                        throw ConcurrentNativeWriteException("Source WAL advanced during snapshot", e)
                    }
                    throw e
                }
            }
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
            for ((path, previous) in files) {
                if (path == db) continue
                val actual = current[path] ?: throw ConcurrentNativeWriteException("Source rotated during fork snapshot: $path")
                if (actual.device != previous.device || actual.inode != previous.inode || actual.size < previous.size ||
                    actual.size == previous.size && actual != previous
                ) {
                    throw ConcurrentNativeWriteException("Source rewritten during fork snapshot: $path")
                }
            }
            // A checkpoint can recycle the WAL in place and then grow it past our original length.
            if (walHeader != null && !walHeader.contentEquals(readWalHeader())) {
                throw ConcurrentNativeWriteException("Source WAL reset during fork snapshot")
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
        // The cold cleaner and ChatService have separate store instances. Each chat is locked until
        // its staging key and source are pinned. Only the binding owner's final discard releases them.
        private val bindingCopies = ConcurrentHashMap<Uuid, MutableMap<String, BindingCopy>>()
        private val prepared = ConcurrentHashMap<Uuid, MutableMap<String, String?>>()

        private fun lock(id: Uuid) = locks[id.hashCode() and locks.lastIndex]

        internal fun copyStepAssets(from: File, to: File) {
            val output = File(from, "output.txt")
            copyTree(from, to) { it == output }
        }

        /** Copy opaque assets without following a link or importing another session's cached prompts. */
        internal fun copyTree(
            from: File,
            to: File,
            tolerateMissing: Boolean = false,
            skip: (File) -> Boolean = { false },
        ) {
            if (Files.isSymbolicLink(from.toPath())) return
            require(from.canonicalFile == from && to.canonicalFile == to)
            Files.walkFileTree(from.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val source = dir.toFile()
                    if (skip(source)) return FileVisitResult.SKIP_SUBTREE
                    val target = File(to, source.relativeTo(from).path)
                    if (!target.isDirectory) require(target.mkdirs())
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val source = file.toFile()
                    if (attrs.isRegularFile && !skip(source)) {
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
