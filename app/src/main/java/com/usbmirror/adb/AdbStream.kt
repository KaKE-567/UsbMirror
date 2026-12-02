package com.usbmirror.adb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional multiplexed ADB logical stream with flow-controlled writes and buffered reads.
 */
class AdbStream internal constructor(
    val localId: Int,
    private val sendPacket: (AdbPacket) -> Unit,
    private val maxPayloadSize: () -> Int,
    private val onCloseLocal: (Int) -> Unit,
) : AutoCloseable {

    @Volatile
    var remoteId: Int = 0
        internal set

    internal val openDeferred = CompletableDeferred<Unit>()
    private val incomingChunks = LinkedBlockingQueue<ByteArray>()
    private val writeReadyQueue = Channel<Unit>(capacity = Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)

    @Volatile
    internal var closeCause: Throwable? = null
        private set

    internal fun onOpenAck(assignedRemoteId: Int) {
        remoteId = assignedRemoteId
        openDeferred.complete(Unit)
    }

    internal fun onOkayReceived() {
        writeReadyQueue.trySend(Unit)
    }

    internal fun onDataReceived(bytes: ByteArray) {
        if (bytes.isNotEmpty() && !closed.get()) {
            incomingChunks.offer(bytes)
        }
    }

    internal fun onRemoteClose(cause: Throwable? = null) {
        if (closed.compareAndSet(false, true)) {
            closeCause = cause
            if (!openDeferred.isCompleted) {
                openDeferred.completeExceptionally(
                    cause ?: IOException("ADB stream $localId closed before opening")
                )
            }
            incomingChunks.offer(EOF_MARKER)
            writeReadyQueue.close()
            onCloseLocal(localId)
        }
    }

    suspend fun awaitOpen() {
        openDeferred.await()
    }

    suspend fun write(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (closed.get()) throw IOException("ADB stream $localId is closed")
        var pos = offset
        val end = offset + length
        while (pos < end) {
            if (closed.get()) throw IOException("ADB stream $localId closed while writing")
            val chunkLen = minOf(end - pos, maxPayloadSize())
            val slice = data.copyOfRange(pos, pos + chunkLen)
            sendPacket(AdbPacket(AdbPacket.CMD_WRTE, localId, remoteId, slice))
            // Wait for OKAY flow-control ack from remote
            writeReadyQueue.receiveCatching().getOrNull()
                ?: throw IOException("ADB stream $localId closed awaiting OKAY")
            pos += chunkLen
        }
    }

    internal fun readChunkBlocking(): ByteArray? {
        val next = try {
            incomingChunks.take()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (next === EOF_MARKER) {
            incomingChunks.offer(EOF_MARKER)
            return null
        }
        return next
    }

    suspend fun readChunk(): ByteArray? =
        runInterruptible(Dispatchers.IO) { readChunkBlocking() }

    suspend fun readAllText(): String {
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        while (true) {
            val chunk = readChunk() ?: break
            chunks.add(chunk)
            total += chunk.size
        }
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out.toString(Charsets.UTF_8)
    }

    fun asBlockingInputStream(): InputStream = AdbStreamInputStream(this)

    suspend fun closeAsync() {
        close()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            if (!openDeferred.isCompleted) {
                openDeferred.completeExceptionally(IOException("ADB stream $localId closed"))
            }
            incomingChunks.offer(EOF_MARKER)
            writeReadyQueue.close()
            val rId = remoteId
            if (rId != 0) {
                runCatching {
                    sendPacket(AdbPacket(AdbPacket.CMD_CLSE, localId, rId))
                }
            }
            onCloseLocal(localId)
        }
    }

    private class AdbStreamInputStream(
        private val stream: AdbStream,
    ) : InputStream() {
        private var currentChunk: ByteArray? = null
        private var currentPos: Int = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (currentChunk == null || currentPos >= currentChunk!!.size) {
                val next = stream.readChunkBlocking()
                if (next == null) {
                    val cause = stream.closeCause
                    if (cause != null) {
                        throw (cause as? IOException ?: IOException(cause.message ?: "ADB stream error", cause))
                    }
                    return -1
                }
                if (next.isNotEmpty()) {
                    currentChunk = next
                    currentPos = 0
                }
            }
            val chunk = currentChunk ?: return -1
            val available = chunk.size - currentPos
            val toCopy = minOf(len, available)
            System.arraycopy(chunk, currentPos, b, off, toCopy)
            currentPos += toCopy
            return toCopy
        }

        override fun close() {
            stream.close()
        }
    }

    companion object {
        private val EOF_MARKER = ByteArray(0)
    }
}
