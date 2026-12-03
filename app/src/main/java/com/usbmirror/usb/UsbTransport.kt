package com.usbmirror.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.usbmirror.adb.AdbByteTransport
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

internal interface UsbIo : AutoCloseable {
    val inMaxPacketSize: Int
    fun bulkRead(buffer: ByteArray, length: Int, timeoutMs: Int): Int
    fun bulkWrite(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int
}

/**
 * [AdbByteTransport] backed by Android USB Host bulk endpoints for an ADB interface.
 */
class UsbTransport internal constructor(
    private val io: UsbIo,
    private val isDeviceStillAttached: () -> Boolean,
) : AdbByteTransport {

    private val closed = AtomicBoolean(false)
    private var readCache = EMPTY_BYTES
    private var readCachePos = 0
    private var readBuffer = ByteArray(BULK_READ_BUFFER_SIZE)

    @Volatile
    private var idleReadTimeoutMs: Long = 0L

    fun setIdleReadTimeoutMs(timeoutMs: Long) {
        idleReadTimeoutMs = timeoutMs
    }

    override fun readExact(length: Int): ByteArray {
        require(length >= 0) { "length must be >= 0, got $length" }
        if (closed.get()) {
            throw IOException("USB transport closed")
        }
        if (length == 0) {
            return EMPTY_BYTES
        }

        val result = ByteArray(length)
        var filled = 0

        if (readCachePos < readCache.size) {
            val available = readCache.size - readCachePos
            val toCopy = minOf(length, available)
            System.arraycopy(readCache, readCachePos, result, 0, toCopy)
            readCachePos += toCopy
            filled += toCopy
            if (readCachePos >= readCache.size) {
                readCache = EMPTY_BYTES
                readCachePos = 0
            }
        }

        val maxPacket = maxOf(io.inMaxPacketSize, 1)
        if (readBuffer.size < maxPacket) {
            readBuffer = ByteArray(maxPacket)
        }
        var idleSinceMs = System.currentTimeMillis()
        while (filled < length) {
            if (closed.get()) {
                throw IOException("USB transport closed")
            }
            val needed = length - filled
            val requestLen = computeReadRequestLength(needed, maxPacket, readBuffer.size)
            val n = io.bulkRead(readBuffer, requestLen, READ_POLL_TIMEOUT_MS)
            if (n <= 0) {
                if (closed.get()) {
                    throw IOException("USB transport closed")
                }
                if (!isDeviceStillAttached()) {
                    throw IOException("USB device detached")
                }
                val maxIdle = idleReadTimeoutMs
                if (maxIdle > 0L && System.currentTimeMillis() - idleSinceMs >= maxIdle) {
                    throw IOException("USB bulk read stalled (no data for ${maxIdle}ms)")
                }
                continue
            }
            idleSinceMs = System.currentTimeMillis()

            val count = minOf(n, readBuffer.size)
            val toCopy = minOf(count, needed)
            System.arraycopy(readBuffer, 0, result, filled, toCopy)
            filled += toCopy

            if (count > toCopy) {
                readCache = readBuffer.copyOfRange(toCopy, count)
                readCachePos = 0
            }
        }
        return result
    }

    override fun writeAll(bytes: ByteArray) {
        writeChunked(bytes, checkClosedBeforeStart = true)
    }

    override fun writeFrame(header: ByteArray, payload: ByteArray) {
        writeChunked(header, checkClosedBeforeStart = true)
        if (payload.isNotEmpty()) {
            // Once the 24-byte ADB header is on the wire, finish the payload unless the USB handle itself fails
            writeChunked(payload, checkClosedBeforeStart = false)
        }
    }

    private fun writeChunked(bytes: ByteArray, checkClosedBeforeStart: Boolean) {
        var offset = 0
        while (offset < bytes.size) {
            if (checkClosedBeforeStart && closed.get()) {
                throw IOException("USB transport closed")
            }
            val chunkLen = minOf(bytes.size - offset, MAX_BULK_WRITE)
            val transferred = io.bulkWrite(bytes, offset, chunkLen, WRITE_TIMEOUT_MS)
            if (transferred <= 0) {
                if (closed.get()) {
                    throw IOException("USB transport closed")
                }
                throw IOException("USB bulk write failed ($transferred)")
            }
            offset += transferred
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { io.close() }
        }
    }

    private class AndroidUsbIo(
        private val connection: UsbDeviceConnection,
        private val usbInterface: UsbInterface,
        private val inEndpoint: UsbEndpoint,
        private val outEndpoint: UsbEndpoint,
    ) : UsbIo {
        override val inMaxPacketSize: Int
            get() = inEndpoint.maxPacketSize

        override fun bulkRead(buffer: ByteArray, length: Int, timeoutMs: Int): Int =
            connection.bulkTransfer(inEndpoint, buffer, length, timeoutMs)

        override fun bulkWrite(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
            connection.bulkTransfer(outEndpoint, buffer, offset, length, timeoutMs)

        override fun close() {
            runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
        }
    }

    companion object {
        const val ADB_CLASS = 0xFF
        const val ADB_SUBCLASS = 0x42
        const val ADB_PROTOCOL = 0x01
        private const val READ_POLL_TIMEOUT_MS = 1_000
        private const val WRITE_TIMEOUT_MS = 5_000
        private const val BULK_READ_BUFFER_SIZE = 16 * 1024
        private const val MAX_BULK_WRITE = 16 * 1024
        private val EMPTY_BYTES = ByteArray(0)

        /**
         * Caps each bulk IN URB to the remaining bytes rounded up to [maxPacketSize] (and at most
         * [maxBufferSize]). Because FunctionFS `adbd` splits transfers into 16 KB chunks without
         * emitting a ZLP when a trailing chunk < 16 KB is a multiple of `wMaxPacketSize`, requesting
         * a full 16 KB URB for a smaller payload (e.g. 4096 B) would block until timeout and drop data.
         */
        internal fun computeReadRequestLength(
            needed: Int,
            maxPacketSize: Int,
            maxBufferSize: Int = BULK_READ_BUFFER_SIZE,
        ): Int {
            if (needed <= 0) return 0
            val packet = maxOf(maxPacketSize, 1)
            val cap = maxOf(maxBufferSize, packet)
            val alignedNeeded = ((needed.toLong() + packet - 1L) / packet) * packet
            return minOf(alignedNeeded, cap.toLong()).toInt()
        }

        fun findAdbInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == ADB_CLASS &&
                    iface.interfaceSubclass == ADB_SUBCLASS &&
                    iface.interfaceProtocol == ADB_PROTOCOL
                ) {
                    return iface
                }
            }
            return null
        }

        fun open(usbManager: UsbManager, device: UsbDevice): UsbTransport {
            val iface = findAdbInterface(device)
                ?: throw IOException("No ADB interface found on USB device ${device.deviceName}")

            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) {
                        inEp = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        outEp = ep
                    }
                }
            }
            if (inEp == null || outEp == null) {
                throw IOException("Missing bulk IN/OUT endpoints on ADB interface")
            }

            val connection = usbManager.openDevice(device)
                ?: throw IOException("Failed to open USB device ${device.deviceName}")
            if (!connection.claimInterface(iface, true)) {
                connection.close()
                throw IOException("Failed to claim ADB USB interface")
            }
            val deviceName = device.deviceName
            return UsbTransport(
                io = AndroidUsbIo(connection, iface, inEp, outEp),
            ) {
                usbManager.deviceList.containsKey(deviceName)
            }
        }
    }
}
