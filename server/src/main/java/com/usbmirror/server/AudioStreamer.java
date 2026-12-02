package com.usbmirror.server;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AudioStreamer {
    public static final int STREAM_MAGIC = 0x55534241; // "USBA"
    private static final int SAMPLE_RATE = 48_000;
    private static final int CHANNEL_COUNT = 2;
    private static final int BIT_RATE = 128_000;

    private final AtomicBoolean running;

    public AudioStreamer(AtomicBoolean running) {
        this.running = running;
    }

    @SuppressLint("MissingPermission")
    public void stream(DataOutputStream rawOut) {
        StreamWriter writer = new StreamWriter(rawOut);
        if (Build.VERSION.SDK_INT < 30) {
            sendUnavailable(writer);
            return;
        }

        int minBufSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBufSize <= 0) {
            sendUnavailable(writer);
            return;
        }

        AudioRecord recorder = null;
        MediaCodec encoder = null;
        try {
            int bufferSize = Math.max(minBufSize * 2, 16_384);
            recorder = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(
                            new AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(SAMPLE_RATE)
                                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                    .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .build();

            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                sendUnavailable(writer);
                return;
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    SAMPLE_RATE,
                    CHANNEL_COUNT
            );
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            recorder.startRecording();

            writer.writeHeader(STREAM_MAGIC, SAMPLE_RATE, CHANNEL_COUNT);

            byte[] pcmBuf = new byte[4096];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long startNs = System.nanoTime();

            while (running.get()) {
                int read = recorder.read(pcmBuf, 0, pcmBuf.length);
                if (read > 0) {
                    int inIndex = encoder.dequeueInputBuffer(10_000L);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = encoder.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            inBuf.clear();
                            int toCopy = Math.min(read, inBuf.remaining());
                            inBuf.put(pcmBuf, 0, toCopy);
                            long ptsUs = (System.nanoTime() - startNs) / 1000L;
                            encoder.queueInputBuffer(inIndex, 0, toCopy, ptsUs, 0);
                        }
                    }
                }

                while (running.get()) {
                    int outIndex = encoder.dequeueOutputBuffer(info, 0L);
                    if (outIndex < 0) {
                        break;
                    }
                    ByteBuffer outBuf = encoder.getOutputBuffer(outIndex);
                    if (outBuf != null && info.size > 0) {
                        int flags = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                ? StreamWriter.FLAG_CONFIG
                                : 0;
                        writer.writePacket(flags, info.presentationTimeUs, outBuf, info.offset, info.size);
                    }
                    encoder.releaseOutputBuffer(outIndex, false);
                }
            }
        } catch (Throwable t) {
            try {
                sendUnavailable(writer);
            } catch (Throwable ignored) {
            }
        } finally {
            if (recorder != null) {
                try {
                    recorder.stop();
                } catch (Throwable ignored) {
                }
                try {
                    recorder.release();
                } catch (Throwable ignored) {
                }
            }
            if (encoder != null) {
                try {
                    encoder.stop();
                } catch (Throwable ignored) {
                }
                try {
                    encoder.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void sendUnavailable(StreamWriter writer) {
        try {
            writer.writeHeader(STREAM_MAGIC, 0, 0);
        } catch (IOException ignored) {
        }
    }
}
