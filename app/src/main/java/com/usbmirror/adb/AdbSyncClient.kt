package com.usbmirror.adb

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal ADB `sync:` protocol client to push `mirror-server.jar` to `/data/local/tmp/`.
 */
object AdbSyncClient {
    private const val MAX_SYNC_DATA = 64 * 1024

    suspend fun pushFile(
        client: AdbClient,
        source: InputStream,
        remotePath: String,
        permissionsMode: Int = 0b110_100_100, // 0644
    ) {
        val stream = client.openStream("sync:")
        try {
            val spec = "$remotePath,$permissionsMode".toByteArray(Charsets.UTF_8)
            stream.write(syncCommand("SEND", spec.size))
            stream.write(spec)

            val buffer = ByteArray(MAX_SYNC_DATA)
            while (true) {
                val read = source.read(buffer)
                if (read <= 0) break
                val dataChunk = if (read == buffer.size) buffer else buffer.copyOf(read)
                stream.write(syncCommand("DATA", read))
                stream.write(dataChunk)
            }

            val mtimeSeconds = (System.currentTimeMillis() / 1000L).toInt()
            stream.write(syncCommand("DONE", mtimeSeconds))

            val response = stream.readChunk() ?: throw IOException("ADB sync returned no status")
            if (response.size >= 4) {
                val tag = response.copyOfRange(0, 4).toString(Charsets.US_ASCII)
                if (tag == "FAIL") {
                    val msg = if (response.size > 8) {
                        response.copyOfRange(8, response.size).toString(Charsets.UTF_8)
                    } else {
                        "Unknown sync failure"
                    }
                    throw IOException("ADB sync SEND failed: $msg")
                }
            }
            stream.write(syncCommand("QUIT", 0))
        } finally {
            stream.closeAsync()
        }
    }

    private fun syncCommand(id: String, arg: Int): ByteArray {
        val idBytes = id.toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(idBytes, 0, 4)
            .putInt(arg)
            .array()
    }
}
