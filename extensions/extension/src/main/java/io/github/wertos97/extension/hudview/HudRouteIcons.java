package io.github.wertos97.extension.hudview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Draws enlarged HUD map icons on top of Waze's native map. The permanent hazards,
 * traffic lights, railroad crossings and cameras are rendered by Waze's Godot map
 * layer as fixed-size 3D scenes from its own PCK; their PNG skin textures are not used
 * there. We poll Waze's own on-route realtime-alerts list (it contains the tile
 * insight alerts with coordinates and icon names) and paint transformed 200% PNG icons
 * from Waze's skin assets at the projected map coordinates.
 */
final class HudRouteIcons {
    private static final String TAG = "HudView";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<Integer> TYPES = new HashSet<>();
    private static final Object LOCK = new Object();

    static {
        // RtAlertItem.Type values: cameras, permanent hazards, tile insights and report pins.
        int[] types = {1, 2, 5, 7, 10, 12, 16, 19, 20, 21, 23, 24, 25, 26, 1000};
        for (int t : types) TYPES.add(t);
    }

    private static volatile boolean running;
    private static Context appContext;
    private static Object manager;
    private static Object callbackProxy;
    private static Method requestMethod;
    private static boolean inFlight;
    private static long inFlightSinceMs;
    private static volatile List<Item> items = Collections.emptyList();
    private static final Map<String, Bitmap> bitmaps = new HashMap<>();
    private static final Map<String, Float> contentBottomRatios = new HashMap<>();
    private static final Set<String> logged = new HashSet<>();
    private static int lastLoggedCount = -1;
    private static final java.util.concurrent.atomic.AtomicLong VERSION =
            new java.util.concurrent.atomic.AtomicLong();

    private HudRouteIcons() {
    }

    private static final class Item {
        final double lat;
        final double lon;
        final String asset;
        final int type;
        final String icon;

        Item(double lat, double lon, String asset, int type, String icon) {
            this.lat = lat;
            this.lon = lon;
            this.asset = asset;
            this.type = type;
            this.icon = icon;
        }
    }

    static long version() {
        return VERSION.get();
    }

