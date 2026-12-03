package com.usbmirror.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Decodes framed H.264/HEVC video packets directly onto a hardware-accelerated [Surface].
 */
class VideoStreamDecoder(
    private val mimeType: String,
    private val surface: Surface,
    private val onResolutionChanged: (width: Int, height: Int) -> Unit,
    private val onFpsUpdated: (fps: Int) -> Unit,
    private val onFirstFrameDecoded: () -> Unit = {},
) {
    fun run(rawStream: InputStream) {
        val input = DataInputStream(BufferedInputStream(rawStream, 16 * 1024))
        val header = StreamProtocol.readHeader(input, StreamProtocol.VIDEO_MAGIC)
        var currentWidth = header.arg1
        var currentHeight = header.arg2
        Log.d(TAG, "Video stream started: ${currentWidth}x${currentHeight} ($mimeType)")
        onResolutionChanged(currentWidth, currentHeight)

        val codecRef = AtomicReference(createAndStartDecoder(currentWidth, currentHeight))
        var configuredWithCsd = false
        val ptsNormalizer = PtsNormalizer()
        val running = AtomicBoolean(true)
        val reconfiguring = AtomicBoolean(false)
        val fatalDrainError = AtomicReference<Throwable?>(null)
        val rxPackets = AtomicInteger(0)
        val rxBytes = AtomicLong(0L)

        val drainThread = Thread({
            val info = MediaCodec.BufferInfo()
            var frameCount = 0
            var windowCount = 0
            var notifiedFirstFrame = false
            var windowStartMs = System.currentTimeMillis()
            while (running.get()) {
                val activeCodec = codecRef.get()
                if (activeCodec == null || reconfiguring.get()) {
                    Thread.sleep(5L)
                    continue
                }
                try {
                    var outIndex = activeCodec.dequeueOutputBuffer(info, 10_000L)
                    if (outIndex >= 0) {
                        // Drop any queued intermediate frames so the Surface always displays the newest frame
                        while (running.get()) {
                            val nextIndex = activeCodec.dequeueOutputBuffer(info, 0L)
                            if (nextIndex >= 0) {
                                activeCodec.releaseOutputBuffer(outIndex, false)
                                outIndex = nextIndex
                            } else {
                                break
                            }
                        }
                        activeCodec.releaseOutputBuffer(outIndex, true)
                        frameCount++
                        if (!notifiedFirstFrame) {
                            notifiedFirstFrame = true
                            onFirstFrameDecoded()
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - windowStartMs >= 1000L) {
                        onFpsUpdated(frameCount)
                        windowCount++
                        if (windowCount % 2 == 0) {
                            val pkts = rxPackets.getAndSet(0)
                            val kb = rxBytes.getAndSet(0L) / 1024L
                            Log.d(TAG, "Video stats: fps=$frameCount rxPkts=$pkts rxKB=$kb")
                        }
                        frameCount = 0
                        windowStartMs = now
                    }
                } catch (e: IllegalStateException) {
                    if (reconfiguring.get() || !running.get() || activeCodec !== codecRef.get()) {
                        Thread.sleep(5L)
                    } else {
                        Log.e(TAG, "Video decoder drain failed", e)
                        fatalDrainError.compareAndSet(null, e)
                        running.set(false)
                        break
                    }
                } catch (t: Throwable) {
                    if (running.get()) {
                        Log.e(TAG, "Video decoder drain error", t)
                        fatalDrainError.compareAndSet(null, t)
                        running.set(false)
                    }
                    break
                }
            }
        }, "video-drain").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }

        try {
            while (running.get()) {
                val packet = try {
                    StreamProtocol.readPacket(input)
                } catch (_: EOFException) {
                    break
                }

                fatalDrainError.get()?.let { err ->
                    throw IOException("Video decoder failed: ${err.message}", err)
                }

                rxPackets.incrementAndGet()
                rxBytes.addAndGet(packet.payload.size.toLong())

                if (packet.isKeepalive) {
                    continue
                }

                if (packet.isResolutionChange) {
                    val newSize = packet.parseResolution()
                    if (newSize != null) {
                        currentWidth = newSize.first
                        currentHeight = newSize.second
                        Log.d(TAG, "Video resolution changed: ${currentWidth}x${currentHeight}")
                        onResolutionChanged(currentWidth, currentHeight)
                        reconfiguring.set(true)
                        try {
                            val old = codecRef.getAndSet(null)
                            releaseCodecSafely(old)
                            configuredWithCsd = false
                            ptsNormalizer.reset()
                            codecRef.set(createAndStartDecoder(currentWidth, currentHeight))
                        } finally {
                            reconfiguring.set(false)
                        }
                    }
                    continue
                }

                val activeCodec = codecRef.get() ?: continue
                if (!shouldProcessVideoPacket(configuredWithCsd, packet)) {
                    continue
                }
                if (packet.isConfig || packet.isKeyFrame) {
                    configuredWithCsd = true
                }

                val normalizedPtsUs = ptsNormalizer.normalize(packet.ptsUs, packet.isConfig)
                queuePacketFully(activeCodec, packet, normalizedPtsUs, running, fatalDrainError)
            }
        } finally {
            running.set(false)
            drainThread.join(300L)
            releaseCodecSafely(codecRef.getAndSet(null))
        }
    }

    private fun queuePacketFully(
        codec: MediaCodec,
        packet: StreamPacket,
        ptsUs: Long,
        running: AtomicBoolean,
        fatalDrainError: AtomicReference<Throwable?>,
    ) {
        val baseFlags = if (packet.isConfig) {
            MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        } else if (packet.isKeyFrame) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }

        var offset = 0
        val total = packet.payload.size
        while (running.get() && (offset < total || total == 0)) {
            fatalDrainError.get()?.let { err ->
                throw IOException("Video decoder failed: ${err.message}", err)
            }
            val inIndex = codec.dequeueInputBuffer(20_000L)
            if (inIndex < 0) continue

            val buf = codec.getInputBuffer(inIndex) ?: continue
            buf.clear()
            val remaining = buf.remaining()
            val toPut = minOf(total - offset, remaining)
            if (toPut > 0) {
                buf.put(packet.payload, offset, toPut)
            }
            val flags = if (offset == 0) baseFlags else 0
            codec.queueInputBuffer(inIndex, 0, toPut, ptsUs, flags)
            offset += toPut
            if (total == 0) break
        }
    }

    internal class PtsNormalizer(
        private val hostClockUs: () -> Long = { System.nanoTime() / 1000L },
    ) {
        private var hasOffset = false
        private var offsetUs = 0L
        private var lastPtsUs = 0L

        fun reset() {
            hasOffset = false
            offsetUs = 0L
            lastPtsUs = 0L
        }

        fun normalize(targetPtsUs: Long, isConfig: Boolean): Long {
            if (isConfig) return 0L
            val nowUs = hostClockUs().coerceAtLeast(0L)
            if (!hasOffset) {
                offsetUs = nowUs - targetPtsUs
                hasOffset = true
            }
            var candidate = targetPtsUs + offsetUs
            if (candidate > nowUs || kotlin.math.abs(candidate - nowUs) > MAX_DRIFT_US) {
                offsetUs = nowUs - targetPtsUs
                candidate = nowUs
            }
            val monotonic = maxOf(candidate.coerceAtLeast(0L), lastPtsUs)
            lastPtsUs = monotonic
            return monotonic
        }

        companion object {
            private const val MAX_DRIFT_US = 1_000_000L
        }
    }

    private fun createAndStartDecoder(width: Int, height: Int): MediaCodec {
        if (!surface.isValid) {
            throw IOException("Display surface is invalid before configuring $mimeType decoder (${width}x$height)")
        }

        val fullLowLatency = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(2 * 1024 * 1024, width * height))
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            runCatching { setInteger(MediaFormat.KEY_OPERATING_RATE, 240) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
        }
        val basicLowLatency = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(2 * 1024 * 1024, width * height))
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
        }
        val maxInputOnly = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(2 * 1024 * 1024, width * height))
        }
        val minimal = MediaFormat.createVideoFormat(mimeType, width, height)

        val hwFormats = listOf(fullLowLatency, basicLowLatency, maxInputOnly, minimal)
        val swFormats = listOf(maxInputOnly, minimal)

        val codecCandidates = buildDecoderCandidates(mimeType, width, height)
        var lastError: Throwable? = null

        for ((codecName, isSoftware) in codecCandidates) {
            val formats = if (isSoftware) swFormats else hwFormats
            for ((fmtIdx, format) in formats.withIndex()) {
                val decoder = try {
                    if (codecName == null) {
                        MediaCodec.createDecoderByType(mimeType)
                    } else {
                        MediaCodec.createByCodecName(codecName)
                    }
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "Failed to instantiate decoder ${codecName ?: "default"}: ${describeError(t)}")
                    break
                }
                try {
                    decoder.configure(format, surface, null, 0)
                    decoder.start()
                    if (fmtIdx > 0 || isSoftware || codecName != null) {
                        Log.i(
                            TAG,
                            "Started decoder ${codecName ?: "default"} (sw=$isSoftware, profile=#$fmtIdx) for ${width}x$height",
                        )
                    }
                    return decoder
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(
                        TAG,
                        "Decoder ${codecName ?: "default"} profile #$fmtIdx failed (${width}x$height): ${describeError(t)}",
                    )
                    releaseCodecSafely(decoder)
                }
            }
        }

        throw IOException(
            "Failed to start $mimeType decoder (${width}x$height): ${describeError(lastError)}",
            lastError,
        )
    }

    private fun buildDecoderCandidates(
        mimeType: String,
        width: Int,
        height: Int,
    ): List<Pair<String?, Boolean>> {
        val hwSupported = mutableListOf<Pair<String?, Boolean>>()
        val hwFallback = mutableListOf<Pair<String?, Boolean>>()
        val swDecoders = mutableListOf<Pair<String?, Boolean>>()

        runCatching {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in infos) {
                if (info.isEncoder || !info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) {
                    continue
                }
                val isSw = isSoftwareCodec(info)
                val supported = runCatching {
                    info.getCapabilitiesForType(mimeType)?.videoCapabilities?.isSizeSupported(width, height) == true
                }.getOrDefault(false)
                val entry = info.name to isSw
                when {
                    isSw -> swDecoders.add(entry)
                    supported -> hwSupported.add(entry)
                    else -> hwFallback.add(entry)
                }
            }
        }

        val ordered = mutableListOf<Pair<String?, Boolean>>()
        ordered.addAll(hwSupported)
        if (hwSupported.isEmpty()) {
            ordered.add(null to false)
        }
        ordered.addAll(hwFallback)
        ordered.addAll(swDecoders)
        return ordered.distinctBy { it.first }
    }

    private fun releaseCodecSafely(decoder: MediaCodec?) {
        if (decoder == null) return
        runCatching { decoder.stop() }
        runCatching { decoder.release() }
    }

    companion object {
        private const val TAG = "UsbMirror"

        internal fun shouldProcessVideoPacket(
            configuredWithCsd: Boolean,
            packet: StreamPacket,
        ): Boolean = configuredWithCsd || packet.isConfig || packet.isKeyFrame

        internal fun isSoftwareCodecName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                ".sw." in lower
        }

        private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (info.isSoftwareOnly) return true
            }
            return isSoftwareCodecName(info.name)
        }

        internal fun alignDown16(value: Int): Int = (value and 15.inv()).coerceAtLeast(720)

        /**
         * Returns the highest safe portrait dimension supported by hardware decoders for [mimeType]
         * if a common 1080x2400 native portrait phone exceeds hardware bounds; returns null when
         * hardware decoders already report support for 1080x2400.
         */
        fun maxHardwareSupportedPortraitSize(mimeType: String): Int? = runCatching {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            var bestCap = 0
            for (info in infos) {
                if (info.isEncoder || isSoftwareCodec(info)) continue
                if (!info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) continue
                val videoCaps = info.getCapabilitiesForType(mimeType)?.videoCapabilities ?: continue
                if (videoCaps.isSizeSupported(1080, 2400)) {
                    return@runCatching null
                }
                val upperH = videoCaps.supportedHeights.upper
                if (upperH > bestCap) {
                    bestCap = upperH
                }
            }
            if (bestCap in 720 until 2400) alignDown16(bestCap) else null
        }.getOrNull()

        internal fun describeError(t: Throwable?): String {
            if (t == null) return "unknown error"
            if (t is MediaCodec.CodecException) {
                val diag = t.diagnosticInfo
                val msg = t.message?.takeIf { it.isNotBlank() }
                return listOfNotNull(msg, diag.takeIf { it.isNotBlank() }).joinToString(" | ")
                    .ifEmpty { "CodecException(errorCode=${t.errorCode})" }
            }
            return t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
    }
}
