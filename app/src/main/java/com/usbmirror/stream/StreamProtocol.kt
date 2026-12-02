package com.usbmirror.stream

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class StreamHeader(
    val magic: Int,
    val arg1: Int,
    val arg2: Int,
)

data class StreamPacket(
    val flags: Int,
    val ptsUs: Long,
    val payload: ByteArray,
) {
    val isConfig: Boolean get() = (flags and FLAG_CONFIG) != 0
    val isKeyFrame: Boolean get() = (flags and FLAG_KEY_FRAME) != 0
    val isResolutionChange: Boolean get() = (flags and FLAG_RESOLUTION_CHANGE) != 0
    val isKeepalive: Boolean get() = (flags and FLAG_KEEPALIVE) != 0

    fun parseResolution(): Pair<Int, Int>? {
        if (!isResolutionChange || payload.size < 8) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        return buf.int to buf.int
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StreamPacket) return false
        return flags == other.flags && ptsUs == other.ptsUs && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = flags
        result = 31 * result + ptsUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        const val FLAG_CONFIG = 1
        const val FLAG_KEY_FRAME = 2
        const val FLAG_RESOLUTION_CHANGE = 4
        const val FLAG_KEEPALIVE = 8
    }
}

object StreamProtocol {
    const val VIDEO_MAGIC = 0x5553424D // "USBM"
    const val AUDIO_MAGIC = 0x55534241 // "USBA"
    private const val MAX_PACKET_BYTES = 16 * 1024 * 1024

    fun readHeader(input: DataInputStream, expectedMagic: Int): StreamHeader {
        val magic = input.readInt()
        if (magic != expectedMagic) {
            throw IOException(
                "Unexpected stream magic: 0x${magic.toString(16)} (expected 0x${expectedMagic.toString(16)})"
            )
        }
        val arg1 = input.readInt()
        val arg2 = input.readInt()
        return StreamHeader(magic, arg1, arg2)
    }

    fun readPacket(input: DataInputStream): StreamPacket {
        val flags = input.readInt()
        val ptsUs = input.readLong()
        val size = input.readInt()
        if (size < 0 || size > MAX_PACKET_BYTES) {
            throw IOException("Invalid stream packet size: $size")
        }
        val payload = ByteArray(size)
        if (size > 0) {
            input.readFully(payload)
        }
        return StreamPacket(flags, ptsUs, payload)
    }
}
