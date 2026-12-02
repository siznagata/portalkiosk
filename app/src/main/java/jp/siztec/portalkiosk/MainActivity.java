package jp.siztec.portalkiosk;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

/**
 * 共有端末用の専用表示。設定した接続先（ポータルの共有端末URL）だけを全画面で表示する。
 * 管理者は、画面の左下を素早く7回タップし、管理者PINを入力して設定変更・解除を行う。
 */
public class MainActivity extends Activity {
    private static final int REQ_FILE = 1;
    private static final int REQ_CAMERA = 2;
    private static final int ADMIN_TAPS = 7;
    private static final long ADMIN_TAP_WINDOW_MS = 5000;
    private static final long RETRY_MS = 10000;
    private static final int MAX_PIN_FAILURES = 5;
    private static final long LOCKOUT_MS = 60000;

    /** 設定画面・一時解除のまま放置されたとき、アプリの固定表示へ自動で戻すまでの時間。 */
    private static final long AUTO_RETURN_MS = 3L * 60 * 1000;
    /** 画面（Activity）が破棄されても残るよう、アプリ全体で1つ持つ。 */
    private static final Handler APP_HANDLER = new Handler(Looper.getMainLooper());
    private static Runnable returnTask;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private WebView web;
    private KioskRemoteView remoteBoard;
    private boolean managedUpdate;
    private boolean trustedBoard;
    private String wakeBoardUrl;
    private volatile boolean active;
    private int recoveryAttempts;
    private boolean recoveryFailed;
    private boolean recoveringBoard;
    private int pageGeneration;
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingCameraRequest;
    private boolean errorShown;
    private int adminTaps;
    private long firstTapAt;
    private int pinFailures;
    private long lockedUntil;

    private static final long UPDATE_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000;
    private static final long UPDATE_TICK_MS = 60L * 60 * 1000;
    private static final long UPDATE_FIRST_DELAY_MS = 30000;
    private static final long UPDATE_IDLE_MS = 60000;
    private static final long UPDATE_IDLE_RETRY_MS = 30000;

    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile long lastTouchAt = SystemClock.elapsedRealtime();
    private boolean updateScheduled;

    private final Runnable hideBars = new Runnable() {
        @Override
        public void run() {
            hideSystemUi();
        }
    };

    /** 更新の確認（6時間に1回まで）。新しい版があれば、操作がないときにインストールする。 */
    /** 掲示中のアプリで固定表示が外れたままのとき、自分で元に戻す（現地で解除された場合の自動復旧）。 */
    private static final long GUARD_MS = 30_000;
    private int unlockedChecks;
    private final Runnable guardTick = new Runnable() {
        @Override
        public void run() {
            handler.postDelayed(this, GUARD_MS);
            boolean unlocked = active && hasWindowFocus() && Config.isConfigured(MainActivity.this)
                    && KioskPolicy.isDeviceOwner(MainActivity.this) && !managedUpdate && remoteBoard == null
                    && getSystemService(ActivityManager.class).getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE;
            // 管理者の「一時的に解除」は別画面（ホーム等）で行うため、アプリが前面で2回続けて解除のときだけ戻す。
            unlockedChecks = unlocked ? unlockedChecks + 1 : 0;
            if (unlockedChecks >= 2) {
                unlockedChecks = 0;
                KioskPolicy.apply(MainActivity.this);
                KioskPolicy.startLock(MainActivity.this);
            }
        }
    };

    private final Runnable updateTick = new Runnable() {
        @Override
        public void run() {
            handler.postDelayed(this, UPDATE_TICK_MS);
            android.content.SharedPreferences p = getSharedPreferences("kiosk_update", MODE_PRIVATE);
            long now = System.currentTimeMillis();
            if (now - p.getLong("last_check", 0) < UPDATE_CHECK_INTERVAL_MS) {
                return;
            }
            p.edit().putLong("last_check", now).apply();
            if (!managedUpdate && remoteBoard == null) checkForUpdate();
        }
    };

