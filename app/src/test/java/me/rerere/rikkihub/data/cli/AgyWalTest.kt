package me.rerere.rikkihub.data.cli

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class AgyWalTest {
    @get:Rule val temp = TemporaryFolder()

    // Two 512-byte SQLite pages. Three successive values of the same record are 17, 37 and 41.
    private val database = ByteArray(1024).also {
        ("53514c69746520666f726d617420330002000202004020200000000200000002" +
            "0000000000000000000000010000000400000000000000000000000100000000" +
            "0000000000000000000000000000000000000000000000000000000000000002" +
            "002e76890d0000000101cb0001cb").hexToByteArray().copyInto(it)
        ("33010617171701477461626c6576616c756576616c7565024352454154452054" +
            "41424c452076616c7565287820696e746567657229").hexToByteArray().copyInto(it, 459)
        "0d0000000101fb0001fb".hexToByteArray().copyInto(it, 512)
        "0301020111".hexToByteArray().copyInto(it, 1019)
    }

    private fun page(value: Byte) = database.copyOfRange(512, 1023) + value

    private val littleEndian =
        "377f0682002de2180000020000000000112233445566778818fe2524594f631e".hexToByteArray() +
            "00000002000000021122334455667788f805b0f0881b6751".hexToByteArray() + page(37) +
            "00000002000000021122334455667788cfdb9f4d87e054b0".hexToByteArray() + page(41)

    private val bigEndian =
        "377f0683002de218000002000000000011223344556677882726fe1b23664f5c".hexToByteArray() +
            "000000020000000211223344556677886fa7162b771c0413".hexToByteArray() + page(37) +
            "00000002000000021122334455667788218afaacb0b3fc76".hexToByteArray() + page(41)

    private fun read(body: ByteArray, base: ByteArray = database): ByteArray {
        val file = temp.newFile().apply { writeBytes(base) }
        val log = temp.newFile().apply { writeBytes(body) }
        return AgyWal.committedDigest(file, log).also {
            assertContentEquals(base, file.readBytes())
            assertContentEquals(body, log.readBytes())
        }
    }

    @Test
    fun `both WAL checksum orders select the latest committed copy of each page`() {
        val result = MessageDigest.getInstance("SHA-256").digest(database.copyOf(1023) + 41.toByte())
        assertContentEquals(result, read(littleEndian))
        assertContentEquals(result, read(bigEndian))
    }

    @Test
    fun `a partial or uncommitted tail may not be mistaken for a completed answer`() {
        val uncommitted = "0000000200000000112233445566778865c533602d241c32".hexToByteArray() + page(53)
        for (bytes in listOf(
            littleEndian.copyOf(32), littleEndian.copyOf(littleEndian.lastIndex), littleEndian + uncommitted,
        )) assertFailsWith<IllegalArgumentException> { read(bytes) }
    }

    @Test
    fun `header page geometry frame salts and rolling checksums must all match`() {
        fun ByteArray.changed(index: Int) = copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
        for (index in listOf(0, 16, 18, 19, 21, 24, 31, 92)) {
            assertFailsWith<IllegalArgumentException>("database byte $index") {
                read(littleEndian, database.changed(index))
            }
        }
        for (index in listOf(0, 4, 8, 12, 16, 24, 31, 32, 39, 40, 49, 576, 584, littleEndian.lastIndex)) {
            assertFailsWith<IllegalArgumentException>("WAL byte $index") { read(littleEndian.changed(index)) }
        }
    }
}
