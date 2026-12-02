package jp.siztec.portalkiosk;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.WindowManager;

/** 点灯要求に専用の前面ライフサイクルを作る。内容は描画せず、ロック解除もしない。 */
public final class WakeScreenActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long deadline;
    private final Runnable finishWhenLit = new Runnable() {
        @Override public void run() {
            if (getWindowManager().getDefaultDisplay().getState() == Display.STATE_ON
                    || SystemClock.elapsedRealtime() >= deadline) {
                finish();
            } else {
                handler.postDelayed(this, 200);
            }
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!KioskPolicy.isDeviceOwner(this)) {
            finish();
            return;
        }
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        deadline = SystemClock.elapsedRealtime() + 7_000;
        handler.postDelayed(finishWhenLit, 200);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(finishWhenLit);
        super.onDestroy();
    }
}
