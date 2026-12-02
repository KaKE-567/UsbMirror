package com.usbmirror.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * Decodes AAC audio packets from the mirrored device and plays them with low-latency [AudioTrack].
 */
class AudioStreamPlayer(
    private val onStatusChanged: (AudioStatus) -> Unit,
) {
    enum class AudioStatus {
        CONNECTING,
        ACTIVE,
        MUTED,
        UNAVAILABLE,
    }

    @Volatile
    private var muted: Boolean = false

    @Volatile
    private var audioTrack: AudioTrack? = null

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        audioTrack?.setVolume(if (isMuted) 0f else 1f)
        if (audioTrack != null) {
            onStatusChanged(if (isMuted) AudioStatus.MUTED else AudioStatus.ACTIVE)
        }
    }

    fun run(rawStream: InputStream) {
        onStatusChanged(AudioStatus.CONNECTING)
        val input = DataInputStream(BufferedInputStream(rawStream, 8 * 1024))
        val header = StreamProtocol.readHeader(input, StreamProtocol.AUDIO_MAGIC)
        val sampleRate = header.arg1
        val channelCount = header.arg2

        if (sampleRate <= 0 || channelCount <= 0) {
            onStatusChanged(AudioStatus.UNAVAILABLE)
            return
        }

        // Wait for the initial packet (usually AAC AudioSpecificConfig) before configuring MediaCodec
        val firstPacket = try {
            StreamProtocol.readPacket(input)
        } catch (_: EOFException) {
            onStatusChanged(AudioStatus.UNAVAILABLE)
            return
        }

        val csd0 = if (firstPacket.isConfig && firstPacket.payload.isNotEmpty()) {
            firstPacket.payload
        } else {
            buildAacLcConfig(sampleRate, channelCount)
        }

        val channelOut = if (channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelOut,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4_096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        audioTrack = track
        track.setVolume(if (muted) 0f else 1f)
        track.play()
        onStatusChanged(if (muted) AudioStatus.MUTED else AudioStatus.ACTIVE)

        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            channelCount,
        ).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
        }
        decoder.configure(format, null, null, 0)
        decoder.start()

        val info = MediaCodec.BufferInfo()
        try {
            var pendingFirst: StreamPacket? = if (!firstPacket.isConfig) firstPacket else null
            while (true) {
                val packet = pendingFirst?.also { pendingFirst = null } ?: try {
                    StreamProtocol.readPacket(input)
                } catch (_: EOFException) {
                    break
                }
                if (packet.isKeepalive || packet.payload.isEmpty()) continue

                val inIndex = decoder.dequeueInputBuffer(15_000L)
                if (inIndex >= 0) {
                    val inBuf = decoder.getInputBuffer(inIndex)
                    if (inBuf != null) {
                        inBuf.clear()
                        val toPut = minOf(packet.payload.size, inBuf.remaining())
                        inBuf.put(packet.payload, 0, toPut)
                        val flags = if (packet.isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                        decoder.queueInputBuffer(inIndex, 0, toPut, packet.ptsUs, flags)
                    }
                }

                while (true) {
                    val outIndex = decoder.dequeueOutputBuffer(info, 0L)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (outIndex < 0) break
                    val outBuf = decoder.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val pcm = ByteArray(info.size)
                        outBuf.get(pcm)
                        track.write(pcm, 0, pcm.size)
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                }
            }
        } finally {
            audioTrack = null
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    companion object {
        private val AAC_SAMPLE_RATES = intArrayOf(
            96_000, 88_200, 64_000, 48_000, 44_100, 32_000,
            24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350,
        )

        /**
         * Builds the 2-byte ISO 14496-3 AudioSpecificConfig for AAC-LC (objectType = 2).
         */
        fun buildAacLcConfig(sampleRate: Int, channelCount: Int): ByteArray {
            val freqIdx = AAC_SAMPLE_RATES.indexOf(sampleRate).let { if (it >= 0) it else 3 }
            val ch = channelCount.coerceIn(1, 7)
            val word = (2 shl 11) or (freqIdx shl 7) or (ch shl 3)
            return byteArrayOf(
                ((word shr 8) and 0xFF).toByte(),
                (word and 0xFF).toByte(),
            )
        }
    }
}
