package com.usbmirror.stream

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Decodes framed H.264/HEVC video packets directly onto a hardware-accelerated [Surface].
 */
class VideoStreamDecoder(
    private val mimeType: String,
    private val surface: Surface,
    private val onResolutionChanged: (width: Int, height: Int) -> Unit,
    private val onFpsUpdated: (fps: Int) -> Unit,
) {
    fun run(rawStream: InputStream) {
        val input = DataInputStream(BufferedInputStream(rawStream, 64 * 1024))
        val header = StreamProtocol.readHeader(input, StreamProtocol.VIDEO_MAGIC)
        var currentWidth = header.arg1
        var currentHeight = header.arg2
        onResolutionChanged(currentWidth, currentHeight)

        val codecRef = AtomicReference(createAndStartDecoder(currentWidth, currentHeight))
        var configuredWithCsd = false
        val running = AtomicBoolean(true)

        val drainThread = Thread({
            val info = MediaCodec.BufferInfo()
            var frameCount = 0
            var windowStartMs = System.currentTimeMillis()
            while (running.get()) {
                val activeCodec = codecRef.get()
                if (activeCodec == null) {
                    Thread.sleep(5L)
                    continue
                }
                try {
                    val outIndex = activeCodec.dequeueOutputBuffer(info, 10_000L)
                    if (outIndex >= 0) {
                        activeCodec.releaseOutputBuffer(outIndex, true)
                        frameCount++
                        val now = System.currentTimeMillis()
                        if (now - windowStartMs >= 1000L) {
                            onFpsUpdated(frameCount)
                            frameCount = 0
                            windowStartMs = now
                        }
                    }
                } catch (_: IllegalStateException) {
                    // Codec is being reconfigured for rotation change
                    Thread.sleep(5L)
                } catch (_: Throwable) {
                    break
                }
            }
        }, "video-drain")
        drainThread.isDaemon = true
        drainThread.start()

        try {
            while (running.get()) {
                val packet = try {
                    StreamProtocol.readPacket(input)
                } catch (_: EOFException) {
                    break
                }

                if (packet.isResolutionChange) {
                    val newSize = packet.parseResolution()
                    if (newSize != null) {
                        currentWidth = newSize.first
                        currentHeight = newSize.second
                        onResolutionChanged(currentWidth, currentHeight)
                        val old = codecRef.getAndSet(null)
                        releaseCodecSafely(old)
                        configuredWithCsd = false
                        codecRef.set(createAndStartDecoder(currentWidth, currentHeight))
                    }
                    continue
                }

                val activeCodec = codecRef.get() ?: continue
                if (!configuredWithCsd && !packet.isConfig && !packet.isKeyFrame) {
                    continue
                }
                if (packet.isConfig) {
                    configuredWithCsd = true
                }

                val inIndex = activeCodec.dequeueInputBuffer(50_000L)
                if (inIndex >= 0) {
                    val buf = activeCodec.getInputBuffer(inIndex)
                    if (buf != null) {
                        buf.clear()
                        val toPut = minOf(packet.payload.size, buf.remaining())
                        buf.put(packet.payload, 0, toPut)
                        val flags = if (packet.isConfig) {
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        } else if (packet.isKeyFrame) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        activeCodec.queueInputBuffer(inIndex, 0, toPut, packet.ptsUs, flags)
                    }
                }
            }
        } finally {
            running.set(false)
            drainThread.join(300L)
            releaseCodecSafely(codecRef.getAndSet(null))
        }
    }

    private fun createAndStartDecoder(width: Int, height: Int): MediaCodec {
        val decoder = MediaCodec.createDecoderByType(mimeType)
        val format = MediaFormat.createVideoFormat(mimeType, width, height)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
        }
        decoder.configure(format, surface, null, 0)
        decoder.start()
        return decoder
    }

    private fun releaseCodecSafely(decoder: MediaCodec?) {
        if (decoder == null) return
        runCatching { decoder.stop() }
        runCatching { decoder.release() }
    }
}
