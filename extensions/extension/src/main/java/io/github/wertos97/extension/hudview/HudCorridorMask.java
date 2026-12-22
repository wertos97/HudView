package io.github.wertos97.extension.hudview;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;

import java.util.ArrayList;
import java.util.List;

/**
 * Soft black mask above the native map surface. Side roads near the route stay
 * visible; away from the route the mask fades them out and keeps the HUD view
 * clean. The corridor is projected from the native Waze route polyline through
 * the map viewport homography captured from Waze's own map camera callback.
 */
final class HudCorridorMask {
    private static final String TAG = "HudView";
    private static final long UPDATE_MS = 50L;
    private static final int MASK_COLOR = 0xD9000000;
    private static final int STROKE_ALPHA = 90;
    private static final float[] PASS_DIAMETERS_DP = {140f, 180f, 220f, 260f, 300f, 340f, 380f};
    private static final float TRAFFIC_STROKE_DP = 32f;
    private static final float ROUTE_CUT_DP = 20f;
    private static final float PULSE_PERIOD_DP = 150f;
    private static final float PULSE_SPEED_DP_PER_SEC = 38f;
    private static final float[] PULSE_DASH_DP = {85f, 60f, 35f};
    private static final float[] PULSE_GAP_DP = {65f, 90f, 115f};
    private static final int[] PULSE_ALPHA = {28, 38, 48};

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static PopupWindow popup;
    private static MaskView view;
    private static boolean visible;

    private static final Runnable UPDATE = new Runnable() {
        @Override
        public void run() {
            if (!visible || view == null) return;
            try {
                view.invalidate();
            } catch (Throwable ignored) {
            }
            MAIN.postDelayed(this, UPDATE_MS);
        }
    };

    private HudCorridorMask() {
    }

    static void show(Activity activity) {
        if (activity == null) return;
        dismiss();
        try {
            MaskView maskView = new MaskView(activity);
            PopupWindow window = new PopupWindow(maskView,
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, false);
            window.setTouchable(false);
            window.setOutsideTouchable(false);
            window.setFocusable(false);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setAnimationStyle(0);
            window.setClippingEnabled(false);
            window.showAtLocation(activity.getWindow().getDecorView(), Gravity.NO_GRAVITY, 0, 0);
            popup = window;
            view = maskView;
            visible = true;
            MAIN.removeCallbacks(UPDATE);
            MAIN.post(UPDATE);
            Log.i(TAG, "corridor mask shown");
        } catch (Throwable t) {
            Log.e(TAG, "corridor mask show failed", t);
            dismiss();
        }
    }

    static void setVisible(boolean show) {
        visible = show;
        try {
            if (view != null) view.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
        } catch (Throwable ignored) {
        }
        if (show) {
            MAIN.removeCallbacks(UPDATE);
            MAIN.post(UPDATE);
        } else {
            MAIN.removeCallbacks(UPDATE);
        }
    }

    static void dismiss() {
        visible = false;
        MAIN.removeCallbacks(UPDATE);
        try {
            if (popup != null) popup.dismiss();
        } catch (Throwable ignored) {
        }
        popup = null;
        view = null;
    }

    private static final class MaskView extends View {
        private final Paint drawPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint clearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pulsePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pulseCutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path routePath = new Path();
        private final List<Path> jamPaths = new ArrayList<>();
        private final float[] projected = new float[2];
        private final float density;
        private Bitmap maskBitmap;
        private Canvas maskCanvas;
        private Bitmap pulseBitmap;
        private Canvas pulseCanvas;

        MaskView(Activity activity) {
            super(activity);
            density = activity.getResources().getDisplayMetrics().density;
            clearPaint.setStyle(Paint.Style.STROKE);
            clearPaint.setStrokeCap(Paint.Cap.ROUND);
            clearPaint.setStrokeJoin(Paint.Join.ROUND);
            clearPaint.setColor(Color.BLACK);
            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
            pulsePaint.setStyle(Paint.Style.STROKE);
            pulsePaint.setStrokeCap(Paint.Cap.ROUND);
            pulsePaint.setStrokeWidth(TRAFFIC_STROKE_DP * density);
            pulseCutPaint.setStyle(Paint.Style.STROKE);
            pulseCutPaint.setStrokeCap(Paint.Cap.ROUND);
            pulseCutPaint.setStrokeJoin(Paint.Join.ROUND);
            pulseCutPaint.setStrokeWidth(ROUTE_CUT_DP * density);
            pulseCutPaint.setColor(Color.BLACK);
            pulseCutPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            NavStore.Snapshot snapshot = NavStore.get().snapshot();
            RouteData route = snapshot.route;
            HudMapCamera camera = HudMapCamera.get();
            if (route == null || route.pts.size() < 2 || !camera.hasMatrix()) return;
            buildPath(route, camera, w, h);
            if (routePath.isEmpty()) return;

            int bw = Math.max(1, w / 3);
            int bh = Math.max(1, h / 3);
            if (maskBitmap == null || maskBitmap.getWidth() != bw || maskBitmap.getHeight() != bh) {
                maskBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                maskCanvas = new Canvas(maskBitmap);
            }
            maskCanvas.save();
            maskCanvas.drawColor(MASK_COLOR);
            maskCanvas.scale(bw / (float) w, bh / (float) h);
            for (float diameterDp : PASS_DIAMETERS_DP) {
                clearPaint.setAlpha(STROKE_ALPHA);
                clearPaint.setStrokeWidth(diameterDp * density);
                maskCanvas.drawPath(routePath, clearPaint);
            }
            maskCanvas.restore();
            canvas.drawBitmap(maskBitmap, null, new RectF(0, 0, w, h), drawPaint);

            if (!route.spans.isEmpty()) {
                drawTrafficPulse(canvas, snapshot, route, camera, w, h);
            }
        }

