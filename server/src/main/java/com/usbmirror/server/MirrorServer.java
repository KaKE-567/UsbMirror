package com.usbmirror.server;

import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MirrorServer {
    public static final String VIDEO_SOCKET_NAME = "usbmirror_video";
    public static final String AUDIO_SOCKET_NAME = "usbmirror_audio";

    private MirrorServer() {}

    public static void main(String[] args) {
        int maxSize = 1920;
        int bitRate = 8_000_000;
        int maxFps = 60;
        String mimeType = "video/avc";
        boolean audioEnabled = true;
        boolean audioDup = true;

        for (String arg : args) {
            if (arg.startsWith("--max-size=")) {
                maxSize = parseInt(arg.substring("--max-size=".length()), maxSize);
            } else if (arg.startsWith("--bit-rate=")) {
                bitRate = parseInt(arg.substring("--bit-rate=".length()), bitRate);
            } else if (arg.startsWith("--max-fps=")) {
                maxFps = parseInt(arg.substring("--max-fps=".length()), maxFps);
            } else if (arg.startsWith("--codec=")) {
                String codec = arg.substring("--codec=".length());
                mimeType = "hevc".equalsIgnoreCase(codec) ? "video/hevc" : "video/avc";
            } else if (arg.startsWith("--audio=")) {
                audioEnabled = Boolean.parseBoolean(arg.substring("--audio=".length()));
            } else if (arg.startsWith("--audio-dup=")) {
                audioDup = Boolean.parseBoolean(arg.substring("--audio-dup=".length()));
            }
        }

        FakeContext.initAppProcess();

        final AtomicBoolean running = new AtomicBoolean(true);
        final int finalMaxSize = maxSize;
        final int finalBitRate = bitRate;
        final int finalMaxFps = maxFps;
        final String finalMime = mimeType;
        final boolean finalAudio = audioEnabled;
        final boolean finalAudioDup = audioDup;

        try (LocalServerSocket videoServer = new LocalServerSocket(VIDEO_SOCKET_NAME);
             LocalServerSocket audioServer = finalAudio ? new LocalServerSocket(AUDIO_SOCKET_NAME) : null) {

            System.out.println("USBMIRROR_READY");
            System.out.flush();

            // Watch stdin so server stops if ADB shell session closes
            Thread stdinWatcher = new Thread(() -> {
                try {
                    while (running.get() && System.in.read() != -1) {
                        // keep alive until EOF
                    }
                } catch (Throwable ignored) {
                } finally {
                    running.set(false);
                    try {
                        videoServer.close();
                    } catch (Throwable ignored) {
                    }
                    if (audioServer != null) {
                        try {
                            audioServer.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }, "stdin-watcher");
            stdinWatcher.setDaemon(true);
            stdinWatcher.start();

            Thread audioThread = null;
            if (audioServer != null) {
                audioThread = new Thread(() -> {
                    try (LocalSocket client = audioServer.accept();
                         DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()))) {
                        new AudioStreamer(running, finalAudioDup).stream(out);
                    } catch (Throwable t) {
                        if (running.get()) {
                            t.printStackTrace(System.err);
                        }
                    }
                }, "audio-streamer");
                audioThread.setDaemon(true);
                audioThread.start();
            }

            try (LocalSocket videoClient = videoServer.accept();
                 DataOutputStream videoOut = new DataOutputStream(new BufferedOutputStream(videoClient.getOutputStream()))) {
                new VideoStreamer(finalMaxSize, finalBitRate, finalMaxFps, finalMime, running).stream(videoOut);
            } finally {
                running.set(false);
                if (audioThread != null) {
                    audioThread.join(1000L);
                }
                System.exit(0);
            }
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
