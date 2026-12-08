package me.rerere.lansync

import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date

/** This device's TLS identity: an Ed25519 key and a self-signed certificate shaped like the one Syncthing generates. */
class Identity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val deviceId: DeviceId get() = DeviceId.fromCertificate(certificate.encoded)

    /** PKCS#8 DER of the private key, for the caller to store encrypted. */
    fun privateKeyPkcs8(): ByteArray = privateKey.encoded

    companion object {
        private val bc = BouncyCastleProvider()

        /** Syncthing's CN; peers check it unless configured otherwise. */
        const val COMMON_NAME = "syncthing"

        fun generate(random: SecureRandom = SecureRandom(), today: LocalDate = LocalDate.now(ZoneOffset.UTC)): Identity {
            val keys = KeyPairGenerator.getInstance("Ed25519", bc).apply { initialize(255, random) }.generateKeyPair()
            val name = X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.O, "Syncthing")
                .addRDN(BCStyle.OU, "Automatically Generated")
                .addRDN(BCStyle.CN, COMMON_NAME)
                .build()
            val notBefore = today.atStartOfDay(ZoneOffset.UTC).toInstant()
            val notAfter = today.plusYears(20).atStartOfDay(ZoneOffset.UTC).toInstant()
            val holder = JcaX509v3CertificateBuilder(
                name, BigInteger(63, random), Date.from(notBefore), Date.from(notAfter), name, keys.public,
            )
                .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
                .addExtension(
                    Extension.extendedKeyUsage, false,
                    ExtendedKeyUsage(arrayOf(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth)),
                )
                .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
                .addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.dNSName, COMMON_NAME)))
                .build(JcaContentSignerBuilder("Ed25519").setProvider(bc).build(keys.private))
            return Identity(keys.private, parseCertificate(holder.encoded))
        }

        fun load(privateKeyPkcs8: ByteArray, certificateDer: ByteArray): Identity = Identity(
            KeyFactory.getInstance("Ed25519", bc).generatePrivate(PKCS8EncodedKeySpec(privateKeyPkcs8)),
            parseCertificate(certificateDer),
        )

        private fun parseCertificate(der: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509", bc).generateCertificate(der.inputStream()) as X509Certificate
    }
}
