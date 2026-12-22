package io.github.wertos97.extension.hudview;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds enlarged, black-outlined versions of Waze's small map marker icons:
 * permanent hazards, road features/cameras, traffic lights, railroad crossings and alert pins
 * at runtime (no bundled image assets). The transformed PNGs
 * are written into Waze's local skin directory while HUD mode is active; Waze's
 * resource manager prefers local skin files over APK assets. Originals are
 * restored simply by deleting those generated files on HUD exit.
 */
final class HudIcons {
    private static final String TAG = "HudView";
    private static final String ASSET_DIR = "res/skins/default/";
    private static final float ICON_CANVAS_SCALE = 2.0f;
    /** Visible icon content size relative to the original Waze 3D/2D map icon. */
    private static final float ICON_CONTENT_SCALE = 1.5f;
    private static final String[] ALERT_ANIMATION_FILES = {
            "alert_animation_circle.png",
            "alert_animation_circle@2x.png",
            "alert_animation_circle@3x.png",
            "alert_animation_stroke.png",
            "alert_animation_stroke@2x.png",
            "alert_animation_stroke@3x.png"
    };
    private static final float OUTLINE_FRACTION = 0.08f;
    private static final AtomicInteger GENERATION = new AtomicInteger();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "HudIconsWorker");
            thread.setDaemon(true);
            return thread;
        }
    });

    private HudIcons() {
    }

    /** Starts transforming all skin icons off the UI thread so opening HUD never blocks. */
    static void installAsync(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final int generation = GENERATION.incrementAndGet();
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                if (generation != GENERATION.get()) return;
                installInternal(app, generation);
            }
        });
    }

    static int install(Context context) {
        if (context == null) return 0;
        return installInternal(context.getApplicationContext(), -1);
    }

    private static int installInternal(Context app, int generation) {
        File dir = skinsDir(app);
        if (dir == null || !dir.isDirectory()) {
            Log.w(TAG, "HUD icons skipped: skins dir missing");
            return 0;
        }
        int written = 0;
        long startedMs = SystemClock.uptimeMillis();
        try {
            String[] assets = app.getAssets().list("res/skins/default");
            if (assets == null) return 0;
            List<String> names = new ArrayList<>();
            for (String name : assets) {
                if (name != null && name.endsWith(".png") && matchesIconPrefix(name)) {
                    names.add(name);
                }
            }
            for (String name : names) {
                if (generation >= 0 && generation != GENERATION.get()) {
                    Log.i(TAG, "HUD icons generation cancelled");
                    return written;
                }
                Bitmap src = null;
                Bitmap out = null;
                try (InputStream in = app.getAssets().open(ASSET_DIR + name)) {
                    src = BitmapFactory.decodeStream(in);
                    if (src == null) continue;
                    out = transform(src, ICON_CANVAS_SCALE);
                    if (out == null) continue;
                    File target = new File(dir, name);
                    try (FileOutputStream fos = new FileOutputStream(target)) {
                        if (out.compress(Bitmap.CompressFormat.PNG, 100, fos)) written++;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "HUD icon transform failed: " + name, t);
                } finally {
                    if (out != null) out.recycle();
                    if (src != null) src.recycle();
                }
            }
            if (generation >= 0 && generation != GENERATION.get()) return written;
            int blanked = blankAlertAnimations(dir);
            Log.i(TAG, "HUD icons generated: " + written + ", alert animations hidden: "
                    + blanked + " in " + (SystemClock.uptimeMillis() - startedMs) + " ms");
        } catch (Throwable t) {
            Log.e(TAG, "HudIcons.install failed", t);
        }
        return written;
    }

    /** Restores original icon files off the UI thread when HUD closes. */
    static void clearAsync(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final int generation = GENERATION.incrementAndGet();
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                if (generation != GENERATION.get()) return;
                clearInternal(app);
            }
        });
    }

    static void clear(Context context) {
        if (context == null) return;
        clearInternal(context.getApplicationContext());
    }

    private static void clearInternal(Context app) {
        try {
            File dir = skinsDir(app);
            if (dir == null || !dir.isDirectory()) return;
            int restored = restoreIconOriginals(app, dir, false);
            if (restored > 0) Log.i(TAG, "HUD icons restored: " + restored);
            int animations = restoreAlertAnimations(app, dir);
            if (animations > 0) Log.i(TAG, "HUD alert animations restored: " + animations);
        } catch (Throwable t) {
            Log.e(TAG, "HudIcons.clear failed", t);
        }
    }

    /** Restores any icon files deleted by older builds so Waze's local skin set is complete. */
    static synchronized void ensureOriginals(Context context) {
        try {
            if (context == null) return;
            Context app = context.getApplicationContext();
            File dir = skinsDir(app);
            if (dir == null || !dir.isDirectory()) return;
            int restored = restoreIconOriginals(app, dir, true);
            if (restored > 0) Log.i(TAG, "HUD icon originals restored: " + restored);
        } catch (Throwable t) {
            Log.w(TAG, "HudIcons.ensureOriginals failed", t);
        }
    }

    private static int restoreIconOriginals(Context app, File dir, boolean missingOnly) {
        int restored = 0;
        try {
            String[] assets = app.getAssets().list("res/skins/default");
            if (assets == null) return 0;
            for (String name : assets) {
                if (name == null || !name.endsWith(".png") || !matchesIconPrefix(name)) continue;
                File target = new File(dir, name);
                if (missingOnly && target.isFile()) continue;
                try (InputStream in = app.getAssets().open(ASSET_DIR + name);
                     FileOutputStream out = new FileOutputStream(target)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    restored++;
                } catch (Throwable t) {
                    Log.w(TAG, "HUD icon restore failed: " + name, t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "HUD icon restore failed", t);
        }
        return restored;
    }

    /** Replaces Waze's approaching-alert ripple textures with a transparent 1x1 PNG. */
    private static int blankAlertAnimations(File dir) {
        int written = 0;
        Bitmap blank = null;
        try {
            blank = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            if (!blank.compress(Bitmap.CompressFormat.PNG, 100, png)) return 0;
            byte[] bytes = png.toByteArray();
            for (String name : ALERT_ANIMATION_FILES) {
                File target = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(bytes);
                    written++;
                } catch (Throwable t) {
                    Log.w(TAG, "HUD alert animation blank failed: " + name, t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "HUD alert animation blank failed", t);
        } finally {
            if (blank != null) blank.recycle();
        }
        return written;
    }

    /** Restores the original ripple textures from Waze's own APK assets. */
    private static int restoreAlertAnimations(Context app, File dir) {
        int restored = 0;
        for (String name : ALERT_ANIMATION_FILES) {
            File target = new File(dir, name);
            try (InputStream in = app.getAssets().open(ASSET_DIR + name);
                 FileOutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                restored++;
            } catch (Throwable t) {
                try {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                } catch (Throwable ignored) {
                }
            }
        }
        return restored;
    }

    private static String activeDensitySuffix() {
        try {
            // Ask Waze's own skin resource helper which density bucket it will load
            // (it may use a native suffix override instead of the display density).
            Class<?> resourcesA = Class.forName("com.waze.resources.a");
            Method is3x = resourcesA.getMethod("g");
            if (Boolean.TRUE.equals(is3x.invoke(null))) return "@3x";
            Method is2x = resourcesA.getMethod("f");
            if (Boolean.TRUE.equals(is2x.invoke(null))) return "@2x";
            return "";
        } catch (Throwable ignored) {
        }
        try {
            float density = Resources.getSystem().getDisplayMetrics().densityDpi / 163f;
            if (density >= 2.5f) return "@3x";
            if (density >= 1.1f) return "@2x";
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static boolean hasDensitySuffix(String name, String suffix) {
        int dot = name.lastIndexOf('.');
        String base = dot >= 0 ? name.substring(0, dot) : name;
        int at = base.lastIndexOf('@');
        if (suffix.isEmpty()) return at < 0;
        return at >= 0 && base.substring(at).equals(suffix);
    }

    private static boolean matchesIconPrefix(String name) {
        if (name.startsWith("permanent_hazard_") || name.startsWith("rm_") || name.startsWith("tinypin_")) {
            return true;
        }
        if (name.startsWith("bigpin_")) {
            return !(name.startsWith("bigpin_speed_limit_")
                    || name.startsWith("bigpin_comment_token")
                    || name.startsWith("bigpin_photo_token")
                    || name.startsWith("bigpin_parking"));
        }
        if (name.startsWith("smallpin_")) {
            return !(name.startsWith("smallpin_destination")
                    || name.startsWith("smallpin_stoppoint")
                    || name.startsWith("smallpin_shadow")
                    || name.startsWith("smallpin_parking"));
        }
        return false;
    }

    /** Loads a skin PNG from Waze's APK assets and returns its transformed 200% bitmap. */
    static Bitmap transformedAsset(Context context, String assetName) {
        if (context == null || assetName == null || assetName.isEmpty()) return null;
        try {
            Context app = context.getApplicationContext();
            String base = assetName.replace('\\', '/');
            if (base.toLowerCase().endsWith(".png")) base = base.substring(0, base.length() - 4);
            int at = base.lastIndexOf('@');
            if (at > 0 && base.endsWith("x")) base = base.substring(0, at);
            String[] candidates = {
                    ASSET_DIR + base + "@3x.png",
                    ASSET_DIR + base + "@2x.png",
                    ASSET_DIR + base + ".png",
                    ASSET_DIR + "alert_icons/" + base + "@3x.png",
                    ASSET_DIR + "alert_icons/" + base + "@2x.png",
                    ASSET_DIR + "alert_icons/" + base + ".png"
            };
            for (String candidate : candidates) {
                try (InputStream in = app.getAssets().open(candidate)) {
                    Bitmap src = BitmapFactory.decodeStream(in);
                    if (src == null) continue;
                    try {
                        return transform(src, ICON_CANVAS_SCALE);
                    } finally {
                        src.recycle();
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "HUD icon asset load failed: " + assetName, t);
        }
        return null;
    }

    private static Bitmap transform(Bitmap src, float canvasScale) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        int[] pixels = new int[w * h];
        src.getPixels(pixels, 0, w, 0, 0, w, h);
        int minX = w, minY = h, maxX = -1, maxY = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if ((pixels[row + x] >>> 24) > 8) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX || maxY < minY) return null;
        int bw = maxX - minX + 1;
        int bh = maxY - minY + 1;
        int outW = Math.max(1, Math.round(w * canvasScale));
        int outH = Math.max(1, Math.round(h * canvasScale));
        float outline = Math.max(2f, Math.min(outW, outH) * OUTLINE_FRACTION);
        int sw = Math.max(1, Math.round(bw * ICON_CONTENT_SCALE));
        int sh = Math.max(1, Math.round(bh * ICON_CONTENT_SCALE));
        Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint black = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        black.setColorFilter(new PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN));
        Paint normal = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        Rect srcRect = new Rect(minX, minY, maxX + 1, maxY + 1);
        RectF dst = new RectF();
        float cx = (outW - sw) * 0.5f;
        float cy = (outH - sh) * 0.5f;
        dst.set(cx, cy, cx + sw, cy + sh);
        canvas.drawBitmap(src, srcRect, dst, black);
        int steps = 16;
        for (int i = 0; i < steps; i++) {
            double ang = i * (Math.PI * 2.0 / steps);
            float dx = (float) Math.cos(ang) * outline;
            float dy = (float) Math.sin(ang) * outline;
            dst.offsetTo(cx + dx, cy + dy);
            canvas.drawBitmap(src, srcRect, dst, black);
        }
        dst.offsetTo(cx, cy);
        canvas.drawBitmap(src, srcRect, dst, normal);
        return out;
    }

    private static File skinsDir(Context context) {
        try {
            File files = context.getFilesDir();
            if (files == null) return null;
            File dataDir = files.getParentFile();
            if (dataDir == null) return null;
            return new File(new File(dataDir, "waze"), "skins/default");
        } catch (Throwable t) {
            return null;
        }
    }
}