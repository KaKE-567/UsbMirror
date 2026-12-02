package com.usbmirror.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

class StreamProtocolTest {

    @Test
    fun readsVideoHeaderAndPacketsIncludingResolutionChange() {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeInt(StreamProtocol.VIDEO_MAGIC)
            out.writeInt(1080)
            out.writeInt(2400)

            // Config packet
            val csd = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
            out.writeInt(StreamPacket.FLAG_CONFIG)
            out.writeLong(1234L)
            out.writeInt(csd.size)
            out.write(csd)

            // Resolution change packet
            out.writeInt(StreamPacket.FLAG_RESOLUTION_CHANGE)
            out.writeLong(0L)
            out.writeInt(8)
            out.writeInt(2400)
            out.writeInt(1080)

            // Keepalive packet
            out.writeInt(StreamPacket.FLAG_KEEPALIVE)
            out.writeLong(0L)
            out.writeInt(0)
        }

        val input = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val header = StreamProtocol.readHeader(input, StreamProtocol.VIDEO_MAGIC)
        assertEquals(1080, header.arg1)
        assertEquals(2400, header.arg2)

        val p1 = StreamProtocol.readPacket(input)
        assertTrue(p1.isConfig)
        assertEquals(1234L, p1.ptsUs)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42), p1.payload)

        val p2 = StreamProtocol.readPacket(input)
        assertTrue(p2.isResolutionChange)
        assertEquals(2400 to 1080, p2.parseResolution())

        val p3 = StreamProtocol.readPacket(input)
        assertTrue(p3.isKeepalive)
        assertEquals(0, p3.payload.size)
    }

    @Test
    fun buildsStandardAacLcAudioSpecificConfig() {
        // 48000 Hz (index 3), stereo (2 channels), AAC-LC (objectType 2): 0x11 0x90
        assertArrayEquals(
            byteArrayOf(0x11, 0x90.toByte()),
            AudioStreamPlayer.buildAacLcConfig(48_000, 2),
        )
    }

    @Test(expected = IOException::class)
    fun rejectsMismatchedStreamMagic() {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeInt(StreamProtocol.AUDIO_MAGIC)
            out.writeInt(48_000)
            out.writeInt(2)
        }
        val input = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        StreamProtocol.readHeader(input, StreamProtocol.VIDEO_MAGIC)
    }
}
