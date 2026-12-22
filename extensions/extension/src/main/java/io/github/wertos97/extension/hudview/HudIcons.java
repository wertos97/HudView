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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds enlarged, black-outlined versions of Waze's small permanent-hazard
 * map marker icons at runtime (no bundled image assets). The transformed PNGs
 * are written into Waze's local skin directory while HUD mode is active; Waze's
 * resource manager prefers local skin files over APK assets. Originals are
 * restored simply by deleting those generated files on HUD exit.
 */
final class HudIcons {
    private static final String TAG = "HudView";
    private static final String ASSET_DIR = "res/skins/default/";
    private static final String PREFIX = "permanent_hazard_";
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
                if (name != null && name.startsWith(PREFIX) && name.endsWith(".png")) {
                    names.add(name);
                }
            }
            for (String name : names) {
                Bitmap src = null;
                Bitmap out = null;
                try (InputStream in = app.getAssets().open(ASSET_DIR + name)) {
                    src = BitmapFactory.decodeStream(in);
                    if (src == null) continue;
                    out = transform(src);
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
            Log.i(TAG, "HUD hazard icons generated: " + written);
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
                if (f != null && f.isFile() && f.getName().startsWith(PREFIX) && f.getName().endsWith(".png")) {
                    if (f.delete()) deleted++;
                }
            }
            if (deleted > 0) Log.i(TAG, "HUD hazard icons cleared: " + deleted);
        } catch (Throwable t) {
            Log.e(TAG, "HudIcons.clear failed", t);
        }
    }

    private static Bitmap transform(Bitmap src) {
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
        int size = Math.min(w, h);
        float outline = Math.max(1.5f, size * OUTLINE_FRACTION);
        float target = size * OUTER_FRACTION - 2f * outline;
        float scale = target / Math.max(bw, bh);
        int sw = Math.max(1, Math.round(bw * scale));
        int sh = Math.max(1, Math.round(bh * scale));
        Bitmap crop = Bitmap.createBitmap(src, minX, minY, bw, bh);
        Bitmap scaled = Bitmap.createScaledBitmap(crop, sw, sh, true);
        if (scaled != crop) crop.recycle();
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint black = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        black.setColorFilter(new PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN));
        float cx = (w - sw) * 0.5f;
        float cy = (h - sh) * 0.5f;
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
