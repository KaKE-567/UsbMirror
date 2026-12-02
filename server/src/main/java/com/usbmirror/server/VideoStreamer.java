package com.usbmirror.server;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VideoStreamer {
    public static final int STREAM_MAGIC = 0x5553424D; // "USBM"

    private final int maxSize;
    private final int bitRate;
    private final int maxFps;
    private final String mimeType;
    private final AtomicBoolean running;

    public VideoStreamer(int maxSize, int bitRate, int maxFps, String mimeType, AtomicBoolean running) {
        this.maxSize = maxSize;
        this.bitRate = bitRate;
        this.maxFps = maxFps;
        this.mimeType = mimeType;
        this.running = running;
    }

    public void stream(DataOutputStream rawOut) throws Exception {
        StreamWriter writer = new StreamWriter(rawOut);
        DisplayHelper.DisplaySize displaySize = DisplayHelper.getDisplaySize();
        int[] videoSize = DisplayHelper.computeTargetSize(displaySize.width, displaySize.height, maxSize);
        writer.writeHeader(STREAM_MAGIC, videoSize[0], videoSize[1]);

        while (running.get()) {
            displaySize = DisplayHelper.getDisplaySize();
            videoSize = DisplayHelper.computeTargetSize(displaySize.width, displaySize.height, maxSize);
            int curW = videoSize[0];
            int curH = videoSize[1];
            int curSrcW = displaySize.width;
            int curSrcH = displaySize.height;

            MediaCodec codec = createVideoEncoder(curW, curH, displaySize.refreshRate);
            Surface inputSurface = codec.createInputSurface();
            DisplayHelper.MirrorHandle mirrorHandle =
                    DisplayHelper.createMirrorDisplay(displaySize, curW, curH, inputSurface);

            try {
                codec.start();
                int loggedFps = maxFps > 0 ? maxFps : displaySize.refreshRate;
                int loggedBitRate = bitRate > 0 ? bitRate : computeNativeBitRate(curW, curH, loggedFps);
                System.err.println(
                        "VideoStreamer: started " + curW + "x" + curH
                                + " fps=" + loggedFps
                                + " bitrate=" + (loggedBitRate / 1_000_000) + "Mbps"
                                + " codec=" + codec.getName()
                );
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long lastOrientationCheckMs = System.currentTimeMillis();
                long lastPacketSentMs = lastOrientationCheckMs;

                while (running.get()) {
                    int outIndex = codec.dequeueOutputBuffer(info, 25_000L);
                    long now = System.currentTimeMillis();
                    if (outIndex >= 0) {
                        while (outIndex >= 0 && running.get()) {
                            ByteBuffer buf = codec.getOutputBuffer(outIndex);
                            if (buf != null && info.size > 0) {
                                int flags = 0;
                                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    flags |= StreamWriter.FLAG_CONFIG;
                                }
                                if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                                    flags |= StreamWriter.FLAG_KEY_FRAME;
                                }
                                writer.writePacket(flags, info.presentationTimeUs, buf, info.offset, info.size);
                                lastPacketSentMs = System.currentTimeMillis();
                            }
                            codec.releaseOutputBuffer(outIndex, false);
                            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outIndex = -1;
                                running.set(false);
                                break;
                            }
                            outIndex = codec.dequeueOutputBuffer(info, 0L);
                        }
                        if (!running.get()) {
                            break;
                        }
                    } else if (now - lastPacketSentMs >= 1_500L) {
                        writer.writeKeepalive();
                        lastPacketSentMs = now;
                    }

                    if (now - lastOrientationCheckMs >= 500L) {
                        lastOrientationCheckMs = now;
                        DisplayHelper.DisplaySize latest = DisplayHelper.getDisplaySize();
                        if (latest.width != curSrcW || latest.height != curSrcH) {
                            int[] nextSize = DisplayHelper.computeTargetSize(latest.width, latest.height, maxSize);
                            writer.writeResolutionChange(nextSize[0], nextSize[1]);
                            lastPacketSentMs = now;
                            break;
                        }
                    }
                }
            } catch (IOException e) {
                running.set(false);
                throw e;
            } finally {
                try {
                    mirrorHandle.close();
                } catch (Throwable ignored) {
                }
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
                try {
                    inputSurface.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private MediaCodec createVideoEncoder(int width, int height, int displayRefreshRate) throws IOException {
        int effectiveFps = maxFps > 0 ? maxFps : Math.max(30, displayRefreshRate);
        int effectiveBitRate = bitRate > 0 ? bitRate : computeNativeBitRate(width, height, effectiveFps);

        MediaCodec codec = MediaCodec.createEncoderByType(mimeType);
        MediaFormat format = buildBaseVideoFormat(width, height, effectiveBitRate, effectiveFps, true);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            System.err.println("VideoStreamer: primary encoder config failed (" + e.getMessage() + "), trying fallback");
            codec.release();
            codec = MediaCodec.createEncoderByType(mimeType);
            int fallbackFps = Math.min(effectiveFps, 60);
            MediaFormat fallback = buildBaseVideoFormat(width, height, effectiveBitRate, fallbackFps, false);
            try {
                codec.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception e2) {
                System.err.println("VideoStreamer: repeat-frame fallback failed (" + e2.getMessage() + "), trying bare format");
                codec.release();
                codec = MediaCodec.createEncoderByType(mimeType);
                MediaFormat minimal = MediaFormat.createVideoFormat(mimeType, width, height);
                minimal.setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitRate);
                minimal.setInteger(MediaFormat.KEY_FRAME_RATE, fallbackFps);
                minimal.setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                );
                minimal.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                codec.configure(minimal, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
        }
        return codec;
    }

    private MediaFormat buildBaseVideoFormat(int width, int height, int effectiveBitRate, int effectiveFps, boolean lowLatency) {
        MediaFormat format = MediaFormat.createVideoFormat(mimeType, width, height);
        format.setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, effectiveFps);
        format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        );
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
        if (lowLatency) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                } catch (Throwable ignored) {
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                } catch (Throwable ignored) {
                }
            }
            try {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            } catch (Throwable ignored) {
            }
            try {
                format.setInteger(MediaFormat.KEY_LATENCY, 0);
            } catch (Throwable ignored) {
            }
        }
        return format;
    }

    private static int computeNativeBitRate(int width, int height, int fps) {
        long pixelsPerSec = (long) width * height * fps;
        if (pixelsPerSec >= 1080L * 2200L * 90L) {
            return 20_000_000;
        }
        if (pixelsPerSec >= 1080L * 1920L * 50L) {
            return 16_000_000;
        }
        if (pixelsPerSec >= 720L * 1280L * 50L) {
            return 10_000_000;
        }
        return 8_000_000;
    }
}
