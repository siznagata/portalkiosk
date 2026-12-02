package jp.siztec.portalkiosk;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 管理者が設定画面（Wi-Fi）を遠隔で確認・操作する間だけ動くユーザー補助サービス。
 * 設定アプリが前面のときだけ画面を取得・操作する。入力文字は記録せず、端末へ渡すだけにする。
 */
public final class KioskAccessibilityService extends AccessibilityService {
    private static final String SETTINGS_PACKAGE = "com.android.settings";
    private static final long INTERVAL_MS = 1_200;
    private static final long CONTACT_MS = 12_000;
    private static final long START_GRACE_MS = 10_000;
    private static final int MAX_SIDE = 800;
    private static final int MAX_JPEG_BYTES = 240_000;
    private static volatile KioskAccessibilityService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Session session;

    /** 端末でサービスが有効で、遠隔操作を受け付けられる。 */
    static boolean available() {
        return Build.VERSION.SDK_INT >= 30 && instance != null;
    }

    static boolean active() {
        KioskAccessibilityService service = instance;
        return service != null && service.session != null;
    }

    /** 管理者の要求を受けて開始する。サービスが無効なときは false。 */
    static boolean begin(Uri origin, String token, String lease) {
        KioskAccessibilityService service = instance;
        if (Build.VERSION.SDK_INT < 30 || service == null || service.session != null) return false;
        service.session = service.new Session(origin, token, lease);
        service.session.start();
        return true;
    }

    /** 開始できなかったことを、管理画面へすぐ伝える。 */
    static void reject(Uri origin, String token, String lease) {
        new Thread(() -> {
            try {
                KioskMonitor.request(origin, token, "/api/signage/kiosk/remote",
                        new JSONObject().put("id", lease).put("state", "closed"));
            } catch (Exception ignored) {
                // 管理側の期限切れで終了する。
            }
        }).start();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 画面の内容は、管理者の操作中に自分で取得するだけで、イベントは使わない。
    }

    @Override
    public void onInterrupt() {
        if (session != null) session.end(true);
    }

    @Override
    public void onDestroy() {
        if (session != null) session.end(false);
        if (instance == this) instance = null;
        worker.shutdown();
        super.onDestroy();
    }

    private final class Session {
        private final Uri origin;
        private final String token;
        private final String lease;
        private final long startedAt = SystemClock.elapsedRealtime();
        private long contact = startedAt;
        private boolean closed;
        private JSONObject receipt;
        private String note = "starting";
        private LinearLayout bar;
        private final Runnable tick = this::step;

        Session(Uri origin, String token, String lease) {
            this.origin = origin;
            this.token = token;
            this.lease = lease;
        }

        void start() {
            showBar();
            handler.postDelayed(tick, 700);
        }

        private void showBar() {
            WindowManager windows = getSystemService(WindowManager.class);
            bar = new LinearLayout(KioskAccessibilityService.this);
            bar.setBackgroundColor(Color.argb(235, 255, 255, 255));
            TextView label = new TextView(KioskAccessibilityService.this);
            label.setText("管理者が遠隔操作中");
            label.setTextColor(Color.BLACK);
            label.setPadding(24, 0, 0, 0);
            bar.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            Button exit = new Button(KioskAccessibilityService.this);
            exit.setText("現地操作に戻る");
            exit.setOnClickListener(view -> end(true));
            bar.addView(exit);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    -1, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.BOTTOM;
            try {
                windows.addView(bar, params);
            } catch (RuntimeException failure) {
                bar = null;
                end(true);
            }
        }

