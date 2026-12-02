package jp.siztec.portalkiosk;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.PixelCopy;
import android.view.Gravity;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/** 既存の掲示表示を取得する。掲示確認・描画反映・取得後の再確認をすべて通った画像だけ送る。 */
final class KioskRemoteView {
    private static final long INTERVAL_MS = 2_000;
    private static final long CONTACT_MS = 12_000;
    private static final int MAX_JPEG_BYTES = 240_000;
    private final FrameLayout parent;
    private final LinearLayout panel;
    private final WebView board;
    private final MainActivity activity;
    private final BooleanSupplier stillCurrent;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Uri origin;
    private final String token;
    private final String lease;
    private final boolean control;
    private final boolean inputResults;
    private final Runnable onClose;
    private final Map<View, Integer> previousAccessibility = new HashMap<>();
    private final Runnable watchdog = this::checkContact;
    private final Runnable poll = () -> send(false);
    private long contact = SystemClock.elapsedRealtime();
    private JSONObject inputResult;
    private volatile boolean closed;
    private static final String PROOF = "(() => {"
            + "const root = document.querySelector('[data-kiosk-board=current][data-kiosk-remote]');"
            + "return !!root && document.visibilityState === 'visible' && "
            + "[[.1,.1],[.9,.1],[.5,.5],[.1,.9],[.9,.9]].every(([x,y]) => "
            + "root.contains(document.elementFromPoint(innerWidth*x,innerHeight*y)));})()";

