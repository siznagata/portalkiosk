package jp.siztec.portalkiosk;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 更新・再起動は、再開後に結果を確認してから報告する。 */
final class KioskOperationReceipt {
    private KioskOperationReceipt() {}

    private static SharedPreferences store(Context context) {
        return context.getSharedPreferences("kiosk_operation_receipt", Context.MODE_PRIVATE);
    }

    private static String registration(Context context) {
        String url = Config.url(context);
        if (url == null) return "";
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(hash, android.util.Base64.NO_WRAP);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static int bootCount(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    static boolean prepare(Context context, String id, String kind, int value) {
        return store(context).edit().clear().putString("id", id).putString("kind", kind)
                .putInt("expected", value).putString("registration", registration(context)).commit();
    }

    static void failed(Context context, String id) {
        if (id != null && id.equals(id(context))) store(context).edit().putBoolean("failed", true).apply();
    }

    static void activityStarted(Context context) {
        if ("restart_app".equals(store(context).getString("kind", ""))) {
            store(context).edit().putBoolean("recreated", true).apply();
        }
    }

    static String id(Context context) {
        SharedPreferences receipt = store(context);
        return registration(context).equals(receipt.getString("registration", null))
                ? receipt.getString("id", null) : null;
    }

    static Boolean outcome(Context context) {
        SharedPreferences receipt = store(context);
        if (receipt.getBoolean("failed", false)) return false;
        int expected = receipt.getInt("expected", -1);
        return switch (receipt.getString("kind", "")) {
            case "restart_app" -> receipt.getBoolean("recreated", false) ? Boolean.TRUE : null;
            case "update_app" -> Updater.currentVersionCode(context) == expected ? Boolean.TRUE : null;
            case "reboot_device" -> bootCount(context) > expected && expected >= 0 ? Boolean.TRUE : null;
            default -> null;
        };
    }

    static void clear(Context context, String id) {
        if (id != null && id.equals(id(context))) store(context).edit().clear().apply();
    }
}
