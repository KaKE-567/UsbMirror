package com.usbmirror.server;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AudioStreamer {
    public static final int STREAM_MAGIC = 0x55534241; // "USBA"
    private static final int SAMPLE_RATE = 48_000;
    private static final int CHANNEL_COUNT = 2;
    private static final int BIT_RATE = 128_000;

    private final AtomicBoolean running;
    private final boolean audioDup;

    public AudioStreamer(AtomicBoolean running) {
        this(running, true);
    }

    public AudioStreamer(AtomicBoolean running, boolean audioDup) {
        this.running = running;
        this.audioDup = audioDup;
    }

    @SuppressLint({"MissingPermission", "NewApi"})
    public void stream(DataOutputStream rawOut) {
        StreamWriter writer = new StreamWriter(rawOut);
        if (Build.VERSION.SDK_INT < 30) {
            System.err.println("AudioStreamer: target SDK < 30, skipping audio");
            sendUnavailable(writer);
            return;
        }

        int minBufSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBufSize <= 0) {
            System.err.println("AudioStreamer: invalid minBufSize=" + minBufSize);
            sendUnavailable(writer);
            return;
        }

        AudioRecord recorder = null;
        MediaCodec encoder = null;
        boolean headerSent = false;
        try {
            int bufferSize = Math.max(minBufSize, 4_096);
            recorder = createAudioRecord(bufferSize);
            if (recorder == null || recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                System.err.println("AudioStreamer: AudioRecord failed to initialize");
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
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(bufferSize, 4_096));
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            recorder.startRecording();

            writer.writeHeader(STREAM_MAGIC, SAMPLE_RATE, CHANNEL_COUNT);
            headerSent = true;

            byte[] pcmBuf = new byte[2_048];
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
                } else if (read < 0) {
                    System.err.println("AudioStreamer: AudioRecord.read returned " + read);
                    break;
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
            System.err.println("AudioStreamer error: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            t.printStackTrace(System.err);
            if (!headerSent) {
                sendUnavailable(writer);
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

    @SuppressLint({"MissingPermission", "NewApi"})
    private AudioRecord createAudioRecord(int bufferSize) {
        AudioFormat audioFormat = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();

        // Android 13+ (API 33+): AudioPolicy loopback+render keeps audio playing on the target device too
        if (audioDup && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            AudioRecord dupRecorder = createPlaybackCaptureAudioRecord(audioFormat);
            if (dupRecorder != null) {
                return dupRecorder;
            }
        }

        // Fallback / non-dup mode: REMOTE_SUBMIX captures system audio cleanly on Android 11+ (mutes target speaker)
        try {
            AudioRecord.Builder builder = new AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    Method setContext = AudioRecord.Builder.class.getMethod("setContext", Context.class);
                    setContext.invoke(builder, FakeContext.get());
                } catch (Throwable t) {
                    System.err.println("AudioStreamer: AudioRecord.Builder.setContext failed: " + t.getMessage());
                    t.printStackTrace(System.err);
                }
            }

            try {
                AudioAttributes.Builder attrBuilder = new AudioAttributes.Builder();
                Method setPreset = AudioAttributes.Builder.class
                        .getMethod("setInternalCapturePreset", int.class);
                setPreset.invoke(attrBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX);
                Method setAttrs = AudioRecord.Builder.class
                        .getMethod("setAudioAttributes", AudioAttributes.class);
                setAttrs.invoke(builder, attrBuilder.build());
            } catch (Throwable t) {
                builder.setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX);
            }

            AudioRecord rec = builder.build();
            if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                System.err.println("AudioStreamer: Builder AudioRecord initialized");
                return rec;
            }
            rec.release();
        } catch (Throwable t) {
            System.err.println("AudioStreamer Builder attempt failed: " + t.getMessage());
            t.printStackTrace(System.err);
        }

        // Fallback: direct AudioRecord constructor with REMOTE_SUBMIX
        try {
            AudioRecord rec = new AudioRecord(
                    MediaRecorder.AudioSource.REMOTE_SUBMIX,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
            );
            if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                System.err.println("AudioStreamer: fallback AudioRecord initialized");
                return rec;
            }
            rec.release();
        } catch (Throwable t) {
            System.err.println("AudioStreamer fallback constructor failed: " + t.getMessage());
            t.printStackTrace(System.err);
        }
        return null;
    }

    @SuppressLint({"MissingPermission", "NewApi", "PrivateApi"})
    private AudioRecord createPlaybackCaptureAudioRecord(AudioFormat audioFormat) {
        try {
            Class<?> audioMixingRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> audioMixingRuleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBuilder = audioMixingRuleBuilderClass.getConstructor().newInstance();

            int mixRolePlayers = audioMixingRuleClass.getField("MIX_ROLE_PLAYERS").getInt(null);
            audioMixingRuleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, mixRolePlayers);

            int[] usages = {
                    AudioAttributes.USAGE_ALARM,
                    AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                    AudioAttributes.USAGE_ASSISTANT,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_NOTIFICATION,
                    AudioAttributes.USAGE_NOTIFICATION_EVENT,
                    AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                    AudioAttributes.USAGE_UNKNOWN,
                    AudioAttributes.USAGE_VOICE_COMMUNICATION,
                    AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            };

            int ruleMatchUsage = audioMixingRuleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
            Method addMixRule = audioMixingRuleBuilderClass.getMethod("addMixRule", int.class, Object.class);
            for (int usage : usages) {
                AudioAttributes attrs = new AudioAttributes.Builder().setUsage(usage).build();
                addMixRule.invoke(ruleBuilder, ruleMatchUsage, attrs);
            }

            audioMixingRuleBuilderClass
                    .getMethod("voiceCommunicationCaptureAllowed", boolean.class)
                    .invoke(ruleBuilder, true);
            Object mixingRule = audioMixingRuleBuilderClass.getMethod("build").invoke(ruleBuilder);

            Class<?> audioMixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> audioMixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Object mixBuilder = audioMixBuilderClass.getConstructor(audioMixingRuleClass).newInstance(mixingRule);
            mixBuilder.getClass().getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, audioFormat);
            int routeFlags = audioMixClass.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null);
            mixBuilder.getClass().getMethod("setRouteFlags", int.class).invoke(mixBuilder, routeFlags);
            Object audioMix = audioMixBuilderClass.getMethod("build").invoke(mixBuilder);

            Class<?> audioPolicyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> audioPolicyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object policyBuilder = audioPolicyBuilderClass.getConstructor(Context.class).newInstance(FakeContext.get());
            audioPolicyBuilderClass.getMethod("addMix", audioMixClass).invoke(policyBuilder, audioMix);
            Object audioPolicy = audioPolicyBuilderClass.getMethod("build").invoke(policyBuilder);

            Method registerStatic = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", audioPolicyClass);
            registerStatic.setAccessible(true);
            int result = (int) registerStatic.invoke(null, audioPolicy);
            if (result != 0) {
                System.err.println("AudioStreamer: registerAudioPolicyStatic returned " + result + ", falling back to REMOTE_SUBMIX");
                return null;
            }

            Method createSink = audioPolicyClass.getMethod("createAudioRecordSink", audioMixClass);
            AudioRecord rec = (AudioRecord) createSink.invoke(audioPolicy, audioMix);
            if (rec != null && rec.getState() == AudioRecord.STATE_INITIALIZED) {
                System.err.println("AudioStreamer: Dual playback AudioPolicy initialized");
                return rec;
            }
            if (rec != null) {
                rec.release();
            }
        } catch (Throwable t) {
            System.err.println("AudioStreamer: Dual playback init failed (" + t.getMessage() + "), falling back to REMOTE_SUBMIX");
            t.printStackTrace(System.err);
        }
        return null;
    }

    private void sendUnavailable(StreamWriter writer) {
        try {
            writer.writeHeader(STREAM_MAGIC, 0, 0);
        } catch (IOException ignored) {
        }
    }
}