    /** 更新を確認し、新しい版があれば、操作がないときにインストールする。 */
    private void checkForUpdate() {
        worker.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Updater.Staged staged = Updater.fetch(MainActivity.this);
                    if (staged != null) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                installWhenIdle(staged, SystemClock.elapsedRealtime() + UPDATE_TICK_MS);
                            }
                        });
                    }
                } catch (Exception e) {
                    android.util.Log.w("PortalKiosk", "更新の確認に失敗しました: " + e.getClass().getSimpleName());
                }
            }
        });
    }

    private void installWhenIdle(final Updater.Staged staged, long deadline) {
        long now = SystemClock.elapsedRealtime();
        if (isFinishing() || isDestroyed() || now >= deadline || managedUpdate || remoteBoard != null) return;
        String configuredUrl = Config.url(this);
        if (!KioskPolicy.isDeviceOwner(this) || Config.validateUrl(configuredUrl) != null) return;
        if (now - lastTouchAt < UPDATE_IDLE_MS || !hasWindowFocus()) {
            handler.postDelayed(() -> installWhenIdle(staged, deadline), UPDATE_IDLE_RETRY_MS);
            return;
        }
        long touch = lastTouchAt;
        readBoardState(KioskMonitor.origin(Uri.parse(configuredUrl)), state -> {
            if (isFinishing() || isDestroyed() || !configuredUrl.equals(Config.url(this))) return;
            if (!"current".equals(state) || touch != lastTouchAt || !hasWindowFocus()
                    || filePathCallback != null || pendingCameraRequest != null) {
                handler.postDelayed(() -> installWhenIdle(staged, deadline), UPDATE_IDLE_RETRY_MS);
                return;
            }
            worker.execute(() -> {
                if (touch != lastTouchAt || SystemClock.elapsedRealtime() >= deadline) return;
                try {
                    Updater.install(MainActivity.this, staged.apk, null,
                            () -> active && touch == lastTouchAt && SystemClock.elapsedRealtime() < deadline);
                } catch (Exception e) {
                    getSharedPreferences("kiosk_update", MODE_PRIVATE).edit().putString("last_result", "failed").apply();
                    android.util.Log.w("PortalKiosk", "更新のインストールに失敗しました: " + e.getClass().getSimpleName());
                }
            });
        });
    }

    private void scheduleUpdates() {
        if (updateScheduled || !Updater.isEnabled() || !KioskPolicy.isDeviceOwner(this)) {
            return;
        }
        updateScheduled = true;
        handler.postDelayed(updateTick, UPDATE_FIRST_DELAY_MS);
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        trustedBoard = false;
        wakeBoardUrl = null;
        recoveringBoard = false;
        lastTouchAt = SystemClock.elapsedRealtime();
        KioskTelemetryService.recordTouch(lastTouchAt);
        if (remoteBoard != null && remoteBoard.blocksTouch(ev)) return true;
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        wakeBoardUrl = null;
        if (remoteBoard != null) {
            if (event.getAction() == android.view.KeyEvent.ACTION_UP
                    && event.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK) remoteBoard.close(true);
            return true;
        }
        trustedBoard = false;
        recoveringBoard = false;
        return super.dispatchKeyEvent(event);
    }

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            if (web != null) {
                errorShown = false;
                web.loadUrl(Config.url(MainActivity.this));
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // バーが出たとき、半透明の灰色の帯を付けない
        getWindow().setNavigationBarContrastEnforced(false);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);
        // バーやキーボードが出ても、画面の内容に被せない（内容をバーの内側に収める）。
        // バーが出たときは、少し待って、もう一度隠す。
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                if (android.os.Build.VERSION.SDK_INT < 30) {
                    return insets;
                }
                int types = android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout()
                        | android.view.WindowInsets.Type.ime();
                android.graphics.Insets bars = insets.getInsets(types);
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                if (insets.isVisible(android.view.WindowInsets.Type.systemBars())) {
                    handler.removeCallbacks(hideBars);
                    handler.postDelayed(hideBars, 1000);
                }
                return android.view.WindowInsets.CONSUMED;
            }
        });
        setContentView(root);
        render();
        KioskOperationReceipt.activityStarted(this);
        KioskTelemetryService.attach(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        KioskTelemetryService.sync(this);
        cancelAutoReturn();
        hideSystemUi();
        if (Config.isConfigured(this)) {
            KioskPolicy.apply(this);
            KioskPolicy.startLock(this);
            scheduleUpdates();
        }
        handler.removeCallbacks(guardTick);
        handler.postDelayed(guardTick, GUARD_MS);
    }

    @Override
    protected void onPause() {
        active = false;
        trustedBoard = false;
        recoveringBoard = false;
        if (remoteBoard != null) remoteBoard.close(true);
        rememberBoardForWake();
        handler.removeCallbacks(guardTick);
        super.onPause();
    }

    /**
     * 画面に触れた直後に電源ボタンで消灯されても、いま表示中が社員未ログインの掲示板なら、
     * 遠隔点灯を受け付けられるようにする。判定は表示中のDOMで行い、確認中に操作があれば採用しない。
     */
    private void rememberBoardForWake() {
        WebView source = web;
        String url = source == null ? null : source.getUrl();
        if (url == null || wakeBoardUrl != null || !Config.isConfigured(this) || isFinishing()) return;
        Uri page = Uri.parse(url);
        String path = page.getPath();
        if (!"https".equals(page.getScheme()) || page.getUserInfo() != null || page.getHost() == null
                || !("/".equals(path) || "/signage".equals(path))) return;
        long touch = lastTouchAt;
        source.evaluateJavascript(
                "document.querySelector('[data-kiosk-board]')?.dataset.kioskBoard || 'unknown'",
                value -> {
                    boolean board = "\"current\"".equals(value) || "\"unavailable\"".equals(value);
                    if (board && !active && source == web && touch == lastTouchAt && url.equals(source.getUrl())
                            && wakeBoardUrl == null) {
                        wakeBoardUrl = url;
                    }
                });
    }

    /** 自動で戻す処理から、すでに前面にいる画面へ届く。固定表示に戻す。 */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        cancelAutoReturn();
        if (Config.isConfigured(this)) {
            KioskPolicy.apply(this);
            KioskPolicy.startLock(this);
        }
    }

    /** 設定画面・一時解除のまま放置されたとき、一定時間後にこのアプリの画面へ戻して固定表示にする。 */
    private void scheduleAutoReturn() {
        cancelAutoReturn();
        final android.content.Context app = getApplicationContext();
        returnTask = new Runnable() {
            @Override
            public void run() {
                returnTask = null;
                Intent back = new Intent(app, MainActivity.class);
                back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                try {
                    app.startActivity(back);
                } catch (RuntimeException e) {
                    android.util.Log.w("PortalKiosk", "自動で戻せませんでした: " + e.getClass().getSimpleName());
                }
            }
        };
        APP_HANDLER.postDelayed(returnTask, AUTO_RETURN_MS);
    }

    private static void cancelAutoReturn() {
        if (returnTask != null) {
            APP_HANDLER.removeCallbacks(returnTask);
            returnTask = null;
        }
    }

    @Override
    protected void onDestroy() {
        if (remoteBoard != null) remoteBoard.close(true);
        KioskTelemetryService.detach(this);
        handler.removeCallbacks(retry);
        handler.removeCallbacks(updateTick);
        handler.removeCallbacks(hideBars);
        updateScheduled = false;
        worker.shutdown();
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    void readTelemetryBoard(Uri origin, ValueCallback<String> result) {
        if (canWakeSleepingBoard(origin) || (!active && displayState() != Display.STATE_OFF)) {
            result.onReceiveValue("unknown");
        } else {
            readBoardState(origin, result);
        }
    }

    void readBoardState(Uri origin, ValueCallback<String> result) {
        WebView source = web;
        if (source == null && recoveryFailed) {
            result.onReceiveValue("recovery_failed");
            return;
        }
        String url = source == null ? null : source.getUrl();
        Uri page = url == null ? Uri.EMPTY : Uri.parse(url);
        String path = page.getPath();
        if (!"https".equals(page.getScheme()) || page.getUserInfo() != null || page.getHost() == null
                || !origin.equals(KioskMonitor.origin(page)) || !("/".equals(path) || "/signage".equals(path))) {
            result.onReceiveValue("unknown");
            return;
        }
        final boolean[] finished = {false};
        long touch = lastTouchAt;
        Runnable timeout = () -> {
            finished[0] = true;
            result.onReceiveValue("unknown");
        };
        handler.postDelayed(timeout, 3_000);
        source.evaluateJavascript(
                "document.querySelector('[data-kiosk-board]')?.dataset.kioskBoard || 'unknown'",
                value -> {
                    if (finished[0]) return;
                    handler.removeCallbacks(timeout);
                    trustedBoard = active && touch == lastTouchAt && source == web && url.equals(source.getUrl())
                            && ("\"current\"".equals(value) || "\"unavailable\"".equals(value));
                    if (active && hasWindowFocus()) wakeBoardUrl = trustedBoard ? url : null;
                    if (source != web || !url.equals(source.getUrl()) || touch != lastTouchAt) result.onReceiveValue("unknown");
                    else if ("\"current\"".equals(value)) {
                        recoveryAttempts = 0;
                        recoveryFailed = false;
                        recoveringBoard = false;
                        result.onReceiveValue("current");
                    }
                    else if ("\"unavailable\"".equals(value)) result.onReceiveValue("unavailable");
                    else result.onReceiveValue("unknown");
                });
    }

    void openRemoteBoard(Uri origin, String token, JSONObject offer) {
        String id = offer.optString("id");
        String mode = offer.optString("mode");
        if (!id.matches("[0-9a-f]{32}") || !("view".equals(mode) || "control".equals(mode) || "settings".equals(mode))) return;
        if (!active || remoteBoard != null || managedUpdate) {
            return;
        }
        long touch = lastTouchAt;
        if ("settings".equals(mode)) {
            openRemoteSettings(origin, token, id, touch);
            return;
        }
        readBoardState(origin, state -> {
            if ("current".equals(state) && active && hasWindowFocus() && remoteBoard == null
                    && !managedUpdate && touch == lastTouchAt && filePathCallback == null && pendingCameraRequest == null) {
                WebView source = web;
                int generation = pageGeneration;
                remoteBoard = new KioskRemoteView(this, root, source, origin, token, id, "control".equals(mode),
                        offer.optBoolean("input_results"),
                        () -> source == web && generation == pageGeneration, () -> remoteBoard = null);
            }
        });
    }

    /** 設定画面の遠隔操作。未ログインの掲示板で、現地の操作がない場合だけ、設定アプリを前面にして開始する。 */
    private void openRemoteSettings(Uri origin, String token, String id, long touch) {
        if (KioskAccessibilityService.active()) return;
        if (!KioskPolicy.isDeviceOwner(this) || !KioskAccessibilityService.available()) {
            KioskAccessibilityService.reject(origin, token, id);
            return;
        }
        readBoardState(origin, state -> {
            if (!"current".equals(state) || !active || !hasWindowFocus() || touch != lastTouchAt
                    || remoteBoard != null || managedUpdate || filePathCallback != null || pendingCameraRequest != null
                    || KioskAccessibilityService.active()) {
                return;
            }
            if (!KioskAccessibilityService.begin(origin, token, id)) {
                KioskAccessibilityService.reject(origin, token, id);
            } else if (KioskPolicy.openAssistedSettings(this, false)) {
                scheduleAutoReturn();
            } else {
                KioskAccessibilityService.reject(origin, token, id);
            }
        });
    }

    void applyKioskCommand(Uri origin, long deadline, JSONObject command, ValueCallback<Boolean> result) {
        String kind = command.optString("kind");
        if ("wake_screen".equals(kind) && canWakeSleepingBoard(origin)) {
            wakeDisplay(deadline, result);
            return;
        }
        String id = command.optString("id");
        int brightness = command.optInt("brightness");
        WebView source = web;
        long touch = lastTouchAt;
        readBoardState(origin, state -> {
            boolean wake = "wake_screen".equals(kind);
            boolean recover = "return_board".equals(kind) && "recovery_failed".equals(state)
                    && recoveryFailed && source == null;
            // 掲示板が止まって状態を読めないときも、現地で60秒以上操作がなければ、開き直し・再起動で復旧できるようにする。
            boolean stuck = "unknown".equals(state) && ("return_board".equals(kind) || "restart_app".equals(kind))
                    && SystemClock.elapsedRealtime() - lastTouchAt >= UPDATE_IDLE_MS;
            boolean onBoard = "current".equals(state) || stuck
                    || ("unavailable".equals(state) && (wake || "return_board".equals(kind) || "restart_app".equals(kind)));
            boolean asleep = wake && KioskPolicy.isDeviceOwner(this) && displayState() == Display.STATE_OFF;
            if ((!onBoard && !recover) || source != web || (!active && !asleep) || (!wake && !hasWindowFocus()) || touch != lastTouchAt
                    || remoteBoard != null || managedUpdate
                    || filePathCallback != null || pendingCameraRequest != null
                    || SystemClock.elapsedRealtime() >= deadline) {
                result.onReceiveValue(false);
                return;
            }
            if (wake) {
                wakeDisplay(deadline, result);
            } else if ("return_board".equals(kind)) {
                int before = pageGeneration;
                if (recover) {
                    recoveringBoard = true;
                    render();
                }
                else source.reload();
                awaitPageReady(origin, web, before, Math.min(deadline, SystemClock.elapsedRealtime() + 12_000), result);
            } else if ("reset_light".equals(kind)) {
                KioskMonitor.resetLightRequested = true;
                result.onReceiveValue(true);
            } else if ("restart_app".equals(kind)) {
                if (KioskOperationReceipt.prepare(this, id, kind, 0)) recreate();
                else result.onReceiveValue(false);
            } else if ("update_app".equals(kind)) {
                updateFromLatestRelease(origin, deadline, id, result);
            } else if ("request_wifi_settings".equals(kind) || "request_bt_settings".equals(kind)) {
                offerLocalSettings("request_bt_settings".equals(kind), deadline, result);
            } else if ("system_brightness".equals(kind) || "system_auto_brightness".equals(kind) || "system_sleep".equals(kind)
                    || "restore_kiosk".equals(kind) || "reboot_device".equals(kind)) {
                runOwnerMaintenance(kind, id, brightness, command.optInt("sleep_seconds"), result);
            } else if ("brightness".equals(kind) && brightness >= 1 && brightness <= 100) {
                WindowManager.LayoutParams attributes = getWindow().getAttributes();
                attributes.screenBrightness = brightness / 100f;
                getWindow().setAttributes(attributes);
                result.onReceiveValue(true);
            } else if ("reload_board".equals(kind)) {
                // 同じJSタスクで掲示板の存在を確認してから、既存の再取得だけを行う。
                source.evaluateJavascript("(() => { const board = document.querySelector(" +
                        "'[data-kiosk-board=current]'); if (!board) return false;" +
                        "board.dispatchEvent(new Event('kiosk-reload')); return true; })()",
                        value -> {
                            if (!"true".equals(value)) result.onReceiveValue(false);
                            else awaitBoardReload(source, source.getUrl(),
                                    Math.min(deadline, SystemClock.elapsedRealtime() + 8_000), result);
                        });
            } else {
                result.onReceiveValue(false);
            }
        });
    }

    private int displayState() {
        return getWindowManager().getDefaultDisplay().getState();
    }

    /** 稼働時間内に、画面が1分以上消えたままのとき、自分で点灯する（5分に1回まで）。 */
    private static final long AUTO_WAKE_AFTER_MS = 60_000;
    private static final long AUTO_WAKE_RETRY_MS = 5 * 60_000;
    private long screenOffSince = -1;
    private long lastAutoWakeAt = -AUTO_WAKE_RETRY_MS;

    void autoWakeIfNeeded(Uri origin) {
        long now = SystemClock.elapsedRealtime();
        if (displayState() != Display.STATE_OFF) {
            screenOffSince = -1;
            return;
        }
        if (screenOffSince < 0) screenOffSince = now;
        if (now - screenOffSince < AUTO_WAKE_AFTER_MS || now - lastAutoWakeAt < AUTO_WAKE_RETRY_MS) return;
        if (!canWakeSleepingBoard(origin)) return;
        lastAutoWakeAt = now;
        wakeDisplay(now + 10_000, ok -> { });
    }

    boolean canWakeSleepingBoard(Uri origin) {
        return displayState() == Display.STATE_OFF && web != null && wakeBoardUrl != null
                && wakeBoardUrl.equals(web.getUrl()) && origin.equals(KioskMonitor.origin(Uri.parse(wakeBoardUrl)))
                && !isFinishing() && !isDestroyed() && remoteBoard == null && !managedUpdate
                && filePathCallback == null && pendingCameraRequest == null && returnTask == null
                && KioskPolicy.isDeviceOwner(this)
                && getSystemService(ActivityManager.class).getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_LOCKED;
    }

    private void wakeDisplay(long deadline, ValueCallback<Boolean> result) {
        if (SystemClock.elapsedRealtime() >= deadline) {
            result.onReceiveValue(false);
        } else if (displayState() == Display.STATE_ON) {
            result.onReceiveValue(true);
        } else if (!KioskPolicy.isDeviceOwner(this)) {
            result.onReceiveValue(false);
        } else {
            try {
                startActivity(new Intent(this, WakeScreenActivity.class));
                awaitScreenOn(Math.min(deadline, SystemClock.elapsedRealtime() + 8_000), result);
            } catch (RuntimeException failure) {
                result.onReceiveValue(false);
            }
        }
    }

    private void awaitScreenOn(long deadline, ValueCallback<Boolean> result) {
        if (displayState() == Display.STATE_ON) result.onReceiveValue(true);
        else if (isDestroyed() || SystemClock.elapsedRealtime() >= deadline) result.onReceiveValue(false);
        else handler.postDelayed(() -> awaitScreenOn(deadline, result), 200);
    }

    private void offerLocalSettings(boolean bluetooth, long deadline, ValueCallback<Boolean> result) {
        if (!KioskPolicy.isDeviceOwner(this) || SystemClock.elapsedRealtime() < lockedUntil) {
            result.onReceiveValue(false);
            return;
        }
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setHint("管理者PIN");
        String setting = bluetooth ? "Bluetooth" : "Wi-Fi";
        boolean[] opened = {false};
        AlertDialog prompt = new AlertDialog.Builder(this)
                .setTitle(setting + "の現地保守")
                .setMessage("管理PCから設定を開く依頼がありました。設定変更と接続の復旧は端末で行ってください。")
                .setView(input)
                .setNegativeButton("閉じる", null)
                .setPositiveButton("設定を開く", (dialog, which) -> {
                    if (!active || SystemClock.elapsedRealtime() >= deadline) return;
                    if (!Config.verifyPin(this, input.getText().toString())) {
                        recordPinFailure();
                        return;
                    }
                    pinFailures = 0;
                    opened[0] = KioskPolicy.openAssistedSettings(this, bluetooth);
                    if (opened[0]) scheduleAutoReturn();
                })
                .create();
        prompt.setOnDismissListener(dialog -> result.onReceiveValue(opened[0]));
        prompt.show();
        handler.postDelayed(() -> { if (prompt.isShowing()) prompt.dismiss(); },
                Math.max(0, deadline - SystemClock.elapsedRealtime()));
    }

    private void awaitPageReady(Uri origin, WebView source, int before, long deadline, ValueCallback<Boolean> result) {
        if (!active || source != web || SystemClock.elapsedRealtime() >= deadline) {
            result.onReceiveValue(false);
            return;
        }
        handler.postDelayed(() -> readBoardState(origin, state -> {
            if ("current".equals(state) && before != pageGeneration) result.onReceiveValue(true);
            else awaitPageReady(origin, source, before, deadline, result);
        }), 700);
    }

    private void runOwnerMaintenance(String kind, String id, int brightness, int sleep, ValueCallback<Boolean> result) {
        if (!KioskPolicy.isDeviceOwner(this)) {
            result.onReceiveValue(false);
            return;
        }
        Toast.makeText(this, "管理者が端末を保守しています", Toast.LENGTH_SHORT).show();
        try {
            if ("reboot_device".equals(kind)) {
                int boot = KioskOperationReceipt.bootCount(this);
                if (boot < 0 || !KioskOperationReceipt.prepare(this, id, kind, boot)) {
                    result.onReceiveValue(false);
                    return;
                }
                KioskPolicy.reboot(this);
                return;
            }
            KioskPolicy.apply(this);
            KioskPolicy.startLock(this);
            boolean changed = "restore_kiosk".equals(kind)
                    ? getSystemService(android.app.ActivityManager.class).getLockTaskModeState()
                        == android.app.ActivityManager.LOCK_TASK_MODE_LOCKED
                    : KioskPolicy.applyDisplaySetting(this, kind, "system_sleep".equals(kind) ? sleep : brightness);
            Toast.makeText(this, "端末の保守を終了しました", Toast.LENGTH_SHORT).show();
            result.onReceiveValue(changed);
        } catch (RuntimeException error) {
            KioskOperationReceipt.clear(this, id);
            result.onReceiveValue(false);
        }
    }

    private void updateFromLatestRelease(Uri origin, long deadline, String id, ValueCallback<Boolean> result) {
        if (!KioskPolicy.isDeviceOwner(this) || !Updater.isEnabled()) {
            result.onReceiveValue(false);
            return;
        }
        managedUpdate = true;
        String registration = Config.url(this);
        worker.execute(() -> {
            Updater.Staged candidate = null;
            try {
                candidate = Updater.fetch(this);
            } catch (Exception ignored) {
                // 失敗の状態だけを報告する。
            }
            final Updater.Staged staged = candidate;
            runOnUiThread(() -> readBoardState(origin, state -> {
                if (staged == null && Updater.latestIsCurrent) KioskMonitor.upToDateCommandId = id;
                if (staged == null || staged.versionCode <= Updater.currentVersionCode(this) || !active || !hasWindowFocus()
                        || !registration.equals(Config.url(this)) || !"current".equals(state)
                        || filePathCallback != null || pendingCameraRequest != null
                        || SystemClock.elapsedRealtime() >= deadline
                        || SystemClock.elapsedRealtime() - lastTouchAt < UPDATE_IDLE_MS
                        || !KioskOperationReceipt.prepare(this, id, "update_app", staged.versionCode)) {
                    managedUpdate = false;
                    result.onReceiveValue(false);
                    return;
                }
                long touch = lastTouchAt;
                worker.execute(() -> {
                    try {
                        if (touch != lastTouchAt || SystemClock.elapsedRealtime() >= deadline) {
                            KioskOperationReceipt.failed(this, id);
                        } else {
                            Updater.install(this, staged.apk, id,
                                    () -> active && touch == lastTouchAt && SystemClock.elapsedRealtime() < deadline);
                        }
                    } catch (Exception error) {
                        KioskOperationReceipt.failed(this, id);
                    } finally {
                        runOnUiThread(() -> managedUpdate = false);
                    }
                });
            }));
        });
    }

    private void awaitBoardReload(WebView source, String url, long deadline, ValueCallback<Boolean> result) {
        if (source != web || url == null || !url.equals(source.getUrl())
                || SystemClock.elapsedRealtime() >= deadline) {
            result.onReceiveValue(false);
            return;
        }
        source.evaluateJavascript(
                "document.querySelector('[data-kiosk-board]')?.dataset.kioskReload || 'failed'",
                value -> {
                    if ("\"pending\"".equals(value)) {
                        handler.postDelayed(() -> awaitBoardReload(source, url, deadline, result), 500);
                    } else {
                        result.onReceiveValue("\"succeeded\"".equals(value) && source == web
                                && url.equals(source.getUrl()) && SystemClock.elapsedRealtime() < deadline);
                    }
                });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && remoteBoard != null) remoteBoard.close(true);
        if (hasFocus) {
            hideSystemUi();
        }
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // Android 11以降：ステータスバー・ナビゲーションバーを隠す（Android 15で旧方式は効かない）
            getWindow().setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(android.view.WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
            return;
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null && web.canGoBack() && !errorShown) {
            web.goBack();
        }
        // 戻る先がないときは何もしない（アプリを閉じさせない）
    }

    // ---- 画面の組み立て ----

    private void render() {
        wakeBoardUrl = null;
        KioskTelemetryService.sync(this);
        root.removeAllViews();
        if (web != null) {
            handler.removeCallbacks(retry);
            web.destroy();
            web = null;
        }
        if (Config.isConfigured(this)) {
            showWeb();
        } else {
            showSetup();
        }
    }

    private void showSetup() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        form.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("共有端末の初期設定");
        title.setTextSize(22);
        title.setTextColor(Color.BLACK);
        form.addView(title);

        TextView note = new TextView(this);
        note.setText("管理者が設定します。接続先は、ポータルの共有端末管理で表示された専用URLを入力します。");
        note.setPadding(0, dp(8), 0, dp(16));
        form.addView(note);

        final EditText urlInput = new EditText(this);
        urlInput.setHint("接続先URL（https://…/s/…）");
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setSingleLine(true);
        form.addView(urlInput);

        final EditText pinInput = new EditText(this);
        pinInput.setHint("管理者PIN（数字" + Config.MIN_PIN_LENGTH + "桁以上）");
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinInput.setSingleLine(true);
        form.addView(pinInput);

        final TextView error = new TextView(this);
        error.setTextColor(Color.rgb(0xB0, 0x00, 0x20));
        error.setPadding(0, dp(8), 0, dp(8));
        form.addView(error);

        Button save = new Button(this);
        save.setText("保存して開始");
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String url = urlInput.getText().toString();
                String pin = pinInput.getText().toString();
                String message = Config.validateUrl(url);
                if (message == null) {
                    message = Config.validatePin(pin);
                }
                if (message != null) {
                    error.setText(message);
                    return;
                }
                Config.save(MainActivity.this, url, pin);
                render();
                KioskPolicy.apply(MainActivity.this);
                KioskPolicy.startLock(MainActivity.this);
            }
        });
        form.addView(save);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL);
        root.addView(form, lp);
    }

    private void showWeb() {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setWebViewClient(new KioskWebViewClient());
        web.setWebChromeClient(new KioskChromeClient());
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 左下の見えない領域：管理者用（素早く7回タップ）
        View hotspot = new View(this);
        hotspot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onAdminTap();
            }
        });
        root.addView(hotspot, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.BOTTOM | Gravity.START));

        errorShown = false;
        web.loadUrl(Config.url(this));
    }

    // ---- 管理者操作 ----

    private void onAdminTap() {
        long now = SystemClock.elapsedRealtime();
        if (adminTaps == 0 || now - firstTapAt > ADMIN_TAP_WINDOW_MS) {
            adminTaps = 0;
            firstTapAt = now;
        }
        adminTaps++;
        if (adminTaps >= ADMIN_TAPS) {
            adminTaps = 0;
            askAdminPin();
        }
    }

    private void askAdminPin() {
        if (SystemClock.elapsedRealtime() < lockedUntil) {
            Toast.makeText(this, "しばらくしてから、もう一度操作してください。", Toast.LENGTH_SHORT).show();
            return;
        }
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setHint("管理者PIN");
        new AlertDialog.Builder(this)
                .setTitle("管理者メニュー")
                .setView(input)
                .setPositiveButton("開く", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        if (Config.verifyPin(MainActivity.this, input.getText().toString())) {
                            pinFailures = 0;
                            showAdminMenu();
                            return;
                        }
                        recordPinFailure();
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void recordPinFailure() {
        if (++pinFailures >= MAX_PIN_FAILURES) {
            pinFailures = 0;
            lockedUntil = SystemClock.elapsedRealtime() + LOCKOUT_MS;
        }
        Toast.makeText(this, "PINが違います。", Toast.LENGTH_SHORT).show();
    }

    private void showAdminMenu() {
        final String[] items = {"接続先とPINを設定し直す", "再読み込み", "今すぐ更新を確認", "Wi-Fiの設定",
                "一時的に解除（このアプリを開くと元に戻る）", "キオスクを終了（デバイスオーナー解除）"};
        new AlertDialog.Builder(this)
                .setTitle("管理者メニュー")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        if (which == 0) {
                            Config.clear(MainActivity.this);
                            render();
                        } else if (which == 1) {
                            errorShown = false;
                            if (web != null) {
                                web.loadUrl(Config.url(MainActivity.this));
                            }
                        } else if (which == 2) {
                            if (Updater.isEnabled() && KioskPolicy.isDeviceOwner(MainActivity.this)) {
                                Toast.makeText(MainActivity.this,
                                        "更新を確認しています。新しい版があれば、操作がないときに更新します。",
                                        Toast.LENGTH_LONG).show();
                                checkForUpdate();
                            } else {
                                Toast.makeText(MainActivity.this, "この端末では、自動更新は使えません。",
                                        Toast.LENGTH_LONG).show();
                            }
                        } else if (which == 3) {
                            if (KioskPolicy.openWifiSettings(MainActivity.this)) {
                                scheduleAutoReturn();
                            } else {
                                Toast.makeText(MainActivity.this, "Wi-Fiの設定画面を開けませんでした。",
                                        Toast.LENGTH_LONG).show();
                            }
                        } else if (which == 4) {
                            if (KioskPolicy.temporaryUnlock(MainActivity.this)) {
                                scheduleAutoReturn();
                                Toast.makeText(MainActivity.this,
                                        "固定表示を一時的に解除しました。このアプリのアイコンを開くか、3分たつと元に戻ります。",
                                        Toast.LENGTH_LONG).show();
                            } else {
                                Toast.makeText(MainActivity.this, "この端末では、一時的な解除は使えません。",
                                        Toast.LENGTH_LONG).show();
                            }
                        } else {
                            confirmRelease();
                        }
                    }
                })
                .setNegativeButton("閉じる", null)
                .show();
    }

    private void confirmRelease() {
        new AlertDialog.Builder(this)
                .setTitle("キオスクを終了しますか")
                .setMessage("固定表示とデバイスオーナーを解除します。解除後は、通常の端末として使えます。")
                .setPositiveButton("終了する", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        KioskPolicy.release(MainActivity.this);
                        Config.clear(MainActivity.this);
                        render();
                        Toast.makeText(MainActivity.this, "キオスクを終了しました。", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    // ---- WebView ----

    private boolean isAllowedUri(Uri uri) {
        String host = Config.allowedHost(this);
        return host != null
                && "https".equalsIgnoreCase(uri.getScheme())
                && host.equalsIgnoreCase(uri.getHost());
    }

    private void showOfflinePage() {
        errorShown = true;
        String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='font-family:sans-serif;text-align:center;padding:48px 16px;color:#333'>"
                + "<h2>接続できません</h2><p>ネットワークを確認しています。つながると自動で表示します。</p></body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
        handler.removeCallbacks(retry);
        handler.postDelayed(retry, RETRY_MS);
    }

    private final class KioskWebViewClient extends WebViewClient {
        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            trustedBoard = false;
            wakeBoardUrl = null;
            if (recoveringBoard && !java.util.Objects.equals(Config.url(MainActivity.this), url)) {
                Uri uri = Uri.parse(url);
                if (!isAllowedUri(uri) || !("/".equals(uri.getPath()) || "/signage".equals(uri.getPath()))) {
                    recoveringBoard = false;
                }
            }
            pageGeneration++;
            if (remoteBoard != null) remoteBoard.close(true);
        }

        @Override
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            if (view != web) return true;
            wakeBoardUrl = null;
            boolean recover = (trustedBoard || recoveringBoard) && active
                    && filePathCallback == null && pendingCameraRequest == null;
            trustedBoard = false;
            pageGeneration++;
            if (remoteBoard != null) remoteBoard.close(true);
            root.removeAllViews();
            web = null;
            view.destroy();
            int attempt = ++recoveryAttempts;
            Button restore = new Button(MainActivity.this);
            restore.setText("表示を開き直す");
            restore.setOnClickListener(button -> render());
            root.addView(restore);
            if (recover && attempt <= 3) {
                recoveringBoard = true;
                handler.postDelayed(() -> {
                    if (active && web == null && recoveringBoard) render();
                    else if (web == null) recoveryFailed = recoveringBoard;
                }, 2_000L << (attempt - 1));
            } else {
                recoveryFailed = recover;
                recoveringBoard = false;
            }
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            // 設定した接続先のホスト以外は開かない
            return !isAllowedUri(request.getUrl());
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                showOfflinePage();
            }
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            if (request.isForMainFrame() && response.getStatusCode() >= 500) {
                showOfflinePage();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (!errorShown) {
                handler.removeCallbacks(retry);
            }
        }
    }

    private final class KioskChromeClient extends WebChromeClient {
        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    // カメラのみ、設定した接続先のページにだけ許可する。マイク等は許可しない。
                    boolean cameraOnly = request.getResources().length > 0;
                    for (String r : request.getResources()) {
                        if (!PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) {
                            cameraOnly = false;
                        }
                    }
                    if (!cameraOnly || !isAllowedUri(request.getOrigin())) {
                        request.deny();
                        return;
                    }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(request.getResources());
                    } else {
                        pendingCameraRequest = request;
                        requestPermissions(new String[] {Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                }
            });
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                FileChooserParams fileChooserParams) {
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(null);
            }
            filePathCallback = callback;
            try {
                startActivityForResult(fileChooserParams.createIntent(), REQ_FILE);
            } catch (Exception e) {
                filePathCallback = null;
                return false;
            }
            return true;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA || pendingCameraRequest == null) {
            return;
        }
        PermissionRequest request = pendingCameraRequest;
        pendingCameraRequest = null;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            request.grant(request.getResources());
        } else {
            request.deny();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && filePathCallback != null) {
            filePathCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            filePathCallback = null;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
