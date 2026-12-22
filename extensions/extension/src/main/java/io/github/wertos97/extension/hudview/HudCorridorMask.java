package io.github.wertos97.extension.hudview;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;

/**
 * Soft black mask above the native map surface. Side roads near the route stay
 * visible; away from the route the mask fades them out and keeps the HUD view
 * clean. The corridor is projected from the native Waze route polyline through
 * the map viewport homography captured from Waze's own map camera callback.
 */
final class HudCorridorMask {
    private static final String TAG = "HudView";
    private static final long UPDATE_MS = 80L;
    private static final int MASK_COLOR = 0xD9000000;
    private static final int STROKE_ALPHA = 90;
    private static final float[] PASS_DIAMETERS_DP = {140f, 180f, 220f, 260f, 300f, 340f, 380f};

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
        private final Path routePath = new Path();
        private final float[] projected = new float[2];
        private final float density;
        private Bitmap maskBitmap;
        private Canvas maskCanvas;

        MaskView(Activity activity) {
            super(activity);
            density = activity.getResources().getDisplayMetrics().density;
            clearPaint.setStyle(Paint.Style.STROKE);
            clearPaint.setStrokeCap(Paint.Cap.ROUND);
            clearPaint.setStrokeJoin(Paint.Join.ROUND);
            clearPaint.setColor(Color.BLACK);
            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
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
            HudRouteIcons.draw(canvas, camera, w, h, density, drawPaint);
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
