package com.usbmirror.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Represents a framed ADB protocol packet (24-byte little-endian header + optional payload).
 */
data class AdbPacket(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val payload: ByteArray = EMPTY_BYTES,
) {
    fun toHeaderBytes(): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command)
            .putInt(arg0)
            .putInt(arg1)
            .putInt(payload.size)
            .putInt(checksum(payload))
            .putInt(command xor -1)
            .array()

    fun toWireBytes(): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        System.arraycopy(toHeaderBytes(), 0, out, 0, HEADER_SIZE)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, HEADER_SIZE, payload.size)
        }
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdbPacket) return false
        return command == other.command &&
            arg0 == other.arg0 &&
            arg1 == other.arg1 &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = command
        result = 31 * result + arg0
        result = 31 * result + arg1
        result = 31 * result + payload.contentHashCode()
        return result
    }

    data class Header(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val dataLength: Int,
        val dataChecksum: Int,
        val magic: Int,
    ) {
        fun isValidMagic(): Boolean = magic == (command xor -1)
    }

    companion object {
        const val HEADER_SIZE = 24
        const val VERSION = 0x01000001
        const val DEFAULT_MAX_DATA = 256 * 1024

        const val CMD_SYNC = 0x434e5953
        const val CMD_CNXN = 0x4e584e43
        const val CMD_OPEN = 0x4e45504f
        const val CMD_OKAY = 0x59414b4f
        const val CMD_CLSE = 0x45534c43
        const val CMD_WRTE = 0x45545257
        const val CMD_AUTH = 0x48545541

        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSAPUBLICKEY = 3

        val EMPTY_BYTES = ByteArray(0)

        fun checksum(data: ByteArray): Int {
            var sum = 0
            for (b in data) {
                sum += b.toInt() and 0xFF
            }
            return sum
        }

        fun parseHeader(bytes: ByteArray): Header {
            require(bytes.size == HEADER_SIZE) {
                "Expected $HEADER_SIZE-byte ADB header, got ${bytes.size}"
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return Header(
                command = buf.int,
                arg0 = buf.int,
                arg1 = buf.int,
                dataLength = buf.int,
                dataChecksum = buf.int,
                magic = buf.int,
            )
        }
    }
}
