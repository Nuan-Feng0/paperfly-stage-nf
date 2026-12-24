package cn.paperfly.workbench;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import android.os.Handler;
import android.system.Os;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

/** Creates the engine's display, optionally allowing the app to reflow across pane shapes. */
@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
final class LiveDisplay {
    private LiveDisplay() {}

    static int optionalFlag(Class<?> owner, String name) {
        try {
            return owner.getField(name).getInt(null);
        } catch (NoSuchFieldException | IllegalAccessException | SecurityException unavailable) {
            return 0;
        }
    }

    static int virtualDisplayFlags(Class<?> displayManagerClass, int baseFlags) {
        int ownDisplayGroup = optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP");
        // ALWAYS_UNLOCKED is only valid alongside OWN_DISPLAY_GROUP and instructs SystemUI's
        // KeyguardDisplayManager to skip KeyguardPresentation on our embedded virtual displays.
        int alwaysUnlocked = ownDisplayGroup != 0
                ? optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED")
                : 0;
        int flags = baseFlags
                | optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH")
                | optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_TRUSTED")
                | ownDisplayGroup
                | alwaysUnlocked;
        // Independent focus can strand the IME client on a card that is no longer selected.
        return LiveFocusPolicy.withSharedFocus(flags,
                optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS"));
    }

    static int stripAlwaysUnlockedFlag(Class<?> displayManagerClass, int flags) {
        return flags & ~optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED");
    }

    static int stripOptionalFlags(Class<?> displayManagerClass, int flags) {
        return flags & ~(optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_TRUSTED")
                | optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP")
                | optionalFlag(displayManagerClass, "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED"));
    }

    static float resolveRefreshRate(float activeRefreshRate, float[] supportedRefreshRates) {
        float best = activeRefreshRate > 0f ? activeRefreshRate : 0f;
        if (supportedRefreshRates != null) {
            for (float rate : supportedRefreshRates) {
                if (rate > best) best = rate;
            }
        }
        return best;
    }

    static float preferredRefreshRate(Display display) {
        if (display == null) return 0f;
        Display.Mode current = display.getMode();
        Display.Mode[] modes = display.getSupportedModes();
        float[] rates = new float[modes == null ? 0 : modes.length];
        int count = 0;
        if (modes != null) {
            for (Display.Mode mode : modes) {
                if (current == null || (mode.getPhysicalWidth() == current.getPhysicalWidth()
                        && mode.getPhysicalHeight() == current.getPhysicalHeight())) {
                    rates[count++] = mode.getRefreshRate();
                }
            }
        }
        if (count == 0) return resolveRefreshRate(display.getRefreshRate(), null);
        return resolveRefreshRate(display.getRefreshRate(), java.util.Arrays.copyOf(rates, count));
    }

    static float hostRefreshRate(DisplayManager manager) {
        if (manager == null) return 0f;
        return preferredRefreshRate(manager.getDisplay(Display.DEFAULT_DISPLAY));
    }

    static VirtualDisplay create(DisplayManager manager, String packageName, int width, int height,
            int density, Surface surface, int flags) {
        boolean ignoreSize = Build.VERSION.SDK_INT >= 36 && LiveCanvasPolicy.ignoreActivitySizeRestrictions(
                Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT, packageName);
        return create(manager, packageName, width, height, density, surface, flags, ignoreSize);
    }

    static final class Created {
        final VirtualDisplay display;
        final boolean ignoreSizeRestrictionsApplied;

        Created(VirtualDisplay display, boolean ignoreSizeRestrictionsApplied) {
            this.display = display;
            this.ignoreSizeRestrictionsApplied = ignoreSizeRestrictionsApplied;
        }
    }

    @FunctionalInterface
    interface DisplayCreator<T> {
        T create(int flags, boolean allowIgnoreSize);
    }

    static VirtualDisplay create(DisplayManager manager, String packageName, int width, int height,
            int density, Surface surface, int flags, boolean ignoreSizeRestrictions) {
        Created created = createResult(manager, packageName, width, height, density, surface, flags,
                ignoreSizeRestrictions);
        return created == null ? null : created.display;
    }

    static Created createResult(DisplayManager manager, String packageName, int width, int height,
            int density, Surface surface, int flags, boolean ignoreSizeRestrictions) {
        return createResult(manager, packageName, width, height, density, surface, flags,
                ignoreSizeRestrictions, null);
    }

    static Created createResult(DisplayManager manager, String packageName, int width, int height,
            int density, Surface surface, int flags, boolean ignoreSizeRestrictions, IStageSession session) {
        IStageSession player = PlayerBrightness.supported(Build.VERSION.SDK_INT, packageName) ? session : null;
        String name = "OpenWorkbench " + packageName;
        float refreshRate = Build.VERSION.SDK_INT >= 34 ? hostRefreshRate(manager) : 0f;
        boolean ignoreSize = Build.VERSION.SDK_INT >= 36 && ignoreSizeRestrictions;
        DisplayCreator<Created> configCreator = Build.VERSION.SDK_INT >= 34
                ? (activeFlags, allowIgnore) -> createWithConfig(
                        manager, name, width, height, density, surface, activeFlags, refreshRate, allowIgnore, player)
                : null;
        if (Build.VERSION.SDK_INT >= 30 && Build.VERSION.SDK_INT < 34) {
            VirtualDisplay hidden = createWithHiddenConfig(manager, name, width, height, density, surface, flags);
            if (hidden != null) return new Created(hidden, false);
        }
        return createConfigOrLegacy(DisplayManager.class, flags, ignoreSize, configCreator,
                (activeFlags, allowIgnore) -> {
                    VirtualDisplay display = manager.createVirtualDisplay(
                            name, width, height, density, surface, activeFlags);
                    return display == null ? null : new Created(display, false);
                });
    }

    private static boolean setMainThreadEuid(int uid) {
        try {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                Os.seteuid(uid);
                return true;
            }
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            boolean[] ok = new boolean[1];
            new Handler(android.os.Looper.getMainLooper()).post(() -> {
                try { Os.seteuid(uid); ok[0] = true; }
                catch (Throwable error) { Log.w("WorkbenchLive", "euid switch failed", error); }
                finally { done.countDown(); }
            });
            done.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return ok[0];
        } catch (Throwable error) {
            Log.w("WorkbenchLive", "euid switch scheduling failed", error);
            return false;
        }
    }

