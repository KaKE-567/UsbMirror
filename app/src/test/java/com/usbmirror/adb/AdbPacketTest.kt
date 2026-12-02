package com.usbmirror.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPacketTest {

    @Test
    fun headerRoundTripPreservesFieldsAndChecksum() {
        val payload = "host::usbmirror\u0000".toByteArray(Charsets.UTF_8)
        val packet = AdbPacket(
            command = AdbPacket.CMD_CNXN,
            arg0 = AdbPacket.VERSION,
            arg1 = AdbPacket.DEFAULT_MAX_DATA,
            payload = payload,
        )

        val wire = packet.toWireBytes()
        assertEquals(AdbPacket.HEADER_SIZE + payload.size, wire.size)

        val parsed = AdbPacket.parseHeader(wire.copyOfRange(0, AdbPacket.HEADER_SIZE))
        assertEquals(AdbPacket.CMD_CNXN, parsed.command)
        assertEquals(AdbPacket.VERSION, parsed.arg0)
        assertEquals(AdbPacket.DEFAULT_MAX_DATA, parsed.arg1)
        assertEquals(payload.size, parsed.dataLength)
        assertEquals(AdbPacket.checksum(payload), parsed.dataChecksum)
        assertTrue(parsed.isValidMagic())
        assertArrayEquals(payload, wire.copyOfRange(AdbPacket.HEADER_SIZE, wire.size))
    }

    @Test
    fun invalidMagicIsDetected() {
        val header = AdbPacket(AdbPacket.CMD_OPEN, 1, 0, byteArrayOf(1, 2, 3)).toHeaderBytes()
        header[20] = (header[20].toInt() xor 0xFF).toByte()

        val parsed = AdbPacket.parseHeader(header)
        assertFalse(parsed.isValidMagic())
    }
}
