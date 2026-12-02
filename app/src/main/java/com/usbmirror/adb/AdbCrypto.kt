package com.usbmirror.adb

import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

/**
 * Manages the host ADB 2048-bit RSA identity, token signing, and Android RSAPublicKey wire encoding.
 */
class AdbCrypto(
    private val keyPair: KeyPair,
) {
    /**
     * Signs the 20-byte ADB AUTH token using PKCS#1 v1.5 with the SHA-1 DigestInfo ASN.1 prefix,
     * matching AOSP adbd's RSA_verify(NID_sha1, token, 20, ...) verification.
     */
    fun signToken(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, keyPair.private)
        val payload = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, payload, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, payload, SHA1_DIGEST_INFO_PREFIX.size, token.size)
        return cipher.doFinal(payload)
    }

    /**
     * Encodes the RSA public key into Android's 524-byte RSAPublicKey binary struct.
     */
    fun encodeAndroidPublicKeyStruct(): ByteArray {
        val rsaPub = keyPair.public as RSAPublicKey
        val modulus = rsaPub.modulus
        val exponent = rsaPub.publicExponent

        val wordMask = BigInteger.valueOf(0xFFFFFFFFL)
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0 = modulus.and(wordMask)
        val n0inv = r32.subtract(n0.modInverse(r32)).and(wordMask).toInt()

        val r = BigInteger.ONE.shiftLeft(KEY_SIZE_BITS)
        val rr = r.multiply(r).mod(modulus)

        val buf = ByteBuffer.allocate(PUBLIC_KEY_STRUCT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MODULUS_WORDS)
        buf.putInt(n0inv)
        writeLittleEndianWords(buf, modulus, MODULUS_WORDS)
        writeLittleEndianWords(buf, rr, MODULUS_WORDS)
        buf.putInt(exponent.toInt())
        return buf.array()
    }

    /**
     * Returns the null-terminated Base64 ADB public key payload expected in AUTH_RSAPUBLICKEY.
     */
    fun getAdbPublicKeyPayload(userHost: String = "adb@usbmirror"): ByteArray {
        val base64 = Base64.getEncoder().encodeToString(encodeAndroidPublicKeyStruct())
        return "$base64 $userHost\u0000".toByteArray(Charsets.UTF_8)
    }

    private fun writeLittleEndianWords(buf: ByteBuffer, value: BigInteger, words: Int) {
        val wordMask = BigInteger.valueOf(0xFFFFFFFFL)
        var current = value
        for (i in 0 until words) {
            buf.putInt(current.and(wordMask).toInt())
            current = current.shiftRight(32)
        }
    }

    companion object {
        const val KEY_SIZE_BITS = 2048
        const val MODULUS_WORDS = KEY_SIZE_BITS / 32
        const val PUBLIC_KEY_STRUCT_BYTES = 4 + 4 + (MODULUS_WORDS * 4) + (MODULUS_WORDS * 4) + 4

        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        fun generate(): AdbCrypto {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(KEY_SIZE_BITS)
            return AdbCrypto(generator.generateKeyPair())
        }

        fun loadOrCreate(directory: File): AdbCrypto {
            directory.mkdirs()
            val privFile = File(directory, "adbkey.pkcs8")
            val pubFile = File(directory, "adbkey.x509")
            if (privFile.exists() && pubFile.exists()) {
                return runCatching {
                    val factory = KeyFactory.getInstance("RSA")
                    val priv = factory.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                    val pub = factory.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                    AdbCrypto(KeyPair(pub, priv))
                }.getOrElse {
                    generateAndSave(privFile, pubFile)
                }
            }
            return generateAndSave(privFile, pubFile)
        }

        private fun generateAndSave(privFile: File, pubFile: File): AdbCrypto {
            val crypto = generate()
            privFile.writeBytes(crypto.keyPair.private.encoded)
            pubFile.writeBytes(crypto.keyPair.public.encoded)
            return crypto
        }
    }
}
