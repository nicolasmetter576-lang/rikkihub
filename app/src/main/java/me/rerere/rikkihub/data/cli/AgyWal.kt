package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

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
                checksum.verify(header, 24)
                val maxPages = (LIMIT / pageSize).toInt()
                var offsets = LongArray(basePages + 1)
                val frame = ByteBuffer.allocate(FRAME)
                var pages = basePages
                var pending = 0
                while (log.filePointer < log.length()) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    log.readFully(frame.array())
                    val number = frame.getInt(0)
                    val commit = frame.getInt(4)
                    require(number in 1..maxPages && commit in 0..maxPages)
                    require(frame.getLong(8) == header.getLong(16))
                    if (number >= offsets.size) {
                        offsets = offsets.copyOf(minOf(maxPages + 1, maxOf(number + 1, offsets.size * 2)))
                    }
                    offsets[number] = log.filePointer
                    log.readFully(page.array())
                    checksum.add(frame, 8)
                    checksum.add(page, pageSize)
                    checksum.verify(frame, 16)
                    pending = maxOf(pending, number)
                    if (commit != 0) {
                        require(pending <= commit)
                        if (commit < pages) {
                            val to = minOf(pages + 1, offsets.size)
                            if (commit + 1 < to) offsets.fill(0L, commit + 1, to)
                        }
                        pages = commit
                        pending = 0
                    }
                }
                require(pending == 0)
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

        fun verify(header: ByteBuffer, offset: Int) {
            require(a == header.getInt(offset) && b == header.getInt(offset + 4))
        }
    }
}
