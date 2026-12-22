package io.github.wertos97.extension.hudview;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import io.github.wertos97.extension.BuildConfig;

/**
 * Entry points called by the smali hooks that this patch injects into Waze.
 * Every method swallows Throwable: the HUD must never be able to crash Waze.
 */
public final class Hud {
    private static final String TAG = "HudView";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Hud() {
    }

    /** Version of the patch bundle compiled into this extension, e.g. 1.0.0+build.57. */
    public static String version() {
        return BuildConfig.BUNDLE_VERSION;
    }

    /** Diagnostic hook: logs Lua skin resources Waze asks its native loader for. */
    public static void logSkinLoad(String name) {
        try {
            if (name != null && (name.contains(".lua") || name.contains("skin_values") || name.contains("skin_structure"))) {
                Log.i(TAG, "Waze loadSkinJNI requested: " + name);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Synchronous crash-recovery hook run from WazeMobileApplication.onCreate() first. */
    public static void earlyRestore(Context context) {
        try {
            HudController.earlyRestore(context);
        } catch (Throwable t) {
            Log.e(TAG, "earlyRestore failed", t);
        }
    }

    /** Runs at LaunchActivity.onCreate() start; restores persisted Waze config before map init. */
    public static void launchRestore(Context context) {
        try {
            HudController.launchRestore(context);
        } catch (Throwable t) {
            Log.e(TAG, "launchRestore failed", t);
        }
    }

    public static void attach(final Activity activity) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    HudController.attach(activity);
                } catch (Throwable t) {
                    Log.e(TAG, "attach failed", t);
                }
            }
        });
    }

    /** Native Button Pack button click callback; toggles HUD mode. */
    public static void toggleHud() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    HudController.toggle();
                } catch (Throwable t) {
                    Log.e(TAG, "toggleHud failed", t);
                }
            }
        });
    }

    // ------------------------------------------------------------------ Waze route/viewport callbacks

    public static void onNavigationState(final boolean active, final int code) {
        safe("onNavigationState", new Action() {
            @Override
            public void run() {
                NavStore.get().onNavigationState(active, code);
                HudController.onWazeNavigationState(active);
            }
        });
    }

    public static void onRouteGeometry(final byte[] data) {
        safe("onRouteGeometry", new Action() {
            @Override
            public void run() {
                NavStore.get().onRouteGeometry(data);
            }
        });
    }

    public static void onNavigationRoute(final byte[] data) {
        safe("onNavigationRoute", new Action() {
            @Override
            public void run() {
                NavStore.get().onNavigationRoute(data);
            }
        });
    }

    public static void onPosition(final byte[] data) {
        safe("onPosition", new Action() {
            @Override
            public void run() {
                NavStore.get().onPosition(data);
            }
        });
    }

    public static void onMapVisibleAreaChanged(final byte[] data) {
        safe("onMapVisibleAreaChanged", new Action() {
            @Override
            public void run() {
                HudMapCamera.get().update(data);
            }
        });
    }

    private interface Action {
        void run() throws Exception;
    }

    private static void safe(String name, Action action) {
        try {
            action.run();
            HudController.onStateChanged();
        } catch (Throwable t) {
            Log.e(TAG, name + " failed", t);
        }
    }
}