    private static VirtualDisplay createWithHiddenConfig(DisplayManager manager, String name, int width, int height,
            int density, Surface surface, int flags) {
        if (Build.VERSION.SDK_INT < 30 || Build.VERSION.SDK_INT >= 34) return null;
        try {
            Class<?> configClass = Class.forName("android.hardware.display.VirtualDisplayConfig");
            Class<?> builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
            Object builder = builderClass.getConstructor(String.class, int.class, int.class, int.class)
                    .newInstance(name, width, height, density);
            builderClass.getMethod("setFlags", int.class).invoke(builder, flags);
            builderClass.getMethod("setSurface", Surface.class).invoke(builder, surface);
            Object config = builderClass.getMethod("build").invoke(builder);
            Class<?> globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object global = globalClass.getMethod("getInstance").invoke(null);
            java.lang.reflect.Method create;
            try {
                create = globalClass.getMethod("createVirtualDisplay", Context.class,
                        android.media.projection.MediaProjection.class, configClass,
                        VirtualDisplay.Callback.class, Handler.class, Context.class);
            } catch (NoSuchMethodException notPublic) {
                create = globalClass.getDeclaredMethod("createVirtualDisplay", Context.class,
                        android.media.projection.MediaProjection.class, configClass,
                        VirtualDisplay.Callback.class, Handler.class, Context.class);
                create.setAccessible(true);
            }
            Context base = PrivilegedServiceContext.create(false);
            boolean switched = Os.geteuid() == 0 && setMainThreadEuid(1000);
            VirtualDisplay display;
            try {
                display = (VirtualDisplay) create.invoke(global, base, null, config, null, null, base);
            } finally {
                if (switched) setMainThreadEuid(0);
            }
            if (display != null) logInfo("Created virtual display with null owner for privileged helper");
            return display;
        } catch (Throwable unavailable) {
            Log.w("WorkbenchLive", "Hidden config virtual display path unavailable", unavailable);
            return null;
        }
    }

