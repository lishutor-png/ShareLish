package com.example.core.security

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Minimal standards-compliant pure-Kotlin ASN.1/DER X.509 v3 self-signed certificate builder.
 *
 * Uses standard JCA (`EC` secp256r1 + `SHA256withECDSA`) with zero external heavy dependencies.
 * Primarily used for JVM TLS loopback integration tests and as a portable identity factory
 * where `AndroidKeyStore` is not present.
 */
object X509CertificateBuilder {

    private val OID_ECDSA_WITH_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_EKU_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)
    private val OID_EKU_CLIENT_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 2)

    fun generateEcIdentity(
        commonName: String,
        notBefore: Date = Date(System.currentTimeMillis() - 60_000L),
        notAfter: Date = Date(System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000L),
        alias: String = "sharelish_device_identity",
        keyPassword: CharArray = "sharelish-local".toCharArray()
    ): DeviceCertificateIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()
        val cert = buildSelfSignedEcCertificate(keyPair, commonName, notBefore, notAfter)

        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(alias, keyPair.private, keyPassword, arrayOf(cert))
        }
        return DeviceCertificateIdentity(
            alias = alias,
            keyStore = ks,
            keyStorePassword = keyPassword,
            certificate = cert,
            fingerprintSha256 = CertificateValidator.computeSha256Fingerprint(cert),
            privateKey = keyPair.private
        )
    }

    fun buildSelfSignedEcCertificate(
        keyPair: KeyPair,
        commonName: String,
        notBefore: Date,
        notAfter: Date,
        serialNumber: BigInteger = BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE)
    ): X509Certificate {
        val sigAlgId = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val nameDer = derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName)
                )
            )
        )
        val validityDer = derSequence(derTime(notBefore), derTime(notAfter))
        val spkiDer = keyPair.public.encoded

        // Extensions: BasicConstraints (cA=false, critical), KeyUsage (digitalSignature, critical), EKU (serverAuth + clientAuth)
        val basicConstraints = derSequence(
            derOid(OID_BASIC_CONSTRAINTS),
            derBoolean(true),
            derOctetString(derSequence())
        )
        val keyUsage = derSequence(
            derOid(OID_KEY_USAGE),
            derBoolean(true),
            derOctetString(derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7))
        )
        val extKeyUsage = derSequence(
            derOid(OID_EXT_KEY_USAGE),
            derOctetString(derSequence(derOid(OID_EKU_SERVER_AUTH), derOid(OID_EKU_CLIENT_AUTH)))
        )
        val extensions = derContextExplicit(3, derSequence(basicConstraints, keyUsage, extKeyUsage))

        val tbsCert = derSequence(
            derContextExplicit(0, derInteger(BigInteger.valueOf(2))), // v3
            derInteger(serialNumber),
            sigAlgId,
            nameDer,
            validityDer,
            nameDer,
            spkiDer,
            extensions
        )

        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(tbsCert)
            sign()
        }

        val fullCertDer = derSequence(
            tbsCert,
            sigAlgId,
            derBitString(signature, unusedBits = 0)
        )

        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 128) {
            out.write(length)
        } else {
            val bytes = mutableListOf<Int>()
            var value = length
            while (value > 0) {
                bytes.add(0, value and 0xFF)
                value = value ushr 8
            }
            out.write(0x80 or bytes.size)
            bytes.forEach { out.write(it) }
        }
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray =
        derTlv(0x30, concat(*elements))

    private fun derSet(vararg elements: ByteArray): ByteArray =
        derTlv(0x31, concat(*elements))

    private fun derContextExplicit(tagNumber: Int, content: ByteArray): ByteArray =
        derTlv(0xA0 or tagNumber, content)

    private fun derInteger(value: BigInteger): ByteArray =
        derTlv(0x02, value.toByteArray())

    private fun derBoolean(value: Boolean): ByteArray =
        derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derOctetString(content: ByteArray): ByteArray =
        derTlv(0x04, content)

    private fun derBitString(content: ByteArray, unusedBits: Int): ByteArray =
        derTlv(0x03, concat(byteArrayOf(unusedBits.toByte()), content))

    private fun derUtf8String(value: String): ByteArray =
        derTlv(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            encodeBase128(out, arcs[i])
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun encodeBase128(out: ByteArrayOutputStream, value: Int) {
        if (value < 128) {
            out.write(value)
            return
        }
        val bytes = mutableListOf<Int>()
        var remaining = value
        bytes.add(remaining and 0x7F)
        remaining = remaining ushr 7
        while (remaining > 0) {
            bytes.add(0, (remaining and 0x7F) or 0x80)
            remaining = remaining ushr 7
        }
        bytes.forEach { out.write(it) }
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val yearFormat = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = utc }
        val year = yearFormat.format(date).toInt()
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII)) // UTCTime
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII)) // GeneralizedTime
        }
    }
}
