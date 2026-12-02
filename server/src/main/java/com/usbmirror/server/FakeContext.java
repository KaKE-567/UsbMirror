package com.usbmirror.server;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextParams;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Process;

/**
 * Minimal shell-attributed Context for framework builders (AudioRecord, DisplayManager) inside app_process.
 */
public final class FakeContext extends ContextWrapper {
    public static final String SHELL_PACKAGE = "com.android.shell";
    private static final FakeContext INSTANCE = new FakeContext();

    private FakeContext() {
        super(null);
    }

    public static FakeContext get() {
        return INSTANCE;
    }

    @Override
    public String getPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public Context getBaseContext() {
        return this;
    }

    @Override
    public String getAttributionTag() {
        return null;
    }

    @SuppressLint("NewApi")
    @Override
    public Context createAttributionContext(String attributionTag) {
        return this;
    }

    @SuppressLint("NewApi")
    @Override
    public int getDeviceId() {
        return 0;
    }

    @SuppressLint("NewApi")
    @Override
    public Context createDeviceContext(int deviceId) {
        return this;
    }

    @SuppressLint("NewApi")
    @Override
    public ContextParams getParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new ContextParams.Builder().build();
        }
        return null;
    }

    @SuppressLint("NewApi")
    @Override
    public AttributionSource getAttributionSource() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new AttributionSource.Builder(Process.myUid())
                    .setPackageName(SHELL_PACKAGE)
                    .build();
        }
        return super.getAttributionSource();
    }
}
