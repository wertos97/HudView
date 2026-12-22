package io.github.wertos97.extension.hudview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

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
    private static final float ENLARGED_CANVAS_SCALE = 1.25f;
    private static final String[] ALERT_ANIMATION_FILES = {
            "alert_animation_circle.png",
            "alert_animation_circle@2x.png",
            "alert_animation_circle@3x.png",
            "alert_animation_stroke.png",
            "alert_animation_stroke@2x.png",
            "alert_animation_stroke@3x.png"
    };
    private static final float OUTLINE_FRACTION = 0.05f;
    private static final float OUTER_FRACTION = 0.98f;

    private HudIcons() {
    }

    static synchronized int install(Context context) {
        if (context == null) return 0;
        Context app = context.getApplicationContext();
        File dir = skinsDir(app);
        if (dir == null || !dir.isDirectory()) {
            Log.w(TAG, "HUD icons skipped: skins dir missing");
            return 0;
        }
        int written = 0;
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
                Bitmap src = null;
                Bitmap out = null;
                try (InputStream in = app.getAssets().open(ASSET_DIR + name)) {
                    src = BitmapFactory.decodeStream(in);
                    if (src == null) continue;
                    out = transform(src, canvasScaleFor(name));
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
            int blanked = blankAlertAnimations(dir);
            Log.i(TAG, "HUD icons generated: " + written + ", alert animations hidden: " + blanked);
        } catch (Throwable t) {
            Log.e(TAG, "HudIcons.install failed", t);
        }
        return written;
    }

    static synchronized void clear(Context context) {
        try {
            if (context == null) return;
            File dir = skinsDir(context.getApplicationContext());
            if (dir == null || !dir.isDirectory()) return;
            File[] files = dir.listFiles();
            if (files == null) return;
            int deleted = 0;
            for (File f : files) {
                if (f != null && f.isFile() && f.getName().endsWith(".png") && matchesIconPrefix(f.getName())) {
                    if (f.delete()) deleted++;
                }
            }
            if (deleted > 0) Log.i(TAG, "HUD icons cleared: " + deleted);
            int restored = restoreAlertAnimations(context.getApplicationContext(), dir);
            if (restored > 0) Log.i(TAG, "HUD alert animations restored: " + restored);
        } catch (Throwable t) {
            Log.e(TAG, "HudIcons.clear failed", t);
        }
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

    private static float canvasScaleFor(String name) {
        // Permanent-hazard and large alert pins already fill their canvas; small road/zoom
        // markers and the traffic-light / railroad pins need extra size to stay readable.
        if (name.startsWith("permanent_hazard_") || name.startsWith("bigpin_")) {
            if (name.startsWith("bigpin_traffic_light") || name.startsWith("bigpin_railroad")) {
                return ENLARGED_CANVAS_SCALE;
            }
            return 1f;
        }
        return ENLARGED_CANVAS_SCALE;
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
        float outline = Math.max(1.5f, Math.min(outW, outH) * OUTLINE_FRACTION);
        float availW = outW * OUTER_FRACTION - 2f * outline;
        float availH = outH * OUTER_FRACTION - 2f * outline;
        float scale = Math.min(availW / bw, availH / bh);
        int sw = Math.max(1, Math.round(bw * scale));
        int sh = Math.max(1, Math.round(bh * scale));
        Bitmap crop = Bitmap.createBitmap(src, minX, minY, bw, bh);
        Bitmap scaled = Bitmap.createScaledBitmap(crop, sw, sh, true);
        if (scaled != crop) crop.recycle();
        Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint black = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        black.setColorFilter(new PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN));
        float cx = (outW - sw) * 0.5f;
        float cy = (outH - sh) * 0.5f;
        canvas.drawBitmap(scaled, cx, cy, black);
        int steps = 32;
        for (int ring = 1; ring <= 2; ring++) {
            float radius = outline * ring / 2f;
            for (int i = 0; i < steps; i++) {
                double ang = i * (Math.PI * 2.0 / steps);
                float dx = (float) Math.cos(ang) * radius;
                float dy = (float) Math.sin(ang) * radius;
                canvas.drawBitmap(scaled, cx + dx, cy + dy, black);
            }
        }
        Paint normal = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(scaled, cx, cy, normal);
        scaled.recycle();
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