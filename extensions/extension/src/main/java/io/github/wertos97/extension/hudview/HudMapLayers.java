package io.github.wertos97.extension.hudview;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Temporarily overrides Waze map/config layers while HUD mode is active:
 * other Wazers, sponsored/ad pins, parking suggestion pins and approaching
 * permanent-hazard alert ripples. Original values are persisted in
 * hudview_runtime and restored on exit or after a crash (once Koin/config is ready).
 */
final class HudMapLayers {
    private static final String TAG = "HudView";
    private static final String PREFS = "hudview_runtime";
    private static final String KEY_ACTIVE = "maplayers_active_v2";

    private static final int TYPE_BOOL = 1;
    private static final int TYPE_LONG = 2;

    private static final class Override {
        final String name;
        final int type;
        final boolean boolValue;
        final long longValue;

        Override(String name, boolean value) {
            this.name = name;
            this.type = TYPE_BOOL;
            this.boolValue = value;
            this.longValue = 0L;
        }

        Override(String name, long value) {
            this.name = name;
            this.type = TYPE_LONG;
            this.boolValue = false;
            this.longValue = value;
        }
    }

    private static final Override[] OVERRIDES = {
            new Override("CONFIG_VALUE_MAP_SHOW_OTHER_WAZERS", false),
            // Sponsored / promoted map pins.
            new Override("CONFIG_VALUE_GOOGLE_ADS_FEATURE_ENABLED", false),
            new Override("CONFIG_VALUE_GOOGLE_ADS_FAKE_ADS_ENABLED", false),
            new Override("CONFIG_VALUE_GOOGLE_ADS_DISCOVERY_PINS_ENABLED", false),
            new Override("CONFIG_VALUE_GOOGLE_ADS_MAX_CONCURRENT_PINS", 0L),
            // Off-route roadworks and other map report/disruption pins.
            new Override("CONFIG_VALUE_MAP_SHOW_ROAD_CONSTRUCTION", false),
            new Override("CONFIG_VALUE_MAP_SHOW_CLOSURES", false),
            new Override("CONFIG_VALUE_MAP_SHOW_ACCIDENTS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_HAZARDS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_ANIMAL", false),
            new Override("CONFIG_VALUE_MAP_SHOW_BLOCKED_LANES", false),
            new Override("CONFIG_VALUE_MAP_SHOW_CHIT_CHATS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_PERSONAL_SAFETY", false),
            new Override("CONFIG_VALUE_MAP_SHOW_POLICE", false),
            new Override("CONFIG_VALUE_MAP_SHOW_POLICE_MOBILE_CAMERA", false),
            new Override("CONFIG_VALUE_MAP_SHOW_SPEED_CAMS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_SPEED_AND_RED_LIGHT_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_RED_LIGHT_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_MOBILE_PHONE_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_BUS_LANE_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_CARPOOL_LANE_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_HOV_LANE_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_NOISE_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_SAFE_DISTANCE_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_SEATBELT_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_STOP_SIGN_CAMERAS", false),
            new Override("CONFIG_VALUE_MAP_SHOW_TRAFFIC_JAMS_ICONS", false),
            // Parking suggestion pins near the destination.
            new Override("CONFIG_VALUE_SUGGEST_PARKING_MAX_RESULTS", 0L),
            new Override("CONFIG_VALUE_SUGGEST_PARKING_PINS_APPROACH_METERS", 0L),
            new Override("CONFIG_VALUE_SUGGEST_PARKING_PINS_INNER_RADIUS_METERS", 0L),
            new Override("CONFIG_VALUE_SUGGEST_PARKING_PINS_INNER_MIN_RESULTS", 0L),
            // Approaching permanent-hazard alert glow/ripple in HUD view.
            new Override("CONFIG_VALUE_ALERTS_NEARING_TRIGGER_DISTANCE", 0L),
            new Override("CONFIG_VALUE_ALERTS_PERMANENT_HAZARD_ALERT_DISTANCE", 0L),
            new Override("CONFIG_VALUE_ALERTS_PERMANENT_HAZARD_ALERT_ACTIVATE_SILENTLY", true),
            new Override("CONFIG_VALUE_ALERTS_WARNING_GRADIENT_INDICATION_ENABLED", false),
    };

    private HudMapLayers() {
    }

    static synchronized void enter(Context context) {
        try {
            SharedPreferences prefs = prefs(context);
            if (prefs == null) return;
            SharedPreferences.Editor edit = prefs.edit();
            boolean any = false;
            for (Override o : OVERRIDES) {
                try {
                    Object key = configKey(o.name);
                    if (key == null) continue;
                    String prefKey = prefKey(o.name);
                    if (o.type == TYPE_BOOL) {
                        if (!prefs.contains(prefKey)) {
                            edit.putBoolean(prefKey, (Boolean) readConfig(key));
                        }
                        if (writeConfig(key, Boolean.valueOf(o.boolValue), Boolean.class)) any = true;
                    } else {
                        if (!prefs.contains(prefKey)) {
                            edit.putLong(prefKey, (Long) readConfig(key));
                        }
                        if (writeConfig(key, Long.valueOf(o.longValue), Long.class)) any = true;
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "map config override failed for " + o.name, t);
                }
            }
            if (any) edit.putBoolean(KEY_ACTIVE, true);
            edit.apply();
            Log.i(TAG, "map config overrides applied: " + any);
        } catch (Throwable t) {
            Log.e(TAG, "HudMapLayers.enter failed", t);
        }
    }

    static synchronized void restoreIfNeeded(Context context) {
        try {
            SharedPreferences prefs = prefs(context);
            if (prefs == null || !prefs.getBoolean(KEY_ACTIVE, false)) return;
            SharedPreferences.Editor edit = prefs.edit();
            int restored = 0;
            for (Override o : OVERRIDES) {
                try {
                    String prefKey = prefKey(o.name);
                    if (!prefs.contains(prefKey)) continue;
                    Object key = configKey(o.name);
                    if (key == null) continue;
                    if (o.type == TYPE_BOOL) {
                        if (writeConfig(key, Boolean.valueOf(prefs.getBoolean(prefKey, false)), Boolean.class)) {
                            edit.remove(prefKey);
                            restored++;
                        }
                    } else {
                        if (writeConfig(key, Long.valueOf(prefs.getLong(prefKey, 0L)), Long.class)) {
                            edit.remove(prefKey);
                            restored++;
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "map config restore failed for " + o.name, t);
                }
            }
            edit.remove(KEY_ACTIVE).apply();
            Log.i(TAG, "map config overrides restored: " + restored);
        } catch (Throwable t) {
            Log.e(TAG, "HudMapLayers.restore failed", t);
        }
    }

    private static String prefKey(String name) {
        return "mp2_" + name;
    }

    private static Object configKey(String name) throws Exception {
        Class<?> values = Class.forName("com.waze.config.ConfigValues");
        return values.getField(name).get(null);
    }

    private static Object readConfig(Object key) throws Exception {
        return key.getClass().getMethod("b").invoke(key);
    }

    private static boolean writeConfig(Object key, Object value, Class<?> paramType) {
        try {
            try {
                key.getClass().getMethod("d", paramType).invoke(key, value);
            } catch (NoSuchMethodException missing) {
                key.getClass().getMethod("d", Object.class).invoke(key, value);
            }
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "config write failed for " + key, t);
            return false;
        }
    }

    private static SharedPreferences prefs(Context context) {
        if (context == null) return null;
        try {
            return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            return null;
        }
    }
}