    KioskRemoteView(MainActivity activity, FrameLayout parent, WebView board, Uri origin, String token,
            String lease, boolean control, boolean inputResults, BooleanSupplier stillCurrent, Runnable onClose) {
        this.activity = activity;
        this.parent = parent;
        this.board = board;
        this.stillCurrent = stillCurrent;
        this.origin = origin;
        this.token = token;
        this.lease = lease;
        this.control = control;
        this.inputResults = inputResults;
        this.onClose = onClose;
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.WHITE);
        panel.setClickable(true);
        LinearLayout header = new LinearLayout(activity);
        TextView label = new TextView(activity);
        label.setText(control ? "管理者が遠隔操作中" : "管理者が掲示板を確認中");
        header.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        Button exit = new Button(activity);
        exit.setText("現地操作に戻る");
        exit.setOnClickListener(view -> close(true));
        header.addView(exit);
        panel.addView(header);
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            previousAccessibility.put(child, child.getImportantForAccessibility());
            child.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        parent.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        board.evaluateJavascript("document.querySelector('[data-kiosk-board=current]')"
                + "?.dispatchEvent(new Event('kiosk-remote-start'))", value -> {
            if (!closed) handler.post(poll);
        });
        handler.postDelayed(watchdog, CONTACT_MS);
    }

    private boolean ready() {
        return !closed && stillCurrent.getAsBoolean() && board.getWidth() > 0
                && board.getHeight() > 0 && board.isHardwareAccelerated()
                && board.hasWindowFocus() && board.isShown();
    }

    boolean blocksTouch(MotionEvent event) {
        int[] location = new int[2];
        panel.getLocationOnScreen(location);
        if (event.getRawY() >= location[1] && event.getRawY() < location[1] + panel.getHeight()) return false;
        if (!control && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            close(true);
            return false;
        }
        return true;
    }

    private void checkContact() {
        if (SystemClock.elapsedRealtime() - contact >= CONTACT_MS) close(false);
        else handler.postDelayed(watchdog, CONTACT_MS - (SystemClock.elapsedRealtime() - contact));
    }

    private void capture() {
        if (!ready()) {
            close(true);
            return;
        }
        float scale = Math.min(1f, 800f / Math.max(board.getWidth(), board.getHeight()));
        int width = board.getWidth();
        int height = board.getHeight();
        int[] location = new int[2];
        board.getLocationInWindow(location);
        Rect area = new Rect(location[0], location[1], location[0] + width, location[1] + height);
        Bitmap bitmap = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(activity.getWindow(), area, bitmap, result -> {
                if (result != PixelCopy.SUCCESS || !ready() || width != board.getWidth() || height != board.getHeight()) {
                    bitmap.recycle();
                    if (!closed) transmit(false, null);
                    return;
                }
                board.evaluateJavascript(PROOF, proof -> {
                    if (ready() && "true".equals(proof)) transmit(false, bitmap);
                    else {
                        bitmap.recycle();
                        close(true);
                    }
                });
            }, handler);
        } catch (IllegalArgumentException error) {
            bitmap.recycle();
            transmit(false, null);
        }
    }

    private void send(boolean end) {
        if (!end && ready()) {
            board.evaluateJavascript(PROOF, proof -> {
                if (!ready() || !"true".equals(proof)) {
                    close(true);
                    return;
                }
                board.postVisualStateCallback(0, new WebView.VisualStateCallback() {
                    @Override
                    public void onComplete(long requestId) {
                        if (closed) return;
                        // DOMが次に描画可能な段階と、ウィンドウのバッファへの描画完了は別。
                        if (android.os.Build.VERSION.SDK_INT >= 29 && ready()) {
                            board.getViewTreeObserver().registerFrameCommitCallback(() -> handler.post(() -> {
                                if (!closed) capture();
                            }));
                            board.invalidate();
                        } else {
                            close(true);
                        }
                    }
                });
            });
        } else {
            transmit(end, null);
        }
    }

    private void transmit(boolean end, Bitmap bitmap) {
        JSONObject receipt = inputResult;
        worker.execute(() -> {
            JSONObject response = null;
            try {
                JSONObject payload = new JSONObject().put("id", lease)
                        .put("state", end ? "closed" : bitmap == null ? "loading" : "ready");
                if (inputResults) {
                    payload.put("accepts_input_results", true);
                    if (receipt != null) payload.put("input_result", receipt);
                }
                if (bitmap != null) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, 65, bytes) && bytes.size() <= MAX_JPEG_BYTES) {
                        payload.put("frame", android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP));
                    }
                }
                if (end || !closed) response = KioskMonitor.request(origin, token, "/api/signage/kiosk/remote", payload);
            } catch (Exception ignored) {
                // 回線断時はローカルの期限でオーバーレイを外す。
            } finally {
                if (bitmap != null) bitmap.recycle();
            }
            final JSONObject reply = response;
            if (!end) handler.post(() -> accept(reply));
        });
    }

    private void accept(JSONObject response) {
        if (closed) return;
        if (response != null) {
            if (!response.optBoolean("active")) {
                close(false);
                return;
            }
            contact = SystemClock.elapsedRealtime();
            JSONObject gesture = response.optJSONObject("gesture");
            if (control && gesture != null) apply(gesture, response.optInt("input_id"));
        }
        handler.postDelayed(poll, INTERVAL_MS);
    }

    private static boolean coordinate(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    private void reportInput(int id, String state) {
        if (!inputResults || id <= 0) return;
        try {
            inputResult = new JSONObject().put("id", id).put("state", state);
        } catch (JSONException ignored) {
            inputResult = null;
        }
    }

    private void apply(JSONObject gesture, int inputId) {
        if (!ready()) {
            reportInput(inputId, "board_changed");
            return;
        }
        String kind = gesture.optString("kind");
        String action = null;
        String click = "if (!target || !root.contains(target) || target.disabled || !target.getClientRects().length)"
                + " return 'no_target'; target.click(); return 'applied';";
        if ("reload".equals(kind) || "photo".equals(kind)) {
            action = "const target = root.querySelector('[data-kiosk-remote-action=" + kind + "]');" + click;
        } else if ("tap".equals(kind)) {
            double x = gesture.optDouble("x");
            double y = gesture.optDouble("y");
            if (coordinate(x) && coordinate(y)) {
                action = "const target = document.elementFromPoint(innerWidth*" + x + ",innerHeight*" + y
                        + ")?.closest('[data-kiosk-remote-action=reload],[data-kiosk-remote-action=photo]');" + click;
            }
        } else if ("scroll".equals(kind) || "swipe".equals(kind)) {
            double y = gesture.optDouble("y");
            double endX = gesture.optDouble("end_x");
            double endY = gesture.optDouble("end_y");
            if (coordinate(y) && coordinate(endX) && coordinate(endY)) {
                action = "const before = root.scrollTop; root.scrollBy({top: innerHeight * " + (y - endY)
                        + ", behavior: 'instant'}); return before === root.scrollTop ? 'no_scroll' : 'applied';";
            }
        }
        if (action == null) {
            reportInput(inputId, "no_target");
            return;
        }
        board.evaluateJavascript("(() => { if (!(" + PROOF + ")) return 'board_changed';"
                + "const root = document.querySelector('[data-kiosk-board=current][data-kiosk-remote]');"
                + action + "})()", value -> {
            if (closed) return;
            String state = switch (value == null ? "" : value) {
                case "\"applied\"" -> "applied";
                case "\"no_target\"" -> "no_target";
                case "\"no_scroll\"" -> "no_scroll";
                default -> "board_changed";
            };
            reportInput(inputId, state);
        });
    }

    void close(boolean notify) {
        if (closed) return;
        closed = true;
        handler.removeCallbacksAndMessages(null);
        if (notify) send(true);
        worker.shutdown();
        parent.removeView(panel);
        for (Map.Entry<View, Integer> entry : previousAccessibility.entrySet()) {
            entry.getKey().setImportantForAccessibility(entry.getValue());
        }
        if (stillCurrent.getAsBoolean()) {
            board.evaluateJavascript("document.querySelector('[data-kiosk-remote]')"
                    + "?.dispatchEvent(new Event('kiosk-remote-end'))", null);
        }
        onClose.run();
    }
}
