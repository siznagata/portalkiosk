package jp.siztec.portalkiosk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

import java.lang.ref.WeakReference;

/** Activityの再作成・画面消灯とは独立して監視する。画面と入力は前面Activityにだけ委譲する。 */
public final class KioskTelemetryService extends Service {
    private static final String CHANNEL = "kiosk_telemetry";
    private static WeakReference<MainActivity> attached = new WeakReference<>(null);
    private static long lastTouchAt = -1;
    private KioskMonitor monitor;

    static void attach(MainActivity activity) {
        attached = new WeakReference<>(activity);
    }

    static MainActivity activity() {
        return attached.get();
    }

    static void recordTouch(long at) {
        lastTouchAt = at;
    }

    static long lastTouch() {
        return lastTouchAt;
    }

    static void detach(MainActivity activity) {
        if (attached.get() == activity) attached.clear();
    }

    static void sync(Context context) {
        Intent intent = new Intent(context, KioskTelemetryService.class);
        if (!Config.isConfigured(context)) {
            context.stopService(intent);
            return;
        }
        try {
            context.startForegroundService(intent);
        } catch (RuntimeException failure) {
            // 起動を許可しない端末では、次に前面へ戻ったときに再試行する。
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Config.isConfigured(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "掲示端末の監視",
                NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle("掲示端末を監視中").setOngoing(true).build());
        if (monitor == null) {
            monitor = new KioskMonitor(this);
            monitor.start();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (monitor != null) monitor.stop();
        super.onDestroy();
    }
}
