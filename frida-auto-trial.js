// frida-auto-trial.js — Google AI Ultra trial: discover + activate
// 博客：https://blog.caowo.de/
// 发卡网：https://faka.cdkey.si/
//
// Usage:
//   frida -H 127.0.0.1:<PORT> -p <PID> -l frida-auto-trial.js
//
// This script is only a loader: it finds the current Activity, loads
// module.apk and hands the whole flow to com.frida.module.BillingBridge.
//
// The listeners deliberately live in Java, not here. BillingClient invokes
// them from its own executor thread, and calling a Frida-registered proxy from
// that thread segfaults the process (art_quick_generic_jni_trampoline into
// unmapped memory). A plain Java listener on the same thread is fine.
//
// Logcat tag: AutoTrial

// ===== CONFIG (auto-trial.sh patches these) =====
var MODE = "activate";           // "list" | "activate"
var TARGET_PRODUCT = "auto";     // "auto" | "g1.play.ai.pro" | "g1.play.20tb"
var PREFER_DURATION = "longest"; // "longest" | "1mo" | "3mo" | "6mo" | "12mo"
var MODULE_APK = "/data/local/tmp/module.apk";
// ===== END CONFIG =====

Java.perform(function () {
    var TAG = "AutoTrial";
    var Log = Java.use("android.util.Log");

    // --- Current Activity ---
    var Activity = Java.use("android.app.Activity");
    var ActivityThread = Java.use("android.app.ActivityThread");
    var app = ActivityThread.currentApplication();
    if (app == null) {
        Log.e(TAG, "=== NO_ACTIVITY ===");
        return;
    }

    var activity = null;
    try {
        var records = ActivityThread.currentActivityThread().mActivities.value;
        var it = records.values().iterator();
        while (it.hasNext()) {
            var record = it.next();
            var field = record.getClass().getDeclaredField("activity");
            field.setAccessible(true);
            var candidate = Java.cast(field.get(record), Activity);
            if (!candidate.isFinishing() && !candidate.isDestroyed()) {
                activity = candidate;
                break;
            }
        }
    } catch (e) {
        Log.e(TAG, "=== NO_ACTIVITY " + e + " ===");
        return;
    }
    if (activity === null) {
        Log.e(TAG, "=== NO_ACTIVITY ===");
        return;
    }

    // --- Load BillingBridge from module APK ---
    var context = app.getApplicationContext();
    var DexClassLoader = Java.use("dalvik.system.DexClassLoader");
    var dexLoader = DexClassLoader.$new(
        MODULE_APK,
        context.getCodeCacheDir().getAbsolutePath(),
        null,
        context.getClassLoader()
    );
    Java.classFactory.loader = dexLoader;

    var BillingBridge = Java.use("com.frida.module.BillingBridge");
    BillingBridge.run(activity, MODE, TARGET_PRODUCT, PREFER_DURATION);
});
