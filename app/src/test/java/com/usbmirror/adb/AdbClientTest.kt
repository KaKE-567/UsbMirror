package com.usbmirror.adb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AdbClientTest {

    private class PipedTransport(
        private val input: PipedInputStream,
        private val output: PipedOutputStream,
    ) : AdbByteTransport {
        val writeSizes = java.util.Collections.synchronizedList(mutableListOf<Int>())

        override fun readExact(length: Int): ByteArray {
            val buf = ByteArray(length)
            var off = 0
            while (off < length) {
                val n = input.read(buf, off, length - off)
                if (n < 0) throw java.io.EOFException("Pipe closed")
                off += n
            }
            return buf
        }

        override fun writeAll(bytes: ByteArray) {
            writeSizes.add(bytes.size)
            output.write(bytes)
            output.flush()
        }

        override fun close() {
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    @Test
    fun handshakePromptsForRsaKeyWhenSignatureUnrecognizedAndOpensShellStream() = runBlocking<Unit> {
        val hostIn = PipedInputStream(64 * 1024)
        val devOut = PipedOutputStream(hostIn)
        val devIn = PipedInputStream(64 * 1024)
        val hostOut = PipedOutputStream(devIn)

        val devTransport = PipedTransport(devIn, devOut)
        val hostTransport = PipedTransport(hostIn, hostOut)

        val executor = Executors.newSingleThreadExecutor()
        val devFuture = executor.submit {
            fun readPacket(): AdbPacket {
                val hdr = AdbPacket.parseHeader(devTransport.readExact(AdbPacket.HEADER_SIZE))
                val payload = if (hdr.dataLength > 0) devTransport.readExact(hdr.dataLength) else AdbPacket.EMPTY_BYTES
                return AdbPacket(hdr.command, hdr.arg0, hdr.arg1, payload)
            }

            // 1. Expect CNXN
            val cnxn = readPacket()
            assertEquals(AdbPacket.CMD_CNXN, cnxn.command)

            // 2. Send AUTH(TOKEN)
            val token = ByteArray(20) { 0x42 }
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_AUTH, AdbPacket.AUTH_TOKEN, 0, token).toWireBytes())

            // 3. Expect AUTH(SIGNATURE), reject with another AUTH(TOKEN)
            val sigPkt = readPacket()
            assertEquals(AdbPacket.CMD_AUTH, sigPkt.command)
            assertEquals(AdbPacket.AUTH_SIGNATURE, sigPkt.arg0)
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_AUTH, AdbPacket.AUTH_TOKEN, 0, token).toWireBytes())

            // 4. Expect AUTH(RSAPUBLICKEY), accept with CNXN
            val keyPkt = readPacket()
            assertEquals(AdbPacket.CMD_AUTH, keyPkt.command)
            assertEquals(AdbPacket.AUTH_RSAPUBLICKEY, keyPkt.arg0)
            devTransport.writeAll(
                AdbPacket(
                    AdbPacket.CMD_CNXN,
                    AdbPacket.VERSION,
                    65536,
                    "device::model=Pixel\u0000".toByteArray(),
                ).toWireBytes()
            )

            // 5. Expect OPEN shell:echo hi
            val openPkt = readPacket()
            assertEquals(AdbPacket.CMD_OPEN, openPkt.command)
            assertTrue(openPkt.payload.toString(Charsets.UTF_8).startsWith("shell:echo hi"))
            val remoteStreamId = 77
            val localStreamId = openPkt.arg0

            devTransport.writeAll(AdbPacket(AdbPacket.CMD_OKAY, remoteStreamId, localStreamId).toWireBytes())
            devTransport.writeAll(
                AdbPacket(AdbPacket.CMD_WRTE, remoteStreamId, localStreamId, "hi\n".toByteArray()).toWireBytes()
            )
            val ack = readPacket()
            assertEquals(AdbPacket.CMD_OKAY, ack.command)
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_CLSE, remoteStreamId, localStreamId).toWireBytes())
        }

        val client = AdbClient(hostTransport, AdbCrypto.generate())
        try {
            client.connect()
            assertEquals(AdbClient.AuthState.CONNECTED, client.authState.value)
            assertEquals("device::model=Pixel", client.deviceBanner)
            val out = client.runShellCommand("echo hi")
            assertEquals("hi\n", out)
            devFuture.get()
        } finally {
            client.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun streamSyncCloseSendsCmdClseAndClientCloseIsIdempotent() = runBlocking<Unit> {
        val hostIn = PipedInputStream(64 * 1024)
        val devOut = PipedOutputStream(hostIn)
        val devIn = PipedInputStream(64 * 1024)
        val hostOut = PipedOutputStream(devIn)

        val devTransport = PipedTransport(devIn, devOut)
        val hostTransport = PipedTransport(hostIn, hostOut)

        val executor = Executors.newSingleThreadExecutor()
        val devFuture = executor.submit {
            fun readPacket(): AdbPacket {
                val hdr = AdbPacket.parseHeader(devTransport.readExact(AdbPacket.HEADER_SIZE))
                val payload = if (hdr.dataLength > 0) devTransport.readExact(hdr.dataLength) else AdbPacket.EMPTY_BYTES
                return AdbPacket(hdr.command, hdr.arg0, hdr.arg1, payload)
            }

            // 1. Accept CNXN immediately without AUTH
            val cnxn = readPacket()
            assertEquals(AdbPacket.CMD_CNXN, cnxn.command)
            devTransport.writeAll(
                AdbPacket(
                    AdbPacket.CMD_CNXN,
                    AdbPacket.VERSION,
                    65536,
                    "device::model=Test\u0000".toByteArray(),
                ).toWireBytes()
            )

            // 2. Accept OPEN localabstract:usbmirror_video
            val openPkt = readPacket()
            assertEquals(AdbPacket.CMD_OPEN, openPkt.command)
            val localStreamId = openPkt.arg0
            val remoteStreamId = 99
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_OKAY, remoteStreamId, localStreamId).toWireBytes())

            // 3. Expect CMD_CLSE when host calls synchronous stream.close()
            val clsePkt = readPacket()
            assertEquals(AdbPacket.CMD_CLSE, clsePkt.command)
            assertEquals(localStreamId, clsePkt.arg0)
            assertEquals(remoteStreamId, clsePkt.arg1)
        }

        val client = AdbClient(hostTransport, AdbCrypto.generate())
        try {
            client.connect()
            val stream = client.openStream("localabstract:usbmirror_video")
            stream.close()
            devFuture.get()
        } finally {
            client.close()
            client.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun clientCloseUnblocksPendingOpenStreamWithoutHanging() = runBlocking<Unit> {
        val hostIn = PipedInputStream(64 * 1024)
        val devOut = PipedOutputStream(hostIn)
        val devIn = PipedInputStream(64 * 1024)
        val hostOut = PipedOutputStream(devIn)

        val devTransport = PipedTransport(devIn, devOut)
        val hostTransport = PipedTransport(hostIn, hostOut)

        val openSeen = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val devFuture = executor.submit {
            fun readPacket(): AdbPacket {
                val hdr = AdbPacket.parseHeader(devTransport.readExact(AdbPacket.HEADER_SIZE))
                val payload = if (hdr.dataLength > 0) devTransport.readExact(hdr.dataLength) else AdbPacket.EMPTY_BYTES
                return AdbPacket(hdr.command, hdr.arg0, hdr.arg1, payload)
            }

            readPacket() // CNXN
            devTransport.writeAll(
                AdbPacket(
                    AdbPacket.CMD_CNXN,
                    AdbPacket.VERSION,
                    65536,
                    "device::model=Test\u0000".toByteArray(),
                ).toWireBytes()
            )
            readPacket() // OPEN (never answered with OKAY)
            openSeen.countDown()
        }

        val client = AdbClient(hostTransport, AdbCrypto.generate())
        try {
            client.connect()
            val pendingOpen = async(Dispatchers.IO) {
                runCatching { client.openStream("localabstract:usbmirror_video") }
            }
            assertTrue(openSeen.await(5, TimeUnit.SECONDS))
            client.close()
            val openResult = withTimeout(5_000L) { pendingOpen.await() }
            assertTrue(openResult.exceptionOrNull() is IOException)
            devFuture.get()
        } finally {
            client.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun blockingInputStreamDeliversMultipleChunksAndEofInOrder() = runBlocking<Unit> {
        val hostIn = PipedInputStream(64 * 1024)
        val devOut = PipedOutputStream(hostIn)
        val devIn = PipedInputStream(64 * 1024)
        val hostOut = PipedOutputStream(devIn)

        val devTransport = PipedTransport(devIn, devOut)
        val hostTransport = PipedTransport(hostIn, hostOut)

        val executor = Executors.newSingleThreadExecutor()
        val devFuture = executor.submit {
            fun readPacket(): AdbPacket {
                val hdr = AdbPacket.parseHeader(devTransport.readExact(AdbPacket.HEADER_SIZE))
                val payload = if (hdr.dataLength > 0) devTransport.readExact(hdr.dataLength) else AdbPacket.EMPTY_BYTES
                return AdbPacket(hdr.command, hdr.arg0, hdr.arg1, payload)
            }

            readPacket() // CNXN
            devTransport.writeAll(
                AdbPacket(
                    AdbPacket.CMD_CNXN,
                    AdbPacket.VERSION,
                    65536,
                    "device::model=Test\u0000".toByteArray(),
                ).toWireBytes()
            )
            val openPkt = readPacket()
            val localId = openPkt.arg0
            val remoteId = 42
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_OKAY, remoteId, localId).toWireBytes())
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_WRTE, remoteId, localId, "part1-".toByteArray()).toWireBytes())
            assertEquals(AdbPacket.CMD_OKAY, readPacket().command)
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_WRTE, remoteId, localId, "part2".toByteArray()).toWireBytes())
            assertEquals(AdbPacket.CMD_OKAY, readPacket().command)
            devTransport.writeAll(AdbPacket(AdbPacket.CMD_CLSE, remoteId, localId).toWireBytes())
        }

        val client = AdbClient(hostTransport, AdbCrypto.generate())
        try {
            client.connect()
            val stream = client.openStream("localabstract:usbmirror_video")
            val text = stream.asBlockingInputStream().bufferedReader().use { it.readText() }
            assertEquals("part1-part2", text)
            devFuture.get()
            // CNXN (24B hdr + 16B banner), OPEN (24B hdr + 29B dest), OKAYs (24B hdr each)
            assertEquals(AdbPacket.HEADER_SIZE, hostTransport.writeSizes[0])
            assertEquals("host::usbmirror\u0000".length, hostTransport.writeSizes[1])
            assertEquals(AdbPacket.HEADER_SIZE, hostTransport.writeSizes[2])
            assertEquals("localabstract:usbmirror_video\u0000".length, hostTransport.writeSizes[3])
        } finally {
            client.close()
            executor.shutdownNow()
        }
    }
}
