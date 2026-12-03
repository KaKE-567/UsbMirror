package com.usbmirror.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UsbTransportTest {

    private class FakeUsbIo(
        override val inMaxPacketSize: Int = 512,
        private val onBulkRead: (buffer: ByteArray, length: Int, timeoutMs: Int) -> Int = { _, _, _ -> -1 },
        private val onBulkWrite: (buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int) -> Int = { _, _, len, _ -> len },
    ) : UsbIo {
        val readLengths = mutableListOf<Int>()
        val writeChunks = mutableListOf<Int>()
        val closeCount = AtomicInteger(0)

        override fun bulkRead(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            readLengths.add(length)
            return onBulkRead(buffer, length, timeoutMs)
        }

        override fun bulkWrite(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            writeChunks.add(length)
            return onBulkWrite(buffer, offset, length, timeoutMs)
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun computeReadRequestLengthAlignsToMaxPacketAndCapsAtBufferSize() {
        assertEquals(0, UsbTransport.computeReadRequestLength(0, 512, 16_384))
        assertEquals(0, UsbTransport.computeReadRequestLength(-5, 512, 16_384))
        assertEquals(512, UsbTransport.computeReadRequestLength(24, 512, 16_384))
        assertEquals(1024, UsbTransport.computeReadRequestLength(24, 1024, 16_384))
        assertEquals(4096, UsbTransport.computeReadRequestLength(4096, 512, 16_384))
        assertEquals(4096, UsbTransport.computeReadRequestLength(4096, 1024, 16_384))
        assertEquals(8192, UsbTransport.computeReadRequestLength(8192, 512, 16_384))
        assertEquals(8192, UsbTransport.computeReadRequestLength(8192, 1024, 16_384))
        assertEquals(4608, UsbTransport.computeReadRequestLength(4100, 512, 16_384))
        assertEquals(16_384, UsbTransport.computeReadRequestLength(16_384, 512, 16_384))
        assertEquals(16_384, UsbTransport.computeReadRequestLength(20_480, 512, 16_384))
    }

    @Test
    fun readExactRequestsBoundedUrbLengthsSoAdbdWithoutZlpDoesNotStall() {
        // Simulate FunctionFS adbd: sends 24B header, 4096B payload (multiple of 512 without ZLP),
        // then 20480B payload split into 16384B + 4096B (also without ZLP).
        // If host requests more than what adbd sends when payload is a multiple of maxPacketSize,
        // the simulated kernel returns -1 (timeout) instead of completing!
        val header = ByteArray(24) { it.toByte() }
        val payload4k = ByteArray(4096) { (it and 0xFF).toByte() }
        val payload20k = ByteArray(20_480) { ((it * 7) and 0xFF).toByte() }
        val queue = ArrayDeque(listOf(header, payload4k, payload20k.copyOfRange(0, 16_384), payload20k.copyOfRange(16_384, 20_480)))

        val io = FakeUsbIo(
            inMaxPacketSize = 512,
            onBulkRead = { buffer, length, _ ->
                val next = queue.first()
                // Exact multiple of 512 < 16384 without ZLP only completes if length == next.size
                if (next.size % 512 == 0 && next.size < length) {
                    return@FakeUsbIo -1
                }
                queue.removeFirst()
                val n = minOf(next.size, length)
                System.arraycopy(next, 0, buffer, 0, n)
                n
            },
        )
        val transport = UsbTransport(io) { true }

        assertArrayEquals(header, transport.readExact(24))
        assertArrayEquals(payload4k, transport.readExact(4096))
        assertArrayEquals(payload20k, transport.readExact(20_480))
        assertEquals(listOf(512, 4096, 16_384, 4096), io.readLengths)
    }

    @Test
    fun readExactConsumesCachedLeftoverBytesBeforeRequestingExactRemainingAlignedLength() {
        val firstTransfer = ByteArray(24) { it.toByte() }
        val secondTransfer = ByteArray(6) { (100 + it).toByte() }
        val transfers = ArrayDeque(listOf(firstTransfer, secondTransfer))

        val io = FakeUsbIo(
            inMaxPacketSize = 512,
            onBulkRead = { buffer, length, _ ->
                val chunk = transfers.removeFirst()
                val n = minOf(chunk.size, length)
                System.arraycopy(chunk, 0, buffer, 0, n)
                n
            },
        )
        val transport = UsbTransport(io) { true }

        // Read 10 bytes -> 24 transferred, 14 cached
        assertArrayEquals(firstTransfer.copyOfRange(0, 10), transport.readExact(10))
        // Read 14 bytes -> served entirely from cache without USB read
        assertArrayEquals(firstTransfer.copyOfRange(10, 24), transport.readExact(14))
        assertEquals(listOf(512), io.readLengths)

        // Read 6 bytes -> issues 512-byte read
        assertArrayEquals(secondTransfer, transport.readExact(6))
        assertEquals(listOf(512, 512), io.readLengths)
    }

    @Test
    fun readExactHandlesZeroAndNegativeLengths() {
        val io = FakeUsbIo()
        val transport = UsbTransport(io) { true }

        assertEquals(0, transport.readExact(0).size)
        assertEquals(emptyList<Int>(), io.readLengths)

        try {
            transport.readExact(-1)
            fail("Expected IllegalArgumentException for negative length")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun closeIsIdempotentAndAbortsBlockedReadImmediatelyWithoutTightLoop() {
        val readCalls = AtomicInteger(0)
        lateinit var transport: UsbTransport
        val io = FakeUsbIo(
            onBulkRead = { _, _, _ ->
                val call = readCalls.incrementAndGet()
                if (call == 1) {
                    // Simulate another thread closing the transport while bulkTransfer is blocked
                    transport.close()
                }
                -1
            },
        )
        transport = UsbTransport(io) { true }
        transport.setIdleReadTimeoutMs(5_000L)

        try {
            transport.readExact(24)
            fail("Expected IOException when transport closed")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(1, readCalls.get())

        // Calling close multiple times only closes underlying UsbIo once
        transport.close()
        transport.close()
        assertEquals(1, io.closeCount.get())

        // Subsequent reads/writes fail immediately without touching USB
        try {
            transport.readExact(4)
            fail("Expected IOException after close")
        } catch (_: IOException) {
            // expected
        }
        try {
            transport.writeAll(byteArrayOf(1, 2, 3))
            fail("Expected IOException after close")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(1, readCalls.get())
        assertEquals(emptyList<Int>(), io.writeChunks)
    }

    @Test
    fun readExactThrowsOnDetachAndIdleStall() {
        val attached = AtomicBoolean(true)
        val ioDetach = FakeUsbIo(onBulkRead = { _, _, _ ->
            attached.set(false)
            -1
        })
        val detachTransport = UsbTransport(ioDetach) { attached.get() }
        try {
            detachTransport.readExact(24)
            fail("Expected detach IOException")
        } catch (e: IOException) {
            assertEquals("USB device detached", e.message)
        }

        val ioStall = FakeUsbIo(onBulkRead = { _, _, _ -> -1 })
        val stallTransport = UsbTransport(ioStall) { true }
        stallTransport.setIdleReadTimeoutMs(10L)
        try {
            stallTransport.readExact(24)
            fail("Expected stall IOException")
        } catch (e: IOException) {
            assertEquals("USB bulk read stalled (no data for 10ms)", e.message)
        }

        // Single ZLP (n == 0) followed by data succeeds; repeated ZLP storm respects idle timeout
        val zlpCalls = AtomicInteger(0)
        val zlpThenDataIo = FakeUsbIo(onBulkRead = { buffer, _, _ ->
            if (zlpCalls.incrementAndGet() == 1) {
                0
            } else {
                buffer[0] = 0x2A
                1
            }
        })
        val zlpTransport = UsbTransport(zlpThenDataIo) { true }
        zlpTransport.setIdleReadTimeoutMs(500L)
        assertArrayEquals(byteArrayOf(0x2A), zlpTransport.readExact(1))

        val zlpStormIo = FakeUsbIo(onBulkRead = { _, _, _ -> 0 })
        val zlpStormTransport = UsbTransport(zlpStormIo) { true }
        zlpStormTransport.setIdleReadTimeoutMs(10L)
        try {
            zlpStormTransport.readExact(4)
            fail("Expected stall IOException on ZLP storm")
        } catch (e: IOException) {
            assertEquals("USB bulk read stalled (no data for 10ms)", e.message)
        }
    }

    @Test
    fun writeAllChunksAt16KbAndThrowsOnNonPositiveTransfer() {
        val io = FakeUsbIo()
        val transport = UsbTransport(io) { true }
        transport.writeAll(ByteArray(20_000))
        assertEquals(listOf(16_384, 3_616), io.writeChunks)

        val failingIo = FakeUsbIo(onBulkWrite = { _, _, _, _ -> 0 })
        val failingTransport = UsbTransport(failingIo) { true }
        try {
            failingTransport.writeAll(byteArrayOf(1, 2, 3))
            fail("Expected IOException on 0-byte write")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun writeFrameCompletesPayloadAfterHeaderEvenIfCloseRequestedMidFrame() {
        lateinit var transport: UsbTransport
        val writeCount = AtomicInteger(0)
        val io = FakeUsbIo(onBulkWrite = { _, _, len, _ ->
            if (writeCount.incrementAndGet() == 1) {
                transport.close()
            }
            len
        })
        transport = UsbTransport(io) { true }

        transport.writeFrame(ByteArray(24), ByteArray(16))
        assertEquals(listOf(24, 16), io.writeChunks)
    }
}
