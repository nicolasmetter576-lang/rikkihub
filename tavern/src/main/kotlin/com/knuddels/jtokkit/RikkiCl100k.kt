package com.knuddels.jtokkit

import com.knuddels.jtokkit.api.IntArrayList
import java.io.DataInputStream
import java.util.TreeMap

// Package access keeps jtokkit's own Unicode splitting and UTF-8 handling.
@JvmSynthetic
internal fun countCl100kOrdinary(text: String): Int {
    val counter = Cl100kPieceCounter(vocabulary)
    var count = 0
    Cl100kParser.split(text) { bytes ->
        count += counter.count(bytes)
        false
    }
    return count
}

private const val REMOVED = Int.MAX_VALUE
private const val NO_RANK = REMOVED - 1
private val vocabulary by lazy { Cl100kVocabulary() }

// Rank order matches the original vocabulary. A hash match always gets a byte-for-byte comparison.
private class Cl100kVocabulary {
    val largeThreshold = System.getProperty("VERY_LARGE_TOKENIZER_BYTE_THRESHOLD", "500").toInt()
    private val words: ByteArray
    private val offsets: IntArray
    private val buckets = IntArray(1 shl 16) { -1 }
    private val chain: IntArray
    private val pairs = IntArray(1 shl 16) { NO_RANK }
    private val longest: Int

    init {
        val resource = checkNotNull(javaClass.getResourceAsStream("/rikkihub-cl100k.bpe")) {
            "Missing cl100k_base vocabulary"
        }
        val lengths: ByteArray
        DataInputStream(resource.buffered()).use { input ->
            lengths = ByteArray(input.readInt())
            words = ByteArray(input.readInt())
            input.readFully(lengths)
            input.readFully(words)
        }
        offsets = IntArray(lengths.size + 1)
        chain = IntArray(lengths.size)
        var max = 0
        for (rank in lengths.indices) {
            val start = offsets[rank]
            val length = lengths[rank].toInt() and 255
            offsets[rank + 1] = start + length
            max = maxOf(max, length)
            if (length == 2) {
                pairs[pair(words[start], words[start + 1])] = rank
            } else {
                val slot = bucket(length) { words[start + it] }
                chain[rank] = buckets[slot]
                buckets[slot] = rank
            }
        }
        longest = max
    }

    private fun pair(a: Byte, b: Byte): Int = ((a.toInt() and 255) shl 8) or (b.toInt() and 255)

    private inline fun bucket(length: Int, byteAt: (Int) -> Byte): Int {
        var hash = 0x811c9dc5.toInt()
        for (i in 0 until length) hash = (hash xor (byteAt(i).toInt() and 255)) * 0x01000193
        return (hash xor (hash ushr 16)) and (buckets.size - 1)
    }

    fun pairRank(bytes: ByteArrayList, start: Int): Int = pairs[pair(bytes[start], bytes[start + 1])]

    fun rank(bytes: ByteArrayList, start: Int, end: Int): Int {
        val length = end - start
        if (length == 2) return pairRank(bytes, start)
        if (length > longest) return NO_RANK
        var rank = buckets[bucket(length) { bytes[start + it] }]
        while (rank >= 0) {
            val from = offsets[rank]
            if (offsets[rank + 1] - from == length) {
                var i = 0
                while (i < length && words[from + i] == bytes[start + i]) i++
                if (i == length) return rank
            }
            rank = chain[rank]
        }
        return NO_RANK
    }
}

private class Cl100kPieceCounter(private val vocabulary: Cl100kVocabulary) {
    private var ranks = IntArray(16)

    fun count(bytes: ByteArrayList): Int {
        val size = bytes.size()
        if (size == 1 || vocabulary.rank(bytes, 0, size) != NO_RANK) return 1
        if (size == 2) return 2
        if (ranks.size <= size) ranks = IntArray(maxOf(size + 1, ranks.size * 2))

        // jtokkit 1.1.0 uses the leftmost minimum for short pieces and batches ties in insertion order for large pieces.
        val pending = if (size >= vocabulary.largeThreshold) TreeMap<Int, IntArrayList>() else null
        var best = NO_RANK
        var index = -1
        for (i in 0 until size - 1) {
            val rank = vocabulary.pairRank(bytes, i)
            ranks[i] = rank
            if (rank < best) {
                best = rank
                index = i
            }
            if (pending != null && rank != NO_RANK) pending.getOrPut(rank) { IntArrayList() }.add(i)
        }
        ranks[size - 1] = NO_RANK
        ranks[size] = NO_RANK

        var count = size
        if (pending == null) {
            while (index >= 0) {
                merge(bytes, index, null)
                if (--count <= 2) break
                best = NO_RANK
                index = -1
                for (i in 0 until size - 1) {
                    if (ranks[i] < best) {
                        best = ranks[i]
                        index = i
                    }
                }
            }
        } else {
            while (count > 2 && pending.isNotEmpty()) {
                val (rank, starts) = pending.pollFirstEntry()
                for (i in 0 until starts.size()) {
                    val start = starts.get(i)
                    // Adjacent merges invalidate old entries. The span at a start can only grow.
                    if (ranks[start] != rank) continue
                    merge(bytes, start, pending)
                    count--
                }
            }
        }
        return count
    }

    private fun merge(bytes: ByteArrayList, start: Int, pending: TreeMap<Int, IntArrayList>?) {
        var before = start - 1
        while (before >= 0 && ranks[before] == REMOVED) before--
        val dropped = next(start)
        val after = next(dropped)
        ranks[dropped] = REMOVED
        if (before >= 0) update(before, vocabulary.rank(bytes, before, after), pending)
        update(start, if (after == bytes.size()) NO_RANK else vocabulary.rank(bytes, start, next(after)), pending)
    }

    private fun next(position: Int): Int {
        var end = position + 1
        while (ranks[end] == REMOVED) end++
        return end
    }

    private fun update(index: Int, rank: Int, pending: TreeMap<Int, IntArrayList>?) {
        if (ranks[index] == rank) return
        ranks[index] = rank
        if (pending != null && rank != NO_RANK) pending.getOrPut(rank) { IntArrayList() }.add(index)
    }
}
