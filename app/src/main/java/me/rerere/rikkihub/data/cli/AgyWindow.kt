package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import okio.ByteString.Companion.toByteString
import java.io.File
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** A closed full history stays outside the guest. Only the active selection receives new turns. */
internal class AgyWindow private constructor(
    val count: Int,
    val start: Int,
    val fullHash: String,
    private val prefixHash: String,
    private val physical: Int? = null,
    private val projection: String? = null,
) {
    val legacy get() = physical == null
    val selection get() = projection == "selection"
    val sealedSteps get() = physical ?: (count - start).coerceAtLeast(1)

    fun encode(): String = listOfNotNull(count, start, fullHash, prefixHash, physical, projection).joinToString(" ")

    fun verifyFull(steps: List<Step>) {
        require((if (projection == null) hash(steps, legacy = false) else contentHash(steps)) == fullHash)
    }

    fun merge(
        full: File,
        active: File,
        sessionId: String,
        history: List<Entry>,
        id: Uuid? = null,
        keepTurns: Int? = null,
    ) {
        require(history.size >= count || keepTurns != null)
        // Entry ordinals belong to the complete source. The appended segment starts a new count.
        val limit = if (keepTurns == null) history.size else AgyMixedHistory.assignTurns(history).count { it < keepTurns }
        val tail = (count until limit).map { history[it].copy(turnIndex = null) }
        AgyMixedHistory.merge(full, active, sessionId, tail, sealedSteps, id, cut = keepTurns != null, history = history) { steps ->
            require((if (projection == null) hash(steps, legacy) else contentHash(steps)) == prefixHash)
        }
    }

    companion object {
        private val hashPattern = Regex("[a-f0-9]{64}")

        fun decode(value: String): AgyWindow {
            val parts = value.split(' ')
            require(parts.size in 4..6)
            val count = parts[0].toInt()
            val start = parts[1].toInt()
            require(count in 1..Int.MAX_VALUE - 2 && start in 0..count)
            require(hashPattern.matches(parts[2]) && hashPattern.matches(parts[3]))
            val physical = parts.getOrNull(4)?.toInt()?.also { require(it > 0) }
            require(start > 0 || physical != null)
            val kind = parts.getOrNull(5)
            require(kind == null || kind == "selection" || kind == "suffix")
            return AgyWindow(count, start, parts[2], parts[3], physical, kind)
        }

        fun capture(root: File, sessionId: String, count: Int, start: Int, fullHash: String): AgyWindow =
            capture(AgyHistoryRewriter.mixedReplay(root, sessionId), count, start, fullHash, selection = false)

        fun capture(steps: List<Step>, count: Int, start: Int, fullHash: String, selection: Boolean): AgyWindow {
            require(count >= 1 && start in 0..count)
            return AgyWindow(count, start, fullHash, contentHash(steps), steps.size, if (selection) "selection" else "suffix")
        }

        /** Include native parts and their order, independently of optional or clipped transcript rows. */
        internal fun contentHash(steps: List<Step>): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(bytes: ByteArray) {
                hash.update(AgyProto.varint(bytes.size))
                hash.update(bytes)
            }
            for (step in steps) {
                val payload = step.payload
                val meta = payload.message(5)
                val body = when (step.kind) {
                    14 -> payload.message(19)?.rewrite(12 to emptyList(), 13 to emptyList())
                    15 -> payload.bytes(20)
                    23 -> payload.bytes(30)
                    101 -> payload.bytes(114)
                    132 -> payload.bytes(140) ?: meta?.bytes(4)
                    else -> null
                } ?: continue
                add(AgyProto.varint(step.index))
                add(AgyProto.varint(step.kind))
                add(AgyProto.varint((payload.number(4) ?: 0L).toInt()))
                add(AgyProto.varint((meta?.number(3) ?: 0L).toInt()))
                add(meta?.bytes(4) ?: byteArrayOf())
                add(payload.bytes(31) ?: byteArrayOf())
                add(body)
            }
            return hash.digest().toByteString().hex()
        }

        internal fun hash(steps: List<Step>, legacy: Boolean): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(bytes: ByteArray) {
                hash.update(AgyProto.varint(bytes.size))
                hash.update(bytes)
            }
            for (step in steps) {
                if (legacy) {
                    add(step.payload.rewrite())
                    add(step.row.toString().encodeToByteArray())
                } else {
                    val text = when (step.kind) {
                        14 -> step.payload.message(19)?.text(2)
                        15 -> step.payload.message(20)?.text(1)
                        else -> continue
                    }
                    add(AgyProto.varint(step.kind))
                    add(text.orEmpty().encodeToByteArray())
                }
            }
            return hash.digest().toByteString().hex()
        }
    }
}
