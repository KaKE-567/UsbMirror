package com.usbmirror.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

class AdbCryptoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun androidPublicKeyStructHasExactSizeAndValidFields() {
        val dir = tempFolder.newFolder("keys")
        val crypto = AdbCrypto.loadOrCreate(dir)
        val struct = crypto.encodeAndroidPublicKeyStruct()
        assertEquals(AdbCrypto.PUBLIC_KEY_STRUCT_BYTES, struct.size)

        val buf = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbCrypto.MODULUS_WORDS, buf.int)
        val n0inv = buf.int.toLong() and 0xFFFFFFFFL
        val n0 = buf.int.toLong() and 0xFFFFFFFFL
        // n0 * n0inv ≡ -1 (mod 2^32)
        val check = (n0 * n0inv + 1L) and 0xFFFFFFFFL
        assertEquals(0L, check)

        val payload = crypto.getAdbPublicKeyPayload()
        val text = payload.toString(Charsets.UTF_8)
        assertTrue(text.endsWith(" adb@usbmirror\u0000"))
        val base64Part = text.substringBefore(' ')
        val decoded = Base64.getDecoder().decode(base64Part)
        assertEquals(AdbCrypto.PUBLIC_KEY_STRUCT_BYTES, decoded.size)
    }

    @Test
    fun loadOrCreatePersistsKeypairAndSignTokenMatchesPublicKey() {
        val dir = tempFolder.newFolder("persisted")
        val first = AdbCrypto.loadOrCreate(dir)
        val second = AdbCrypto.loadOrCreate(dir)
        assertEquals(
            first.getAdbPublicKeyPayload().toString(Charsets.UTF_8),
            second.getAdbPublicKeyPayload().toString(Charsets.UTF_8),
        )

        val token = ByteArray(20) { (it + 1).toByte() }
        val signature = first.signToken(token)
        assertEquals(256, signature.size)

        val pubBytes = dir.resolve("adbkey.x509").readBytes()
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(pubBytes)) as RSAPublicKey
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.DECRYPT_MODE, pubKey)
        val decrypted = cipher.doFinal(signature)
        assertEquals(35, decrypted.size)
        assertTrue(decrypted.copyOfRange(15, 35).contentEquals(token))
    }
}
