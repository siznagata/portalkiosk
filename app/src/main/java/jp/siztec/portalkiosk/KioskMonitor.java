package jp.siztec.portalkiosk;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

final class KioskMonitor implements SensorEventListener {
    private static final long REPORT_MS = 30_000;
    private static final long SCREEN_REPORT_MIN_MS = 21_000;
    private static final long SLEEP_TRANSITION_MS = 90_000;
    private static final long FACE_DOWN_MS = 30_000;
    private static final long SENSOR_GAP_MS = 2_000;
    /**
     * 普段（直近10分の明るさの中央値）がこの値以上のとき、その75%未満への低下も「覆われている」とみなす。
     * 実測：薄い紙1枚で 1092lux → 687lux（約63%）。最大値ではなく中央値を使い、一瞬の強い光に引きずられないようにする。
     */
    private static final float BASELINE_MIN_LUX = 30f;
    private static final float BASELINE_RATIO = 0.75f;
    private static final int BASELINE_MIN_SAMPLES = 5;
    private static final long BASELINE_WINDOW_MS = 10 * 60_000;
    private static final long COVERED_MS = 45_000;
    private static final long CLEAR_MS = 60_000;
    private static final Object SEQUENCE_LOCK = new Object();

    private final Context context;
    private final PowerManager.WakeLock wakeLock;
    private final PowerManager.WakeLock transitionWakeLock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final SensorManager sensors;
    private long lastSensorAt = -1;
    private long faceDownSince = -1;
    /** 管理画面の「明るさの基準をリセット」の要求。次の判定で、いまの明るさを普段の基準にし直す。 */
    static volatile boolean resetLightRequested;
    private long darkSince = -1;
    /** 覆われた状態から明るさが戻り始めた時刻。戻った状態が続くまで解除しない（出入りの繰り返しを防ぐ）。 */
    private long brightSince = -1;
    private boolean lightKnown;
    private float lastLux;
    /** 直近の明るさの記録（時刻, lux）。薄い紙のように光が透ける覆いは、普段の明るさからの低下で見分ける。 */
    private final java.util.ArrayDeque<float[]> luxHistory = new java.util.ArrayDeque<>();
    private int angle;
    private boolean accelerometer;
    private boolean validSensor;
    private double filteredX, filteredY, filteredZ;
    private String sensorRegistration;
    private boolean busy;
    private boolean screenReportPending;
    private long lastReportFinishedAt = -SCREEN_REPORT_MIN_MS;
    private boolean closed;
    /** 更新の指示に対し、すでに最新で更新しなかった指示のID。結果に「すでに最新」を添える。 */
    static volatile String upToDateCommandId;
    private String resultId;
    private boolean result;
    private String resultUrl;
    private final Runnable tick = this::report;
    private final BroadcastReceiver screenChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction()) && KioskPolicy.isDeviceOwner(context)) {
                transitionWakeLock.acquire(SLEEP_TRANSITION_MS);
            } else if (transitionWakeLock.isHeld()) {
                transitionWakeLock.release();
            }
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) startLightSensor();
            reportScreenChange();
        }
    };

    KioskMonitor(Context context) {
        this.context = context;
        sensors = context.getSystemService(SensorManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "portalkiosk:telemetry");
        wakeLock.setReferenceCounted(false);
        transitionWakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "portalkiosk:sleep-transition");
        transitionWakeLock.setReferenceCounted(false);
    }

    void start() {
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(screenChanges, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(screenChanges, filter);
        }
        startLightSensor();
        handler.post(tick);
    }

    /** 明るさセンサーを（再）登録する。画面を点けた直後に、現在の明るさを取り直すため。 */
    private void startLightSensor() {
        darkSince = -1;
        lightKnown = false;
        luxHistory.clear();
        if (sensors == null) return;
        Sensor light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT);
        if (light == null) return;
        sensors.unregisterListener(this, light);
        sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL);
    }

    /** 画面が点灯していて、暗い状態が続いているとき true。センサーがない・値が未取得のときは null。 */
    private void applyLightReset() {
        if (!resetLightRequested) return;
        resetLightRequested = false;
        darkSince = -1;
        brightSince = -1;
        luxHistory.clear();
        // いまの明るさを普段の基準にする（設置場所を変えた場合など）。
        long at = SystemClock.elapsedRealtime();
        for (int i = 0; i < BASELINE_MIN_SAMPLES; i++) luxHistory.addLast(new float[] {at, lastLux});
    }

    private Boolean covered(boolean faceDownNow, Boolean screenOn) {
        applyLightReset();
        if (!lightKnown || screenOn == null) return null;
        if (!screenOn || faceDownNow) return false;
        long now = SystemClock.elapsedRealtime();
        if (brightSince >= 0 && now - brightSince >= CLEAR_MS) {
            darkSince = -1;
            brightSince = -1;
        }
        return darkSince >= 0 && now - darkSince >= COVERED_MS;
    }

    void stop() {
        closed = true;
        context.unregisterReceiver(screenChanges);
        handler.removeCallbacks(tick);
        if (sensors != null) sensors.unregisterListener(this);
        if (wakeLock.isHeld()) wakeLock.release();
        if (transitionWakeLock.isHeld()) transitionWakeLock.release();
        worker.shutdownNow();
    }

    private void configureSensor(int degrees) {
        if (degrees == angle || degrees < 0 || degrees > 45) return;
        angle = degrees;
        lastSensorAt = -1;
        faceDownSince = -1;
        validSensor = false;
        if (sensors == null) return;
        // 明るさセンサーの登録は残し、向きのセンサーだけ登録し直す。
        sensors.unregisterListener(this, sensors.getDefaultSensor(Sensor.TYPE_GRAVITY));
        sensors.unregisterListener(this, sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER));
        if (angle == 0) return;
        Sensor source = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
        accelerometer = source == null;
        if (accelerometer) source = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (source != null) sensors.registerListener(this, source, SensorManager.SENSOR_DELAY_NORMAL);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_LIGHT) {
            lightKnown = true;
            float lux = event.values[0];
            lastLux = lux;
            applyLightReset();
            long at = SystemClock.elapsedRealtime();
            lastLux = lux;
            // 覆われている間は、普段の明るさの記録を更新・削除しない（解除されるまで基準を保つ）。
            float baseline = 0;
            if (luxHistory.size() >= BASELINE_MIN_SAMPLES) {
                float[] values = new float[luxHistory.size()];
                int index = 0;
                for (float[] entry : luxHistory) values[index++] = entry[1];
                java.util.Arrays.sort(values);
                baseline = values[values.length / 2];
            }
            // 絶対値（2lux未満）では判定しない。もともと暗い部屋は、日没や消灯で0luxになるだけで誤検知になるため、
            // 普段が十分明るい（30lux以上）端末の、普段からの急な低下だけを「覆われている」とみなす。
            boolean dark = baseline >= BASELINE_MIN_LUX && lux < baseline * BASELINE_RATIO;
            if (!dark) {
                if (darkSince >= 0 && at - darkSince >= COVERED_MS) {
                    // 覆われていると判定した後は、明るさが60秒戻り続けるまで解除しない。
                    if (brightSince < 0) brightSince = at;
                } else {
                    darkSince = -1;
                    brightSince = -1;
                    luxHistory.addLast(new float[] {at, lux});
                    while (!luxHistory.isEmpty() && at - luxHistory.peekFirst()[0] > BASELINE_WINDOW_MS) luxHistory.removeFirst();
                }
            } else {
                brightSince = -1;
                if (darkSince < 0) darkSince = at;
            }
            return;
        }
        long at = TimeUnit.NANOSECONDS.toMillis(event.timestamp);
        double x = event.values[0], y = event.values[1], z = event.values[2];
        if (angle == 0 || (lastSensorAt >= 0 && at <= lastSensorAt)) return;
        if (accelerometer) {
            double inputMagnitude = Math.sqrt(x * x + y * y + z * z);
            if (!Double.isFinite(inputMagnitude) || Math.abs(inputMagnitude - SensorManager.GRAVITY_EARTH) > 1.5) {
                validSensor = false;
                faceDownSince = -1;
                return;
            }
            double weight = validSensor && at - lastSensorAt <= SENSOR_GAP_MS ? 0.2 : 1;
            x = filteredX = filteredX * (1 - weight) + x * weight;
            y = filteredY = filteredY * (1 - weight) + y * weight;
            z = filteredZ = filteredZ * (1 - weight) + z * weight;
        }
        double magnitude = Math.sqrt(x * x + y * y + z * z);
        validSensor = Double.isFinite(magnitude) && magnitude > 0;
        boolean downward = validSensor && -z / magnitude >= Math.cos(Math.toRadians(angle));
        if (!downward) faceDownSince = -1;
        else if (faceDownSince < 0 || at - lastSensorAt > SENSOR_GAP_MS) faceDownSince = at;
        lastSensorAt = at;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        if (sensor.getType() == Sensor.TYPE_LIGHT) return;
        if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
            lastSensorAt = -1;
            faceDownSince = -1;
            validSensor = false;
        }
    }

    private Boolean faceDown(long now) {
        if (!validSensor || angle == 0 || lastSensorAt < 0 || now - lastSensorAt > SENSOR_GAP_MS) return null;
        return faceDownSince >= 0 && lastSensorAt - faceDownSince >= FACE_DOWN_MS;
    }

    static Uri origin(Uri url) {
        Uri.Builder origin = new Uri.Builder().scheme("https").authority(url.getHost());
        if (url.getPort() != -1 && url.getPort() != 443) origin.encodedAuthority(url.getEncodedAuthority());
        return origin.build();
    }

    private void reportScreenChange() {
        if (closed) return;
        if (busy) {
            screenReportPending = true;
            return;
        }
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, Math.max(500, lastReportFinishedAt + SCREEN_REPORT_MIN_MS - SystemClock.elapsedRealtime()));
    }

    private void report() {
        handler.postDelayed(tick, REPORT_MS);
        String url = Config.url(context);
        if (busy || !Config.isConfigured(context) || Config.validateUrl(url) != null) return;
        Uri source = Uri.parse(url);
        List<String> path = source.getPathSegments();
        if (source.getUserInfo() != null || source.getHost().isEmpty() || path.size() != 2
                || !(path.get(0).equals("s") || path.get(0).equals("signage"))
                || !path.get(1).matches("[A-Za-z0-9_-]{32,128}")) return;
        Uri server = origin(source);
        if (!url.equals(sensorRegistration)) {
            configureSensor(0);
            sensorRegistration = url;
        }
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) {
            wakeLock.acquire(120_000);
        } else if (wakeLock.isHeld()) {
            wakeLock.release();
        }
        MainActivity activity = KioskTelemetryService.activity();
        busy = true;
        android.webkit.ValueCallback<String> reportState = state -> {
            if (closed) return;
            if (!url.equals(Config.url(context))) {
                busy = false;
                return;
            }
            boolean sameActivity = KioskTelemetryService.activity() == activity;
            boolean wakeReady = sameActivity && activity != null && activity.canWakeSleepingBoard(server);
            JSONObject payload = sample(sameActivity ? state : "unknown", battery, wakeReady);
            String durableId = KioskOperationReceipt.id(context);
            Boolean durableResult = durableId == null ? null : KioskOperationReceipt.outcome(context);
            if (durableResult != null) {
                resultId = durableId;
                resultUrl = url;
                result = durableResult;
            }
            String sentId = url.equals(resultUrl) ? resultId : null;
            if (sentId != null) {
                try {
                    payload.put("result_id", sentId);
                    payload.put("result", result);
                    if (!result && sentId.equals(upToDateCommandId)) payload.put("result_detail", "up_to_date");
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
            }
            worker.execute(() -> {
                try {
                    long started = SystemClock.elapsedRealtime();
                    JSONObject response = send(server, path.get(1), payload);
                    if (response != null) {
                        handler.post(() -> acceptResponse(url, server, path.get(1), started, response, sentId));
                    }
                } catch (Exception ignored) {
                    // 次の周期に最新の状態を送る。専用URLや例外の本文は記録しない。
                } finally {
                    handler.post(() -> {
                        busy = false;
                        lastReportFinishedAt = SystemClock.elapsedRealtime();
                        if (screenReportPending) {
                            screenReportPending = false;
                            reportScreenChange();
                        }
                    });
                }
            });
        };
        if (activity == null) reportState.onReceiveValue("unknown");
        else activity.readTelemetryBoard(server, reportState);
    }

    private void acceptResponse(String url, Uri origin, String token, long started, JSONObject response, String sentId) {
        if (closed || !url.equals(Config.url(context)) || !response.optBoolean("accepted")) return;
        configureSensor(response.optInt("face_down_degrees", 0));
        if (sentId != null) {
            KioskOperationReceipt.clear(context, sentId);
            if (sentId.equals(resultId)) resultId = null;
        }
        JSONObject remote = response.optJSONObject("remote");
        MainActivity activity = KioskTelemetryService.activity();
        if (activity == null) return;
        if (response.optBoolean("operating") && response.optBoolean("auto_wake")) {
            activity.runOnUiThread(() -> activity.autoWakeIfNeeded(origin));
        }
        if (remote != null) activity.openRemoteBoard(origin, token, remote);
        JSONObject command = response.optJSONObject("command");
        if (command == null) return;
        String id = command.optString("id");
        int validMs = command.optInt("valid_ms");
        if (!id.matches("[0-9a-f]{32}") || validMs <= 0 || validMs > 600_000) return;
        activity.applyKioskCommand(origin, started + validMs, command, ok -> {
                    resultUrl = url;
                    resultId = id;
                    result = ok;
                });
    }

    private JSONObject sample(String boardState, Intent battery, boolean wakeReady) {
        long now = SystemClock.elapsedRealtime();
        Display displayDevice = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        int display = displayDevice == null ? Display.STATE_UNKNOWN : displayDevice.getState();
        Boolean screenOn = display == Display.STATE_UNKNOWN ? null : display != Display.STATE_OFF;
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        JSONObject payload = new JSONObject();
        try {
            payload.put("app_version", BuildConfig.VERSION_NAME);
            payload.put("configurable_sensor", true);
            payload.put("face_down_degrees", angle);
            boolean owner = KioskPolicy.isDeviceOwner(context);
            payload.put("capabilities", 1 | (android.os.Build.VERSION.SDK_INT >= 29 ? 32 | 64 : 0)
                    | (wakeReady ? 128 : 0)
                    | (owner && KioskAccessibilityService.available() ? 256 : 0)
                    | 512
                    | (owner && android.os.Build.VERSION.SDK_INT >= 28 ? 2 : 0)
                    | (owner ? 4 : 0) | (owner && Updater.isEnabled() ? 8 : 0)
                    | (owner && android.os.Build.VERSION.SDK_INT >= 28 ? 16 : 0));
            payload.put("update_state", context.getSharedPreferences("kiosk_update", Context.MODE_PRIVATE)
                    .getString("last_result", "unknown"));
            payload.put("screen_on", screenOn);
            Boolean faceDownNow = faceDown(now);
            payload.put("face_down", faceDownNow);
            payload.put("covered", covered(Boolean.TRUE.equals(faceDownNow), screenOn));
            if (lightKnown) payload.put("light_lux", Math.max(0, Math.min(200_000, Math.round(lastLux))));
            payload.put("board_state", boardState);
            long lastTouchAt = KioskTelemetryService.lastTouch();
            if (lastTouchAt >= 0 && now - lastTouchAt <= TimeUnit.DAYS.toMillis(1)) {
                payload.put("local_use_age_seconds", TimeUnit.MILLISECONDS.toSeconds(now - lastTouchAt));
            }
            if (manager != null) {
                payload.put("kiosk_locked", manager.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE);
            }
            if (battery != null) {
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (scale > 0 && level >= 0 && level <= scale) {
                    payload.put("battery_percent", Math.round(100f * level / scale));
                }
                int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
                if (plugged >= 0) payload.put("charging", plugged != 0);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return payload;
    }

    private JSONObject send(Uri origin, String token, JSONObject payload) throws Exception {
        android.content.SharedPreferences preferences =
                context.getSharedPreferences("kiosk_monitor", Context.MODE_PRIVATE);
        long sequence;
        synchronized (SEQUENCE_LOCK) {
            sequence = preferences.getLong("sequence", 0) + 1;
            if (!preferences.edit().putLong("sequence", sequence).commit()) return null;
        }
        payload.put("sequence", sequence);
        return request(origin, token, "/api/signage/kiosk/heartbeat", payload);
    }

    static JSONObject request(Uri origin, String token, String path, JSONObject payload) throws Exception {
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        URL endpoint = new URL(origin + path);
        HttpsURLConnection connection = (HttpsURLConnection) endpoint.openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(8_000);
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setRequestProperty("Origin", origin.toString());
            connection.setRequestProperty("X-Portal-Client", "web");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(body.length);
            connection.setDoOutput(true);
            try (OutputStream stream = connection.getOutputStream()) {
                stream.write(body);
            }
            if (connection.getResponseCode() != 200) return null;
            try (InputStream stream = connection.getInputStream();
                    ByteArrayOutputStream result = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[512];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (result.size() + count > 4096) return null;
                    result.write(buffer, 0, count);
                }
                return new JSONObject(result.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            connection.disconnect();
        }
    }
}
