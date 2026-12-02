package com.usbmirror.server;

import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.view.Surface;

import java.lang.reflect.Method;

public final class DisplayHelper {

    public static final class DisplaySize {
        public final int width;
        public final int height;
        public final int rotation;
        public final int layerStack;
        public final int refreshRate;

        public DisplaySize(int width, int height, int rotation, int layerStack) {
            this(width, height, rotation, layerStack, 60);
        }

        public DisplaySize(int width, int height, int rotation, int layerStack, int refreshRate) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.layerStack = layerStack;
            this.refreshRate = refreshRate;
        }
    }

    public interface MirrorHandle extends AutoCloseable {
        @Override
        void close();
    }

    private DisplayHelper() {}

    public static DisplaySize getDisplaySize() throws Exception {
        Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dmg = dmgClass.getMethod("getInstance").invoke(null);
        Object info = dmgClass.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
        if (info == null) {
            return new DisplaySize(1080, 1920, 0, 0);
        }
        int width = info.getClass().getField("logicalWidth").getInt(info);
        int height = info.getClass().getField("logicalHeight").getInt(info);
        int rotation = info.getClass().getField("rotation").getInt(info);
        int layerStack = 0;
        try {
            layerStack = info.getClass().getField("layerStack").getInt(info);
        } catch (NoSuchFieldException ignored) {
        }
        int refreshRate = 60;
        try {
            Object mode = info.getClass().getMethod("getMode").invoke(info);
            if (mode != null) {
                float rate = (float) mode.getClass().getMethod("getRefreshRate").invoke(mode);
                if (rate >= 24f && rate <= 240f) {
                    refreshRate = Math.round(rate);
                }
            }
        } catch (Throwable ignored) {
        }
        return new DisplaySize(width, height, rotation, layerStack, refreshRate);
    }

    public static int[] computeTargetSize(int srcW, int srcH, int maxSize) {
        int w = srcW;
        int h = srcH;
        if (maxSize > 0) {
            int maxDim = Math.max(w, h);
            if (maxDim > maxSize) {
                float scale = (float) maxSize / (float) maxDim;
                w = Math.round(w * scale);
                h = Math.round(h * scale);
            }
        }
        // Align to multiples of 8 for hardware video encoders
        w = Math.max(16, (w + 4) & ~7);
        h = Math.max(16, (h + 4) & ~7);
        return new int[]{w, h};
    }

    public static MirrorHandle createMirrorDisplay(
            DisplaySize displaySize,
            int videoWidth,
            int videoHeight,
            Surface encoderSurface
    ) throws Exception {
        // Path 1: DisplayManagerGlobal.createVirtualDisplay(String, int, int, int, Surface)
        // Used on Android 13/14/15/16+ under shell privileges
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getMethod("getInstance").invoke(null);
            // Try hidden DisplayManager.createVirtualDisplay(String, int, int, int, Surface) via static or dmg
            Method createVd = DisplayManager.class.getDeclaredMethod(
                    "createVirtualDisplay",
                    String.class, int.class, int.class, int.class, Surface.class
            );
            createVd.setAccessible(true);
            VirtualDisplay vd = (VirtualDisplay) createVd.invoke(
                    null, "usbmirror", videoWidth, videoHeight, 0, encoderSurface
            );
            if (vd != null) {
                System.err.println("DisplayHelper: using Path 1 (DisplayManager.createVirtualDisplay)");
                return vd::release;
            }
        } catch (Throwable ignored) {
        }

        // Path 2: SurfaceControl virtual display (Android 8 - 13)
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            boolean secure = Build.VERSION.SDK_INT < 30;
            Method createDisplay = scClass.getMethod("createDisplay", String.class, boolean.class);
            IBinder displayToken = (IBinder) createDisplay.invoke(null, "usbmirror", secure);

            Rect deviceRect = new Rect(0, 0, displaySize.width, displaySize.height);
            Rect displayRect = new Rect(0, 0, videoWidth, videoHeight);

            scClass.getMethod("openTransaction").invoke(null);
            try {
                scClass.getMethod("setDisplaySurface", IBinder.class, Surface.class)
                        .invoke(null, displayToken, encoderSurface);
                scClass.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class)
                        .invoke(null, displayToken, 0, deviceRect, displayRect);
                scClass.getMethod("setDisplayLayerStack", IBinder.class, int.class)
                        .invoke(null, displayToken, displaySize.layerStack);
            } finally {
                scClass.getMethod("closeTransaction").invoke(null);
            }

            System.err.println("DisplayHelper: using Path 2 (SurfaceControl)");
            return () -> {
                try {
                    scClass.getMethod("destroyDisplay", IBinder.class).invoke(null, displayToken);
                } catch (Throwable ignored) {
                }
            };
        } catch (Throwable ignored) {
        }

        // Path 3: DisplayManagerGlobal.createVirtualDisplay with VirtualDisplayConfig (API 33+)
        Class<?> vdcBuilderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        Object builder = vdcBuilderClass
                .getConstructor(String.class, int.class, int.class, int.class)
                .newInstance("usbmirror", videoWidth, videoHeight, 240);
        vdcBuilderClass.getMethod("setFlags", int.class).invoke(
                builder,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        );
        vdcBuilderClass.getMethod("setSurface", Surface.class).invoke(builder, encoderSurface);
        try {
            vdcBuilderClass.getMethod("setDisplayIdToMirror", int.class).invoke(builder, 0);
        } catch (NoSuchMethodException ignored) {
        }
        Object config = vdcBuilderClass.getMethod("build").invoke(builder);

        Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object dmg = dmgClass.getMethod("getInstance").invoke(null);
        Class<?> vdcClass = Class.forName("android.hardware.display.VirtualDisplayConfig");
        Class<?> cbClass = Class.forName("android.hardware.display.VirtualDisplay$Callback");
        Method createVdMethod = dmgClass.getMethod(
                "createVirtualDisplay",
                android.content.Context.class,
                android.media.projection.MediaProjection.class,
                vdcClass,
                cbClass,
                java.util.concurrent.Executor.class
        );
        VirtualDisplay vd = (VirtualDisplay) createVdMethod.invoke(
                dmg, FakeContext.get(), null, config, null, null
        );
        if (vd == null) {
            throw new IllegalStateException("Failed to create mirror VirtualDisplay");
        }
        System.err.println("DisplayHelper: using Path 3 (DisplayManagerGlobal.createVirtualDisplay)");
        return vd::release;
    }
}
