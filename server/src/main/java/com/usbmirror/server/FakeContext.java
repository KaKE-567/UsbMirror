package com.usbmirror.server;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextParams;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Looper;
import android.os.Process;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Minimal shell-attributed Context & ActivityThread initialization for framework builders
 * (AudioRecord, DisplayManager) inside app_process.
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

    /**
     * Initializes the main Looper and ActivityThread (including mInitialApplication and
     * mBoundApplication) so framework & OEM code calling ActivityThread.currentApplication()
     * or currentOpPackageName() inside app_process receives a valid shell-attributed Context.
     */
    public static void initAppProcess() {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = null;
            try {
                activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null);
            } catch (Throwable ignored) {
            }

            if (activityThread == null) {
                try {
                    Constructor<?> ctor = activityThreadClass.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    activityThread = ctor.newInstance();
                    Field sCurrentField = activityThreadClass.getDeclaredField("sCurrentActivityThread");
                    sCurrentField.setAccessible(true);
                    sCurrentField.set(null, activityThread);
                } catch (Throwable primaryErr) {
                    Method systemMain = activityThreadClass.getMethod("systemMain");
                    activityThread = systemMain.invoke(null);
                }
            }

            if (activityThread == null) {
                return;
            }

            try {
                Field mBoundAppField = activityThreadClass.getDeclaredField("mBoundApplication");
                mBoundAppField.setAccessible(true);
                if (mBoundAppField.get(activityThread) == null) {
                    Class<?> appBindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
                    Constructor<?> bindCtor = appBindDataClass.getDeclaredConstructor();
                    bindCtor.setAccessible(true);
                    Object bindData = bindCtor.newInstance();

                    ApplicationInfo appInfo = new ApplicationInfo();
                    appInfo.packageName = SHELL_PACKAGE;
                    appInfo.processName = SHELL_PACKAGE;
                    appInfo.uid = Process.myUid();

                    Field appInfoField = appBindDataClass.getDeclaredField("appInfo");
                    appInfoField.setAccessible(true);
                    appInfoField.set(bindData, appInfo);
                    try {
                        Field processNameField = appBindDataClass.getDeclaredField("processName");
                        processNameField.setAccessible(true);
                        processNameField.set(bindData, SHELL_PACKAGE);
                    } catch (Throwable ignored) {
                    }
                    mBoundAppField.set(activityThread, bindData);
                }
            } catch (Throwable t) {
                System.err.println("FakeContext: failed to set mBoundApplication: " + t.getMessage());
                t.printStackTrace(System.err);
            }

            try {
                Method getSystemContext = activityThreadClass.getMethod("getSystemContext");
                Object sysCtx = getSystemContext.invoke(activityThread);
                if (sysCtx instanceof Context) {
                    INSTANCE.attachBaseContextIfUnset((Context) sysCtx);
                }
            } catch (Throwable ignored) {
            }

            try {
                Field mInitialAppField = activityThreadClass.getDeclaredField("mInitialApplication");
                mInitialAppField.setAccessible(true);
                Object existingApp = mInitialAppField.get(activityThread);
                if (!(existingApp instanceof FakeApplication)) {
                    mInitialAppField.set(activityThread, new FakeApplication());
                }
            } catch (Throwable t) {
                System.err.println("FakeContext: failed to set mInitialApplication: " + t.getMessage());
                t.printStackTrace(System.err);
            }
        } catch (Throwable t) {
            System.err.println("FakeContext: ActivityThread init failed: " + t.getMessage());
            t.printStackTrace(System.err);
        }
    }

    private void attachBaseContextIfUnset(Context base) {
        if (super.getBaseContext() == null && base != null) {
            attachBaseContext(base);
        }
    }

    @Override
    public String getPackageName() {
        return SHELL_PACKAGE;
    }

    @SuppressLint("NewApi")
    @Override
    public String getOpPackageName() {
        return SHELL_PACKAGE;
    }

    @SuppressWarnings("unused")
    public String getBasePackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public ApplicationInfo getApplicationInfo() {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = SHELL_PACKAGE;
        info.processName = SHELL_PACKAGE;
        info.uid = Process.myUid();
        return info;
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

    @Override
    public Looper getMainLooper() {
        return Looper.getMainLooper();
    }

    @SuppressLint("NewApi")
    @Override
    public Context createContext(ContextParams contextParams) {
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

    private static final class FakeApplication extends Application {
        FakeApplication() {
            attachBaseContext(INSTANCE);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @SuppressLint("NewApi")
        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @SuppressWarnings("unused")
        public String getBasePackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public Context getBaseContext() {
            return INSTANCE;
        }

        @Override
        public ApplicationInfo getApplicationInfo() {
            return INSTANCE.getApplicationInfo();
        }

        @Override
        public String getAttributionTag() {
            return null;
        }

        @SuppressLint("NewApi")
        @Override
        public Context createAttributionContext(String attributionTag) {
            return INSTANCE;
        }

        @SuppressLint("NewApi")
        @Override
        public int getDeviceId() {
            return 0;
        }

        @SuppressLint("NewApi")
        @Override
        public Context createDeviceContext(int deviceId) {
            return INSTANCE;
        }

        @Override
        public Looper getMainLooper() {
            return Looper.getMainLooper();
        }

        @SuppressLint("NewApi")
        @Override
        public Context createContext(ContextParams contextParams) {
            return INSTANCE;
        }

        @SuppressLint("NewApi")
        @Override
        public ContextParams getParams() {
            return INSTANCE.getParams();
        }

        @SuppressLint("NewApi")
        @Override
        public AttributionSource getAttributionSource() {
            return INSTANCE.getAttributionSource();
        }
    }
}