    static void start(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            appContext = context.getApplicationContext();
            running = true;
            inFlight = false;
            logged.clear();
            lastLoggedCount = -1;
            clearBitmapsLocked();
        }
        VERSION.incrementAndGet();
    }

    static void stop() {
        synchronized (LOCK) {
            running = false;
            inFlight = false;
            items = Collections.emptyList();
            clearBitmapsLocked();
            appContext = null;
        }
        VERSION.incrementAndGet();
    }

    static void requestRefresh() {
        if (!running) return;
        final Context ctx;
        synchronized (LOCK) {
            ctx = appContext;
        }
        if (ctx == null) return;
        try {
            Object mgr = ensureManager();
            if (mgr == null) return;
            synchronized (LOCK) {
                if (!running) return;
                long now = System.currentTimeMillis();
                if (inFlight && now - inFlightSinceMs < 3000L) return;
                inFlight = true;
                inFlightSinceMs = now;
            }
            requestMethod.invoke(mgr, callbackProxy);
        } catch (Throwable t) {
            synchronized (LOCK) {
                inFlight = false;
            }
            Log.w(TAG, "route alert request failed", t);
        }
    }

    private static Object ensureManager() throws Exception {
        if (manager != null) return manager;
        Class<?> mgrCls = Class.forName("com.waze.rtalerts.RtAlertsOnRouteNativeManager");
        Class<?> locator = Class.forName("d.c.a.d");
        Object mgr = null;
        try {
            mgr = locator.getMethod("e", Class.class).invoke(null, mgrCls);
        } catch (Throwable ignored) {
        }
        if (mgr == null) {
            try {
                mgr = locator.getMethod("f", Class.class).invoke(null, mgrCls);
            } catch (Throwable ignored) {
            }
        }
        if (mgr == null) return null;
        Class<?> callbackCls = Class.forName("g.h.a.l");
        Method b = mgrCls.getMethod("b", callbackCls);
        b.setAccessible(true);
        callbackProxy = Proxy.newProxyInstance(callbackCls.getClassLoader(), new Class<?>[]{callbackCls},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("invoke".equals(name) && args != null && args.length == 1) {
                            handleAlertList(args[0]);
                            return null;
                        }
                        if ("toString".equals(name)) return "HudRouteAlertsCallback";
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        if ("equals".equals(name)) return proxy == (args == null ? null : args[0]);
                        return defaultValue(method.getReturnType());
                    }
                });
        requestMethod = b;
        manager = mgr;
        return manager;
    }

    private static void handleAlertList(Object listObj) {
        synchronized (LOCK) {
            inFlight = false;
        }
        try {
            if (listObj == null) return;
            Context ctx;
            synchronized (LOCK) {
                if (!running) return;
                ctx = appContext;
            }
            if (ctx == null) return;
            Object rawList = invoke(listObj, "getRtAlertItemList");
            if (!(rawList instanceof List)) return;
            List<Item> next = new ArrayList<>();
            for (Object raw : (List<?>) rawList) {
                if (raw == null) continue;
                Item item = parseItem(ctx, raw);
                if (item != null) next.add(item);
            }
            synchronized (LOCK) {
                if (!running) return;
                items = Collections.unmodifiableList(next);
                VERSION.incrementAndGet();
                if (next.size() != lastLoggedCount) {
                    lastLoggedCount = next.size();
                    Log.i(TAG, "route icons active: " + next.size());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "route alert parse failed", t);
        }
    }

    private static Item parseItem(Context ctx, Object raw) {
        try {
            int type = invokeInt(raw, "getTypeValue");
            boolean onRoute = invokeBool(raw, "getIsAlertOnRoute");
            String icon = invokeString(raw, "getIcon");
            String imageId = invokeString(raw, "getImageId");
            String title = invokeString(raw, "getTitle");
            int latRaw = invokeInt(raw, "getLatitude");
            int lonRaw = invokeInt(raw, "getLongitude");
            int sx = invokeInt(raw, "getScreenX");
            int sy = invokeInt(raw, "getScreenY");
            double lat = latRaw / 1000000.0;
            double lon = lonRaw / 1000000.0;
            boolean validPos = !(latRaw == 0 && lonRaw == 0)
                    && lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0;
            List<String> candidates = (validPos && TYPES.contains(type))
                    ? candidates(icon, imageId, title, type) : new ArrayList<>();
            String asset = null;
            Bitmap bmp = null;
            synchronized (LOCK) {
                for (String candidate : candidates) {
                    if (bitmaps.containsKey(candidate)) {
                        asset = candidate;
                        bmp = bitmaps.get(candidate);
                        break;
                    }
                }
            }
            if (asset == null) {
                for (String candidate : candidates) {
                    Bitmap loaded = HudIcons.transformedAsset(ctx, candidate);
                    if (loaded != null) {
                        synchronized (LOCK) {
                            if (!running) {
                                loaded.recycle();
                                return null;
                            }
                            Bitmap existing = bitmaps.get(candidate);
                            if (existing == null) {
                                bitmaps.put(candidate, loaded);
                                contentBottomRatios.put(candidate, contentBottomRatio(loaded));
                                bmp = loaded;
                            } else {
                                loaded.recycle();
                                bmp = existing;
                            }
                            asset = candidate;
                        }
                        break;
                    }
                }
            }
            String sig = type + "|" + icon + "|" + imageId + "|" + title + "|" + latRaw
                    + "|" + lonRaw + "|" + onRoute + "|" + validPos + "|" + asset;
            boolean logIt = false;
            synchronized (LOCK) {
                if (logged.add(sig) && logged.size() <= 120) logIt = true;
            }
            if (logIt) {
                Log.i(TAG, "route alert icon type=" + type + " onRoute=" + onRoute
                        + " icon=" + icon + " imageId=" + imageId + " title=" + title
                        + " latRaw=" + latRaw + " lonRaw=" + lonRaw
                        + " screen=" + sx + "," + sy + " asset=" + asset);
            }
            if (!validPos || asset == null || bmp == null) return null;
            return new Item(lat, lon, asset, type, icon);
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<String> candidates(String icon, String imageId, String title, int type) {
        List<String> out = new ArrayList<>();
        String lower = ((icon == null ? "" : icon) + " " + (imageId == null ? "" : imageId)
                + " " + (title == null ? "" : title)).toLowerCase(Locale.ROOT);
        boolean directSkinName = lower.startsWith("rm_") || lower.startsWith("bigpin_")
                || lower.startsWith("smallpin_") || lower.startsWith("tinypin_")
                || lower.startsWith("permanent_hazard_");
        if (directSkinName) {
            addCandidate(out, icon);
            addCandidate(out, imageId);
        }
        if (lower.contains("rail")) {
            out.add("rm_railroad");
            out.add("bigpin_railroad");
        }
        if (lower.contains("traffic") && lower.contains("light")) {
            out.add("bigpin_traffic_light");
            out.add("rm_red_light_cam");
        }
        if (lower.contains("red_light") || lower.contains("redlight")) {
            out.add("rm_red_light_cam");
            out.add("bigpin_red_light_camera");
            out.add("bigpin_red_light_and_speed_camera");
        }
        if (lower.contains("dummy")) {
            out.add("rm_dummy_speed_cam");
            out.add("bigpin_dummy_camera");
        }
        if (lower.contains("speed") && lower.contains("cam")) {
            out.add("rm_speed_cam");
            out.add("bigpin_speed_camera");
        }
        if (lower.contains("cam")) {
            out.add("rm_speed_cam");
            out.add("bigpin_speed_camera");
            out.add("rm_red_light_cam");
            out.add("bigpin_red_light_camera");
        }
        if (lower.contains("toll")) {
            out.add("permanent_hazard_toll_booth");
            out.add("bigpin_hazard");
        }
        if (lower.contains("school")) {
            out.add("permanent_hazard_school_zone");
        }
        if (lower.contains("speed_bump") || lower.contains("speed bump") || lower.contains("speedbump")) {
            out.add("permanent_hazard_speed_bumps");
        }
        if (lower.contains("danger") && lower.contains("curve")) {
            out.add("permanent_hazard_dangerous_curves");
        }
        if (lower.contains("hazard") || lower.contains("permanent")) {
            out.add("bigpin_hazard");
            out.add("permanent_hazard_speed_bumps");
        }
        switch (type) {
            case 1:
                out.add("bigpin_police");
                out.add("smallpin_police");
                break;
            case 2:
                out.add("bigpin_accident");
                break;
            case 5:
            case 21:
            case 25:
                out.add("bigpin_hazard");
                break;
            case 7:
                out.add("bigpin_hazard_construction");
                out.add("bigpin_hazard");
                break;
            case 10:
                out.add("rm_speed_cam");
                out.add("bigpin_speed_camera");
                break;
            case 12:
            case 16:
            case 23:
                out.add("bigpin_closure");
                break;
            case 19:
                out.add("bigpin_blocked_lane");
                break;
            case 20:
                out.add("bigpin_bad_weather");
                break;
            case 24:
                out.add("bigpin_personal_safety_a");
                break;
            case 26:
                out.add("bigpin_animal");
                break;
            default:
                break;
        }
        // Tile insights must resolve by their own mapped skin asset; do not let all
        // unknown tile insights fall back to a shared report/alert icon.
        if (type != 1000 || out.isEmpty()) {
            addCandidate(out, icon);
            addCandidate(out, imageId);
        }
        return out;
    }

    private static void addCandidate(List<String> out, String raw) {
        if (raw == null) return;
        String s = raw.trim();
        if (s.isEmpty()) return;
        if (s.endsWith(".png")) s = s.substring(0, s.length() - 4);
        int at = s.lastIndexOf('@');
        if (at > 0 && s.endsWith("x")) s = s.substring(0, at);
        if (!s.isEmpty() && !out.contains(s)) out.add(s);
    }

    /** Draws the enlarged icons for the current viewport. Called from the HUD overlay view. */
    static void draw(Canvas canvas, HudMapCamera camera, int width, int height, float density, Paint paint) {
        List<Item> list = items;
        if (list.isEmpty() || camera == null || width <= 0 || height <= 0) return;
        float[] projected = new float[2];
        RectF dst = new RectF();
        float scale = density / 3f;
        for (Item item : list) {
            if (!camera.project(item.lat, item.lon, projected)) continue;
            float u = projected[0];
            float v = projected[1];
            if (!Float.isFinite(u) || !Float.isFinite(v)
                    || u < -0.2f || u > 1.2f || v < -0.2f || v > 1.2f) continue;
            Bitmap bmp;
            float bottomRatio;
            synchronized (LOCK) {
                bmp = bitmaps.get(item.asset);
                Float ratio = contentBottomRatios.get(item.asset);
                bottomRatio = ratio == null ? 1f : ratio;
            }
            if (bmp == null || bmp.isRecycled()) continue;
            float x = u * width;
            float y = v * height;
            float dw = bmp.getWidth() * scale;
            float dh = bmp.getHeight() * scale;
            // Waze map pins/tile insights are anchored at their bottom edge on the road point.
            float contentBottom = bottomRatio * bmp.getHeight() * scale;
            float left = x - dw * 0.5f;
            float top = y - contentBottom;
            dst.set(left, top, left + dw, top + dh);
            canvas.drawBitmap(bmp, null, dst, paint);
        }
    }

    private static float contentBottomRatio(Bitmap bmp) {
        try {
            int width = bmp.getWidth();
            int height = bmp.getHeight();
            int[] row = new int[width];
            for (int y = height - 1; y >= 0; y--) {
                bmp.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    if ((row[x] >>> 24) > 8) return (y + 1f) / height;
                }
            }
        } catch (Throwable ignored) {
        }
        return 1f;
    }

    private static void clearBitmapsLocked() {
        // Let GC release them; recycling here could race with an in-progress overlay draw.
        bitmaps.clear();
        contentBottomRatios.clear();
    }

    private static Object invoke(Object obj, String name) throws Exception {
        Method m = findMethod(obj, name);
        if (m == null) return null;
        return m.invoke(obj);
    }

    private static int invokeInt(Object obj, String name) {
        try {
            Method m = findMethod(obj, name);
            if (m == null) return 0;
            Object v = m.invoke(obj);
            return v instanceof Number ? ((Number) v).intValue() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean invokeBool(Object obj, String name) {
        try {
            Method m = findMethod(obj, name);
            if (m == null) return false;
            Object v = m.invoke(obj);
            return v instanceof Boolean && (Boolean) v;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String invokeString(Object obj, String name) {
        try {
            Method m = findMethod(obj, name);
            if (m == null) return null;
            Object v = m.invoke(obj);
            return v == null ? null : v.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Object obj, String name) {
        try {
            return obj.getClass().getMethod(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == byte.class) return Byte.valueOf((byte) 0);
        if (type == short.class) return Short.valueOf((short) 0);
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == float.class) return Float.valueOf(0f);
        if (type == double.class) return Double.valueOf(0d);
        if (type == char.class) return Character.valueOf((char) 0);
        return null;
    }
}
