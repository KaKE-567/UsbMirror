package com.usbmirror.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.usbmirror.adb.AdbByteTransport
import java.io.IOException

/**
 * [AdbByteTransport] backed by Android USB Host bulk endpoints for an ADB interface.
 */
class UsbTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
    private val isDeviceStillAttached: () -> Boolean,
) : AdbByteTransport {

    private var readCache = ByteArray(0)
    private var readCachePos = 0

    @Volatile
    private var idleReadTimeoutMs: Long = 0L

    fun setIdleReadTimeoutMs(timeoutMs: Long) {
        idleReadTimeoutMs = timeoutMs
    }

    override fun readExact(length: Int): ByteArray {
        val result = ByteArray(length)
        var filled = 0

        if (readCachePos < readCache.size) {
            val available = readCache.size - readCachePos
            val toCopy = minOf(length, available)
            System.arraycopy(readCache, readCachePos, result, 0, toCopy)
            readCachePos += toCopy
            filled += toCopy
        }

        val packetBuf = ByteArray(maxOf(inEndpoint.maxPacketSize, 16 * 1024))
        var idleSinceMs = System.currentTimeMillis()
        while (filled < length) {
            val n = connection.bulkTransfer(
                inEndpoint,
                packetBuf,
                packetBuf.size,
                READ_POLL_TIMEOUT_MS,
            )
            if (n < 0) {
                if (!isDeviceStillAttached()) {
                    throw IOException("USB device detached")
                }
                val maxIdle = idleReadTimeoutMs
                if (maxIdle > 0L && System.currentTimeMillis() - idleSinceMs >= maxIdle) {
                    throw IOException("USB bulk read stalled (no data for ${maxIdle}ms)")
                }
                continue
            }
            if (n == 0) continue
            idleSinceMs = System.currentTimeMillis()

            val needed = length - filled
            val toCopy = minOf(n, needed)
            System.arraycopy(packetBuf, 0, result, filled, toCopy)
            filled += toCopy

            if (n > toCopy) {
                readCache = packetBuf.copyOfRange(toCopy, n)
                readCachePos = 0
            }
        }
        return result
    }

    override fun writeAll(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val chunkLen = minOf(bytes.size - offset, MAX_BULK_WRITE)
            val transferred = connection.bulkTransfer(
                outEndpoint,
                bytes,
                offset,
                chunkLen,
                WRITE_TIMEOUT_MS,
            )
            if (transferred < 0) {
                throw IOException("USB bulk write failed ($transferred)")
            }
            offset += transferred
        }
    }

    override fun close() {
        runCatching { connection.releaseInterface(usbInterface) }
        runCatching { connection.close() }
    }

    companion object {
        const val ADB_CLASS = 0xFF
        const val ADB_SUBCLASS = 0x42
        const val ADB_PROTOCOL = 0x01
        private const val READ_POLL_TIMEOUT_MS = 1_000
        private const val WRITE_TIMEOUT_MS = 5_000
        private const val MAX_BULK_WRITE = 16 * 1024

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
            return UsbTransport(connection, iface, inEp, outEp) {
                usbManager.deviceList.containsKey(deviceName)
            }
        }
    }
}