        /** 前面のウィンドウのパッケージ名。取得できないときは null。 */
        private String foregroundPackage() {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) {
                for (AccessibilityWindowInfo window : getWindows()) {
                    if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !(window.isActive() || window.isFocused())) continue;
                    root = window.getRoot();
                    if (root != null) break;
                }
            }
            if (root == null) return null;
            try {
                return root.getPackageName() == null ? null : root.getPackageName().toString();
            } finally {
                root.recycle();
            }
        }

        private boolean inSettings() {
            String pkg = foregroundPackage();
            if (pkg == null) {
                note = "no_window";
                return false;
            }
            if (!SETTINGS_PACKAGE.equals(pkg)) {
                note = "not_settings:" + pkg.replaceAll("[^A-Za-z0-9_.]", "_");
                return false;
            }
            return true;
        }

        private void step() {
            if (closed) return;
            long now = SystemClock.elapsedRealtime();
            if (now - contact >= CONTACT_MS) {
                end(false);
                return;
            }
            if (inSettings()) {
                capture();
            } else if (now - startedAt >= START_GRACE_MS) {
                end(true);
            } else {
                transmit(null);
            }
        }

        private void capture() {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult result) {
                        byte[] jpeg = null;
                        HardwareBuffer buffer = result.getHardwareBuffer();
                        try {
                            ColorSpace space = result.getColorSpace();
                            Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, space);
                            if (hardware != null) jpeg = toJpeg(hardware);
                            note = jpeg == null ? "shot_convert_failed" : "ok";
                        } catch (RuntimeException failure) {
                            note = "shot_exception_" + failure.getClass().getSimpleName();
                            jpeg = null;
                        } finally {
                            buffer.close();
                        }
                        transmit(jpeg);
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        note = "shot_error_" + errorCode;
                        transmit(null);
                    }
                });
            } catch (RuntimeException failure) {
                note = "shot_call_" + failure.getClass().getSimpleName();
                transmit(null);
            }
        }

        private byte[] toJpeg(Bitmap hardware) {
            Bitmap software = hardware.copy(Bitmap.Config.ARGB_8888, false);
            hardware.recycle();
            if (software == null) return null;
            float scale = Math.min(1f, MAX_SIDE / (float) Math.max(software.getWidth(), software.getHeight()));
            Bitmap scaled = Bitmap.createScaledBitmap(software, Math.max(1, Math.round(software.getWidth() * scale)),
                    Math.max(1, Math.round(software.getHeight() * scale)), true);
            if (scaled != software) software.recycle();
            try {
                for (int quality : new int[] {60, 40, 25}) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= MAX_JPEG_BYTES) {
                        return bytes.toByteArray();
                    }
                }
                return null;
            } finally {
                scaled.recycle();
            }
        }

        private void transmit(byte[] jpeg) {
            JSONObject sentReceipt = receipt;
            String sentNote = note.replaceAll("[^A-Za-z0-9_.:]", "_");
            if (sentNote.length() > 80) sentNote = sentNote.substring(0, 80);
            final String noteToSend = sentNote;
            worker.execute(() -> {
                JSONObject response = null;
                try {
                    JSONObject payload = new JSONObject().put("id", lease)
                            .put("state", jpeg == null ? "loading" : "ready").put("accepts_input_results", true)
                            .put("note", noteToSend);
                    if (sentReceipt != null) payload.put("input_result", sentReceipt);
                    if (jpeg != null) {
                        payload.put("frame", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP));
                    }
                    response = KioskMonitor.request(origin, token, "/api/signage/kiosk/remote", payload);
                } catch (Exception ignored) {
                    // 接続できない間は、期限で終了する。
                }
                JSONObject result = response;
                handler.post(() -> accept(result, sentReceipt));
            });
        }

        private void accept(JSONObject response, JSONObject sent) {
            if (closed) return;
            if (response != null) {
                if (!response.optBoolean("active")) {
                    end(false);
                    return;
                }
                contact = SystemClock.elapsedRealtime();
                if (sent != null && sent == receipt) receipt = null;
                JSONObject gesture = response.optJSONObject("gesture");
                if (gesture != null) apply(gesture, response.optInt("input_id"));
            }
            handler.postDelayed(tick, INTERVAL_MS);
        }

        private void report(int id, String state) {
            if (id <= 0) return;
            try {
                receipt = new JSONObject().put("id", id).put("state", state);
            } catch (JSONException ignored) {
                receipt = null;
            }
        }

        private void apply(JSONObject gesture, int id) {
            if (!inSettings()) {
                report(id, "board_changed");
                return;
            }
            String kind = gesture.optString("kind");
            int width = getResources().getDisplayMetrics().widthPixels;
            int height = getResources().getDisplayMetrics().heightPixels;
            if ("back".equals(kind)) {
                report(id, performGlobalAction(GLOBAL_ACTION_BACK) ? "applied" : "no_target");
            } else if ("text".equals(kind)) {
                report(id, typeText(gesture.optString("text")) ? "applied" : "no_target");
            } else if ("tap".equals(kind) || "scroll".equals(kind) || "swipe".equals(kind)) {
                double x = gesture.optDouble("x");
                double y = gesture.optDouble("y");
                boolean line = !"tap".equals(kind);
                double endX = line ? gesture.optDouble("end_x") : x;
                double endY = line ? gesture.optDouble("end_y") : y;
                if (!unit(x) || !unit(y) || !unit(endX) || !unit(endY)) {
                    report(id, "no_target");
                    return;
                }
                Path path = new Path();
                path.moveTo((float) (x * width), (float) (y * height));
                if (line) path.lineTo((float) (endX * width), (float) (endY * height));
                GestureDescription description = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, line ? 350 : 60)).build();
                boolean accepted = dispatchGesture(description, new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription done) {
                        report(id, "applied");
                    }

                    @Override
                    public void onCancelled(GestureDescription cancelled) {
                        report(id, "no_target");
                    }
                }, handler);
                if (!accepted) report(id, "no_target");
            } else {
                report(id, "no_target");
            }
        }

        private boolean unit(double value) {
            return Double.isFinite(value) && value >= 0 && value <= 1;
        }

        private boolean typeText(String text) {
            if (text.isEmpty()) return false;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            AccessibilityNodeInfo field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            try {
                if (field == null || !field.isEditable()) return false;
                Bundle arguments = new Bundle();
                arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
            } finally {
                if (field != null) field.recycle();
                root.recycle();
            }
        }

        void end(boolean returnToKiosk) {
            if (closed) return;
            closed = true;
            handler.removeCallbacks(tick);
            if (bar != null) {
                try {
                    getSystemService(WindowManager.class).removeView(bar);
                } catch (RuntimeException ignored) {
                    // すでに外れている。
                }
                bar = null;
            }
            session = null;
            worker.execute(() -> {
                try {
                    KioskMonitor.request(origin, token, "/api/signage/kiosk/remote",
                            new JSONObject().put("id", lease).put("state", "closed"));
                } catch (Exception ignored) {
                    // 管理側の期限切れで終了する。
                }
            });
            Context app = getApplicationContext();
            Intent back = new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            try {
                app.startActivity(back);
            } catch (RuntimeException failure) {
                android.util.Log.w("PortalKiosk", "設定画面の遠隔操作の終了後に戻せませんでした");
            }
        }
    }
}