    static <T> T createConfigOrLegacy(Class<?> displayManagerClass, int flags, boolean ignoreSize,
            DisplayCreator<T> configCreator, DisplayCreator<T> legacyCreator) {
        if (configCreator != null) {
            try {
                T display = createWithFallback(displayManagerClass, flags, ignoreSize, configCreator);
                if (display != null) return display;
            } catch (RuntimeException configFailure) {
                logInfo("VirtualDisplayConfig creation failed; falling back to legacy createVirtualDisplay: "
                        + configFailure.getClass().getSimpleName());
            }
        }
        return createWithFallback(displayManagerClass, flags, false, legacyCreator);
    }

    static <T> T createWithFallback(Class<?> displayManagerClass, int flags, boolean ignoreSize,
            DisplayCreator<T> creator) {
        int activeFlags = flags;
        try {
            return creator.create(activeFlags, ignoreSize);
        } catch (SecurityException | IllegalArgumentException firstError) {
            int withoutAlwaysUnlocked = stripAlwaysUnlockedFlag(displayManagerClass, activeFlags);
            if (withoutAlwaysUnlocked != activeFlags) {
                logInfo("Retrying virtual display without ALWAYS_UNLOCKED");
                activeFlags = withoutAlwaysUnlocked;
                try {
                    return creator.create(activeFlags, ignoreSize);
                } catch (SecurityException | IllegalArgumentException secondError) {
                    return createOrdinary(displayManagerClass, activeFlags, creator, secondError);
                }
            }
            return createOrdinary(displayManagerClass, activeFlags, creator, firstError);
        }
    }

    private static <T> T createOrdinary(Class<?> displayManagerClass, int flags, DisplayCreator<T> creator,
            RuntimeException previousError) {
        // Some Android releases expose these flags but reject or deny them for shell.
        int ordinaryFlags = stripOptionalFlags(displayManagerClass, flags);
        if (ordinaryFlags == flags) throw previousError;
        logInfo("Using ordinary virtual display after optional flags were rejected");
        return creator.create(ordinaryFlags, false);
    }

    private static void logInfo(String message) {
        try {
            Log.i("WorkbenchLive", message);
        } catch (RuntimeException ignored) {
            // Host JVM unit tests do not mock android.util.Log.
        }
    }

    private static Created createWithConfig(DisplayManager manager, String name, int width, int height,
            int density, Surface surface, int flags, float refreshRate, boolean ignoreSize, IStageSession player) {
        if (Build.VERSION.SDK_INT < 34) return null;
        VirtualDisplayConfig.Builder builder = new VirtualDisplayConfig.Builder(name, width, height, density)
                .setFlags(flags).setSurface(surface);
        if (refreshRate > 0f) builder.setRequestedRefreshRate(refreshRate);
        boolean ignoreApplied = false;
        if (ignoreSize) {
            try {
                // Android's optional setting is scoped to this trusted virtual display and
                // must be enabled at creation, before the task reports its first configuration.
                VirtualDisplayConfig.Builder.class.getMethod("setIgnoreActivitySizeRestrictions", boolean.class)
                        .invoke(builder, true);
                ignoreApplied = true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                Log.d("WorkbenchLive", "Per-display size compatibility unavailable", unavailable);
            }
        }
        LiveBrightness listener = player == null ? null : new LiveBrightness(player);
        boolean listening = listener != null && listener.install(builder);
        VirtualDisplay display;
        try {
            display = manager.createVirtualDisplay(builder.build());
        } catch (RuntimeException rejected) {
            if (!listening) throw rejected;
            return createWithConfig(manager, name, width, height, density, surface, flags, refreshRate,
                    ignoreSize, null);
        }
        if (listening && display != null) listener.bind(display.getDisplay().getDisplayId());
        return display == null ? null : new Created(display, ignoreApplied);
    }

    static boolean isTrusted(VirtualDisplay display) {
        return (display.getDisplay().getFlags() & optionalFlag(Display.class, "FLAG_TRUSTED")) != 0;
    }

    static boolean isSecure(VirtualDisplay display) {
        return (display.getDisplay().getFlags() & Display.FLAG_SECURE) != 0;
    }
}






