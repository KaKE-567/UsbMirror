package com.usbmirror.server;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

public final class StreamWriter {
    public static final int FLAG_CONFIG = 1;
    public static final int FLAG_KEY_FRAME = 2;
    public static final int FLAG_RESOLUTION_CHANGE = 4;
    public static final int FLAG_KEEPALIVE = 8;

    private final DataOutputStream out;

    public StreamWriter(DataOutputStream out) {
        this.out = out;
    }

    public synchronized void writeHeader(int magic, int arg1, int arg2) throws IOException {
        out.writeInt(magic);
        out.writeInt(arg1);
        out.writeInt(arg2);
        out.flush();
    }

    public synchronized void writePacket(int flags, long ptsUs, ByteBuffer data, int offset, int size) throws IOException {
        out.writeInt(flags);
        out.writeLong(ptsUs);
        out.writeInt(size);
        if (size > 0 && data != null) {
            byte[] buf = new byte[size];
            data.position(offset);
            data.get(buf, 0, size);
            out.write(buf);
        }
        out.flush();
    }

    public synchronized void writeResolutionChange(int width, int height) throws IOException {
        out.writeInt(FLAG_RESOLUTION_CHANGE);
        out.writeLong(0L);
        out.writeInt(8);
        out.writeInt(width);
        out.writeInt(height);
        out.flush();
    }

    public synchronized void writeKeepalive() throws IOException {
        out.writeInt(FLAG_KEEPALIVE);
        out.writeLong(0L);
        out.writeInt(0);
        out.flush();
    }
}
