package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.BitSet

/** Operates only on a verified, unpublished DB/WAL pair. No source WAL index is needed. */
internal object AgyWal {
    private const val LIMIT = 1024L * 1024 * 1024
    private const val HEADER = 32
    private const val FRAME = 24

    fun recover(database: File) {
        val wal = File(database.path + "-wal")
        val shm = File(database.path + "-shm")
        require(!Files.exists(shm.toPath(), LinkOption.NOFOLLOW_LINKS))
        val hasWal = Files.exists(wal.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!hasWal || wal.length() == 0L) {
            verifyDatabase(database)
            if (hasWal) Files.deleteIfExists(wal.toPath())
            return
        }
        val expected = committedDigest(database, wal)
        val mode = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS or
            SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        SQLiteDatabase.openDatabase(database.path, null, mode, { }).use { db ->
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { result ->
                require(result.moveToFirst() && result.getInt(0) == 0 && result.getInt(1) == 0 && result.getInt(2) == 0)
            }
            require(db.isDatabaseIntegrityOk)
        }
        require(wal.length() == 0L)
        val actual = MessageDigest.getInstance("SHA-256")
        database.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val bytes = input.read(buffer)
                if (bytes < 0) break
                actual.update(buffer, 0, bytes)
            }
        }
        require(actual.digest().contentEquals(expected))
        Files.deleteIfExists(shm.toPath())
        Files.deleteIfExists(wal.toPath())
    }

    // SQLite itself accepts a damaged suffix as an older commit. Compute the exact
    // committed image independently before letting SQLite consume the private WAL.
    internal fun committedDigest(database: File, wal: File): ByteArray {
        require(database.length() in 512..LIMIT && wal.length() in (HEADER + FRAME + 512)..LIMIT)
        RandomAccessFile(database, "r").use { base ->
            RandomAccessFile(wal, "r").use { log ->
                val header = ByteBuffer.allocate(HEADER)
                log.readFully(header.array())
                val order = when (header.getInt(0)) {
                    0x377f0682 -> ByteOrder.LITTLE_ENDIAN
                    0x377f0683 -> ByteOrder.BIG_ENDIAN
                    else -> throw IllegalArgumentException()
                }
                val pageSize = header.getInt(8)
                require(header.getInt(4) == 3_007_000 && pageSize in 512..65536 && pageSize.countOneBits() == 1)
                require((log.length() - HEADER) % (FRAME + pageSize) == 0L)
                require(base.length() % pageSize == 0L)
                val basePages = (base.length() / pageSize).toInt()
                val page = ByteBuffer.allocate(pageSize)
                base.readFully(page.array())
                checkHeader(page, basePages)
                val checksum = Checksum(order)
                checksum.add(header, 24)
                require(checksum.matches(header, 24))
                val maxPages = (LIMIT / pageSize).toInt()
                var offsets = LongArray(basePages + 1)
                val frame = ByteBuffer.allocate(FRAME)
                var pages = basePages
                var pending = 0
                var salt = header.getLong(16)
                var age = 0
                var lastCommit = 0
                var backfill: Backfill? = null
                while (log.filePointer < log.length()) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    log.readFully(frame.array())
                    val number = frame.getInt(0)
                    val commit = frame.getInt(4)
                    require(number in 1..maxPages && commit in 0..maxPages)
                    val offset = log.filePointer
                    log.readFully(page.array())
                    checksum.add(frame, 8)
                    checksum.add(page, pageSize)
                    val frameSalt = frame.getLong(8)
                    if (frameSalt == salt) {
                        require(checksum.matches(frame, 16))
                    } else {
                        // Salts are outside the checksum. A frame still on this chain with
                        // changed salts indicates damage. Reset increments salt-1 modulo 2^32.
                        require(lastCommit != 0 && !checksum.matches(frame, 16))
                        val older = header.getInt(16) - frame.getInt(8)
                        require(older > age)
                        if (age == 0) backfill = Backfill(older, offset - FRAME, basePages)
                        salt = frameSalt
                        age = older
                        checksum.resume(frame)
                    }
                    pending = maxOf(pending, number)
                    lastCommit = commit
                    if (commit != 0) {
                        require(pending <= commit)
                        pending = 0
                    }
                    if (backfill != null) {
                        if (age == backfill.age) backfill.record(number, offset, commit)
                        continue
                    }
                    if (number >= offsets.size) {
                        offsets = offsets.copyOf(minOf(maxPages + 1, maxOf(number + 1, offsets.size * 2)))
                    }
                    offsets[number] = offset
                    if (commit != 0) {
                        if (commit < pages) {
                            val to = minOf(pages + 1, offsets.size)
                            if (commit + 1 < to) offsets.fill(0L, commit + 1, to)
                        }
                        pages = commit
                    }
                }
                require(pending == 0)
                backfill?.verify(base, log, page)
                val digest = MessageDigest.getInstance("SHA-256")
                for (number in 1..pages) {
                    val offset = if (number < offsets.size) offsets[number] else 0L
                    if (offset != 0L) {
                        log.seek(offset)
                        log.readFully(page.array())
                    } else {
                        require(number <= basePages)
                        base.seek((number - 1L) * pageSize)
                        base.readFully(page.array())
                    }
                    if (number == 1) checkHeader(page, pages)
                    digest.update(page.array())
                }
                return digest.digest()
            }
        }
    }

    // Only the nearest visible generation can describe the checkpoint in the main file.
    // Earlier runs may have been superseded by frames no longer present in the WAL.
    private class Backfill(val age: Int, private val currentEnd: Long, private val basePages: Int) {
        private val offsets = IntArray(basePages + 1)
        private var pages = 0

        fun record(number: Int, offset: Long, commit: Int) {
            if (number <= basePages) offsets[number] = offset.toInt()
            if (commit != 0) pages = commit
        }

        fun verify(base: RandomAccessFile, log: RandomAccessFile, page: ByteBuffer) {
            val original = ByteArray(page.capacity())
            val differences = BitSet()
            fun compare(number: Int) {
                base.seek((number - 1L) * original.size)
                base.readFully(original)
                differences.set(number, !original.contentEquals(page.array()))
            }

            var compared = 0
            for (number in 1..minOf(pages, basePages)) {
                if (offsets[number] == 0) continue
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                log.seek(offsets[number].toLong())
                log.readFully(page.array())
                compare(number)
                compared++
            }
            if (pages == basePages && differences.isEmpty) return
            if (age > 1) {
                // Every fully overwritten generation fit in the current prefix. It could
                // change at most that many pages. Require surviving backfill evidence too.
                val prefixFrames = (currentEnd - HEADER) / (FRAME + original.size)
                val changed = differences.cardinality()
                if (changed < compared && changed <= (age - 1L) * prefixFrames) return
            }

            // A later checkpoint may already have copied a committed prefix of this WAL.
            log.seek(HEADER.toLong())
            val frame = ByteBuffer.allocate(FRAME)
            while (log.filePointer < currentEnd) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                log.readFully(frame.array())
                log.readFully(page.array())
                val number = frame.getInt(0)
                if (number <= basePages) compare(number)
                if (frame.getInt(4) == basePages && differences.isEmpty) return
            }
            throw IllegalArgumentException()
        }
    }

    private fun verifyDatabase(database: File) {
        require(database.length() in 512..LIMIT)
        RandomAccessFile(database, "r").use { base ->
            val header = ByteBuffer.allocate(100)
            base.readFully(header.array())
            val rawSize = header.getShort(16).toInt() and 0xffff
            val pageSize = if (rawSize == 1) 65536 else rawSize
            require(pageSize in 512..65536 && pageSize.countOneBits() == 1)
            require(base.length() % pageSize == 0L)
            checkHeader(header, (base.length() / pageSize).toInt(), pageSize, requireWal = false)
        }
    }

    private fun checkHeader(
        page: ByteBuffer,
        pages: Int,
        pageSize: Int = page.capacity(),
        requireWal: Boolean = true,
    ) {
        require(page.array().decodeToString(0, 16) == "SQLite format 3\u0000")
        val size = page.getShort(16).toInt() and 0xffff
        require(pageSize == if (size == 1) 65536 else size)
        val writeVersion = page.get(18).toInt()
        val readVersion = page.get(19).toInt()
        if (requireWal) {
            require(writeVersion == 2 && readVersion == 2)
        } else {
            require((writeVersion == 1 && readVersion == 1) || (writeVersion == 2 && readVersion == 2))
        }
        require(page.getInt(20) == 0x00402020)
        if (requireWal) {
            require(page.getInt(24) == page.getInt(92) && page.getInt(28) == pages)
        } else if (page.getInt(24) == page.getInt(92) && page.getInt(28) != 0) {
            require(page.getInt(28) == pages)
        }
    }

    // WAL checksum words wrap modulo 2^32. Only the input word order depends on the magic.
    private class Checksum(private val order: ByteOrder) {
        private var a = 0
        private var b = 0

        fun add(buffer: ByteBuffer, length: Int) {
            buffer.order(order)
            for (i in 0 until length step 8) {
                a += buffer.getInt(i) + b
                b += buffer.getInt(i + 4) + a
            }
            buffer.order(ByteOrder.BIG_ENDIAN)
        }

        fun matches(header: ByteBuffer, offset: Int) =
            a == header.getInt(offset) && b == header.getInt(offset + 4)

        // The preceding frames of this older run were overwritten by a later generation.
        fun resume(frame: ByteBuffer) {
            a = frame.getInt(16)
            b = frame.getInt(20)
        }
    }
}
