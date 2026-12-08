package me.rerere.lansync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DeviceIdTest {
    private fun golden(name: String) = javaClass.getResource("/golden/$name")!!.readBytes()

    private val syncthingCert = golden("syncthing-2.1.7-cert.der")
    private val syncthingId = golden("syncthing-2.1.7-device-id.txt").decodeToString().trim()

    @Test
    fun `the ID of a certificate matches what Syncthing printed for it`() {
        assertEquals(syncthingId, DeviceId.fromCertificate(syncthingCert).toString())
    }

    @Test
    fun `parsing accepts lower case, spaces, look-alike digits and the form without check characters`() {
        val id = DeviceId.fromCertificate(syncthingCert)
        assertEquals(id, DeviceId.parse(syncthingId.lowercase().replace('-', ' ')))
        assertEquals(id, DeviceId.parse(syncthingId.replace('O', '0').replace('I', '1').replace('B', '8')))
        val plain = syncthingId.replace("-", "").chunked(14).joinToString("") { it.dropLast(1) }
        assertEquals(id, DeviceId.parse(plain))
        assertArrayEquals(id.bytes, DeviceId.parse(id.toString()).bytes)
    }

    @Test
    fun `a wrong check character or length is rejected`() {
        val chars = syncthingId.toCharArray()
        val check = 14 // the first check character: the 14th of the 56, after one `-`
        chars[check] = if (chars[check] == 'A') 'B' else 'A'
        assertThrows(IllegalArgumentException::class.java) { DeviceId.parse(String(chars)) }
        assertThrows(IllegalArgumentException::class.java) { DeviceId.parse(syncthingId.dropLast(1)) }
    }

    @Test
    fun `the short ID prints as the first group`() {
        assertEquals(syncthingId.substring(0, 7), DeviceId.fromCertificate(syncthingCert).shortString)
    }
}
