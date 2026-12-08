package me.rerere.lansync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Signature

class IdentityTest {
    private fun golden(name: String) = javaClass.getResource("/golden/$name")!!.readBytes()

    private fun keyMatchesCertificate(identity: Identity): Boolean {
        val data = "rikkihub".encodeToByteArray()
        val signature = Signature.getInstance("Ed25519").apply { initSign(identity.privateKey); update(data) }.sign()
        return Signature.getInstance("Ed25519").apply { initVerify(identity.certificate.publicKey); update(data) }.verify(signature)
    }

    @Test
    fun `a generated identity is shaped like Syncthing's and survives storing`() {
        val identity = Identity.generate()
        val cert = identity.certificate
        assertEquals("Ed25519", cert.publicKey.algorithm)
        assertTrue(cert.subjectX500Principal.name, cert.subjectX500Principal.name.startsWith("CN=${Identity.COMMON_NAME},"))
        assertEquals(cert.subjectX500Principal, cert.issuerX500Principal)
        cert.verify(cert.publicKey)
        assertEquals(listOf("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2"), cert.extendedKeyUsage)
        assertEquals(-1, cert.basicConstraints)

        val reloaded = Identity.load(identity.privateKeyPkcs8(), cert.encoded)
        assertEquals(identity.deviceId, reloaded.deviceId)
        assertArrayEquals(identity.privateKeyPkcs8(), reloaded.privateKeyPkcs8())
        assertTrue(keyMatchesCertificate(reloaded))
    }

    @Test
    fun `a key and certificate Syncthing generated load with its device ID`() {
        val identity = Identity.load(golden("syncthing-2.1.7-key.pk8.der"), golden("syncthing-2.1.7-cert.der"))
        assertEquals(golden("syncthing-2.1.7-device-id.txt").decodeToString().trim(), identity.deviceId.toString())
        assertTrue(keyMatchesCertificate(identity))
    }
}