        private void drawTrafficPulse(Canvas canvas, NavStore.Snapshot snapshot, RouteData route,
                                      HudMapCamera camera, int w, int h) {
            jamPaths.clear();
            int carIndex = -1;
            if (snapshot != null && snapshot.hasPosition()) {
                carIndex = nearestRouteIndex(route, snapshot.currentLat, snapshot.currentLon, 250.0);
            }
            for (RouteData.TrafficSpan span : route.spans) {
                if (span == null || span.pts.size() < 2) continue;
                // Below-moderate traffic keeps its native route color; only larger jams pulse.
                if (span.severity < 2) continue;
                double spanMeters = 0.0;
                for (int i = 1; i < span.pts.size(); i++) {
                    RouteData.Pt a = span.pts.get(i - 1);
                    RouteData.Pt b = span.pts.get(i);
                    spanMeters += Geo.distance(a.lat, a.lon, b.lat, b.lon);
                }
                // A whole-route span would put the moving overlay over the entire line and
                // makes the route look like it is jumping; keep the native jam color instead.
                if (route.totalMeters > 0.0 && spanMeters > route.totalMeters * 0.9) continue;
                Path path = new Path();
                boolean down = false;
                for (RouteData.Pt pt : span.pts) {
                    if (pt == null || !camera.project(pt.lat, pt.lon, projected)) {
                        down = false;
                        continue;
                    }
                    // Waze does not draw the native route behind the car; do not leave the
                    // moving pulse behind the arrow either. Keep only the road ahead.
                    if (carIndex >= 0) {
                        int ptIndex = nearestRouteIndex(route, pt.lat, pt.lon, 250.0);
                        if (ptIndex >= 0 && ptIndex <= carIndex) {
                            down = false;
                            continue;
                        }
                    }
                    float x = projected[0] * w;
                    float y = projected[1] * h;
                    if (!Float.isFinite(x) || !Float.isFinite(y)
                            || projected[0] < -0.5f || projected[0] > 1.5f
                            || projected[1] < -0.5f || projected[1] > 1.5f) {
                        down = false;
                        continue;
                    }
                    if (!down) {
                        path.moveTo(x, y);
                        down = true;
                    } else {
                        path.lineTo(x, y);
                    }
                }
                if (!path.isEmpty()) jamPaths.add(path);
            }
            if (jamPaths.isEmpty()) return;

            if (pulseBitmap == null || pulseBitmap.getWidth() != w || pulseBitmap.getHeight() != h) {
                pulseBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                pulseCanvas = new Canvas(pulseBitmap);
            }
            pulseCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);

            float periodPx = PULSE_PERIOD_DP * density;
            float travelled = (SystemClock.uptimeMillis() * PULSE_SPEED_DP_PER_SEC * density / 1000f) % periodPx;
            float phase = (periodPx - travelled) % periodPx;
            for (Path jamPath : jamPaths) {
                for (int i = 0; i < PULSE_DASH_DP.length; i++) {
                    float[] intervals = {PULSE_DASH_DP[i] * density, PULSE_GAP_DP[i] * density};
                    float centerOffset = (PULSE_DASH_DP[0] - PULSE_DASH_DP[i]) * 0.5f * density;
                    float layerPhase = (phase + centerOffset) % periodPx;
                    pulsePaint.setColor(Color.argb(PULSE_ALPHA[i], 0, 0, 0));
                    pulsePaint.setPathEffect(new DashPathEffect(intervals, layerPhase));
                    pulsePaint.setStrokeWidth(TRAFFIC_STROKE_DP * density);
                    pulseCanvas.drawPath(jamPath, pulsePaint);
                }
            }
            pulsePaint.setPathEffect(null);
            pulseCanvas.drawPath(routePath, pulseCutPaint);
            canvas.drawBitmap(pulseBitmap, 0f, 0f, drawPaint);
        }

        private static int nearestRouteIndex(RouteData route, double lat, double lon, double maxMeters) {
            int best = -1;
            double bestDistance = maxMeters;
            for (int i = 0; i < route.pts.size(); i++) {
                RouteData.Pt pt = route.pts.get(i);
                double d = Geo.distance(lat, lon, pt.lat, pt.lon);
                if (d <= bestDistance) {
                    bestDistance = d;
                    best = i;
                }
            }
            return best;
        }

        private void buildPath(RouteData route, HudMapCamera camera, int w, int h) {
            routePath.reset();
            int n = route.pts.size();
            int step = Math.max(1, n / 600);
            boolean down = false;
            for (int i = 0; i < n; i += step) {
                RouteData.Pt pt = route.pts.get(i);
                if (!camera.project(pt.lat, pt.lon, projected)) {
                    down = false;
                    continue;
                }
                float x = projected[0] * w;
                float y = projected[1] * h;
                if (!Float.isFinite(x) || !Float.isFinite(y)
                        || projected[0] < -0.5f || projected[0] > 1.5f
                        || projected[1] < -0.5f || projected[1] > 1.5f) {
                    down = false;
                    continue;
                }
                if (!down) {
                    routePath.moveTo(x, y);
                    down = true;
                } else {
                    routePath.lineTo(x, y);
                }
            }
        }
    }
}
