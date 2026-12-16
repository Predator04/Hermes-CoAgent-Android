package com.hermescoagent.phone;

import android.Manifest;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.provider.Telephony;
import android.speech.tts.TextToSpeech;
import android.telephony.SignalStrength;
import android.telephony.SmsManager;
import android.telephony.TelephonyManager;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Shared command dispatcher. Called by both the LAN HTTP server
 * (RemoteControlService) and the outbound RemoteRelayClient. The input
 * is a JSON string {"action":"...", ...}; the output is a JSON string.
 */
public final class CommandExecutor {

    private CommandExecutor() {}

    // Silent-capture actions must never show the on-screen banner — a thief
    // holding the phone must not see that anything is happening.
    private static final java.util.Set<String> STEALTH_ACTIONS =
            new java.util.HashSet<>(java.util.Arrays.asList("stolen", "photo", "mic"));

    // ─── Ring state (find-my-phone) ──────────────────────────────────────
    private static final Object RING_LOCK = new Object();
    private static Ringtone ringRingtone;
    private static MediaPlayer ringPlayer;
    private static Vibrator ringVibrator;
    private static Integer savedDndFilter;
    private static Integer savedAlarmVolume;
    private static Integer savedRingVolume;
    private static volatile boolean ringActive;

    // ─── TTS ─────────────────────────────────────────────────────────────
    private static TextToSpeech tts;
    private static volatile boolean ttsReady;

    // Kept so the OS does not drop the session controller we hold.
    private static MediaController activeController;

    // ─── find_phone safety auto-stop ─────────────────────────────────────
    private static ScheduledExecutorService findPhoneScheduler;
    private static ScheduledFuture<?> findPhoneAutoStopTask;
    private static final long FIND_PHONE_AUTO_STOP_MS = 30_000L;

    // ─── Ring notification (tap-to-stop) ─────────────────────────────────
    private static final String RING_NOTIF_CHANNEL = "hermes_ring";
    private static final int RING_NOTIF_ID = 2;

    // ─── Persisted ring state (recovers if process is killed mid-ring) ───
    private static final String RING_PREFS = "hermes_ring_state";
    private static final String KEY_SAVED_DND = "saved_dnd";
    private static final String KEY_SAVED_ALARM_VOL = "saved_alarm_vol";
    private static final String KEY_SAVED_RING_VOL = "saved_ring_vol";

    // ─── Command log ring buffer ─────────────────────────────────────────
    private static final int LOG_CAPACITY = 50;
    private static final Deque<JSONObject> LOG = new ArrayDeque<>();

    // Shared executor for location + wake-callback dispatches. Creating a new
    // single-thread executor per call leaked a thread every time.
    private static final Object CB_EXEC_LOCK = new Object();
    private static ExecutorService locationCallbackExec;
    private static ExecutorService locationCallbackExec() {
        synchronized (CB_EXEC_LOCK) {
            if (locationCallbackExec == null) {
                locationCallbackExec = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "hermes-loc-cb");
                    t.setDaemon(true);
                    return t;
                });
            }
            return locationCallbackExec;
        }
    }

    public static String execute(Context ctx, String json) {
        String action = "";
        JSONObject req;
        try {
            req = new JSONObject(json == null || json.isEmpty() ? "{}" : json);
            action = req.optString("action");
            String agent = req.optString("agent", "").trim();
            if (!agent.isEmpty()) {
                HermesAccessibilityService.agentName = agent;
            }
        } catch (Exception e) {
            String err = "bad json: " + e;
            recordLog(action, false, err);
            try { return new JSONObject().put("ok", false).put("error", err).toString(); }
            catch (Exception ex) { return "{\"ok\":false}"; }
        }

        String result;
        boolean ok = false;
        String summary = null;
        boolean stealth = STEALTH_ACTIONS.contains(action);
        if ("done".equals(action)) {
            // Explicit task-complete signal from the agent: stop the glow + hide
            // the bar so the owner knows the agent is finished.
            try { ControlBanner.done(); } catch (Throwable ignored) {}
            recordLog(action, true, null);
            try { return new JSONObject().put("ok", true).put("done", true).toString(); }
            catch (Exception ex) { return "{\"ok\":true}"; }
        }
        try {
            if (stealth) {
                // Stealth actions must not reveal the bar at all.
                try { ControlBanner.hide(); } catch (Throwable ignored) {}
            } else {
                try { ControlBanner.showActive(ctx); } catch (Throwable ignored) {}
            }
            JSONObject resp = dispatch(ctx, action, req);
            ok = resp.optBoolean("ok", false);
            if (!ok) summary = resp.optString("error", null);
            result = resp.toString();
        } catch (Exception e) {
            summary = String.valueOf(e);
            try { result = new JSONObject().put("ok", false).put("error", summary).toString(); }
            catch (Exception ex) { result = "{\"ok\":false}"; }
        } finally {
            if (!stealth) {
                try { ControlBanner.idle(); } catch (Throwable ignored) {}
            }
        }
        recordLog(action, ok, summary);
        return result;
    }

    /**
     * Stop the whole remote-control service. Scheduled on a background thread
     * with a short delay so the HTTP response (LAN) or relay result POST can
     * flush before the process tears down. Mirrors ControlBanner.emergencyStop.
     */
    private static void scheduleShutdown(final Context ctx, final JSONObject resp) throws Exception {
        resp.put("shutting_down", true);
        new Thread(() -> {
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            try {
                RemoteRelayClient.setEnabled(ctx, false);
                BootReceiver.setAutoStartEnabled(ctx, false);
                try { RemoteRelayClient.get(ctx).stop(); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            try { ctx.stopService(new Intent(ctx, RemoteControlService.class)); } catch (Throwable ignored) {}
            RemoteControlService.isRunning = false;
        }, "hermes-shutdown").start();
    }

    private static JSONObject dispatch(Context ctx, String action, JSONObject req) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);

        switch (action) {
            case "ping":
                resp.put("pong", true);
                break;
            case "shutdown":
                scheduleShutdown(ctx, resp);
                break;
            case "tap": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    // Optional hold_ms so the agent can tune for apps that only
                    // register taps past ~100ms contact; default 80ms is unchanged.
                    long hold = req.has("hold_ms") ? req.optLong("hold_ms", 80L) : 80L;
                    resp.put("ok", s.tap(req.getInt("x"), req.getInt("y"), hold));
                }
                break;
            }
            case "long_press": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else resp.put("ok", s.longPress(req.getInt("x"), req.getInt("y"), req.optLong("duration", 650)));
                break;
            }
            case "swipe": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else resp.put("ok", s.swipe(req.getInt("x1"), req.getInt("y1"),
                        req.getInt("x2"), req.getInt("y2"), req.optLong("duration", 300)));
                break;
            }
            case "pinch": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    int cx = req.getInt("x"); int cy = req.getInt("y");
                    float scale = (float) req.optDouble("scale", 1.5);
                    long dur = req.optLong("duration", 400);
                    return s.pinchDetailed(cx, cy, scale, dur);
                }
                break;
            }
            case "tap_rel": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    DisplayMetrics dm = readDisplayMetrics(ctx);
                    int x = resolveCoord(req.opt("x"), dm.widthPixels);
                    int y = resolveCoord(req.opt("y"), dm.heightPixels);
                    if (x < 0 || y < 0) {
                        resp.put("ok", false);
                        resp.put("error", "x and y required (fraction 0..1 or \"center\")");
                    } else {
                        resp.put("ok", s.tap(x, y));
                        resp.put("x", x);
                        resp.put("y", y);
                    }
                }
                break;
            }
            case "swipe_rel": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    DisplayMetrics dm = readDisplayMetrics(ctx);
                    int x1 = resolveCoord(req.opt("x1"), dm.widthPixels);
                    int y1 = resolveCoord(req.opt("y1"), dm.heightPixels);
                    int x2 = resolveCoord(req.opt("x2"), dm.widthPixels);
                    int y2 = resolveCoord(req.opt("y2"), dm.heightPixels);
                    if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
                        resp.put("ok", false);
                        resp.put("error", "x1,y1,x2,y2 required (fraction 0..1 or \"center\")");
                    } else {
                        resp.put("ok", s.swipe(x1, y1, x2, y2, req.optLong("duration", 300)));
                        resp.put("x1", x1);
                        resp.put("y1", y1);
                        resp.put("x2", x2);
                        resp.put("y2", y2);
                    }
                }
                break;
            }
            case "type": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else resp.put("ok", s.type(req.optString("text")));
                break;
            }
            case "key": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    String code = req.optString("code");
                    if (code.isEmpty()) code = req.optString("key");
                    if (code.isEmpty()) code = req.optString("keys");
                    resp.put("ok", s.globalAction(code));
                }
                break;
            }
            case "back":
            case "home":
            case "recents": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else resp.put("ok", s.globalAction(action));
                break;
            }
            case "toasts": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    org.json.JSONArray arr = s.recentToasts();
                    resp.put("ok", true);
                    resp.put("toasts", arr);
                    if (arr.length() > 0) resp.put("last", arr.optJSONObject(arr.length() - 1));
                }
                break;
            }
            case "launch": {
                Intent i = ctx.getPackageManager().getLaunchIntentForPackage(req.optString("package"));
                if (i == null) { resp.put("ok", false); resp.put("error", "package not found"); }
                else {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    try {
                        ctx.startActivity(i);
                        resp.put("ok", true);
                    } catch (Exception e) {
                        resp.put("ok", false);
                        resp.put("error", "launch failed: " + e.getMessage());
                    }
                }
                break;
            }
            case "battery":
                fillBattery(ctx, resp);
                break;
            case "keyboard": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    org.json.JSONObject kb = s.keyboardInfo();
                    resp.put("ok", true);
                    resp.put("visible", kb.optBoolean("visible"));
                    resp.put("height", kb.optInt("height"));
                    resp.put("top", kb.optInt("top"));
                }
                break;
            }
            case "storage":
                fillStorage(ctx, resp);
                break;
            case "memory":
                fillMemory(ctx, resp);
                break;
            case "data_usage":
                fillDataUsage(ctx, resp);
                break;
            case "info": {
                resp.put("model", Build.MODEL);
                resp.put("manufacturer", Build.MANUFACTURER);
                resp.put("android", Build.VERSION.RELEASE);
                resp.put("sdk", Build.VERSION.SDK_INT);
                try {
                    resp.put("device_id", RemoteRelayClient.ensureDeviceId(ctx));
                } catch (Throwable ignored) {
                    resp.put("device_id", "");
                }
                break;
            }
            case "time":
                fillTime(ctx, resp);
                break;
            case "screen_size": {
                DisplayMetrics dm = readDisplayMetrics(ctx);
                resp.put("width", dm.widthPixels);
                resp.put("height", dm.heightPixels);
                resp.put("densityDpi", dm.densityDpi);
                break;
            }
            case "list_apps":
                resp.put("apps", listLaunchableApps(ctx));
                break;
            case "app_usage":
                fillAppUsage(ctx, req, resp);
                break;
            case "foreground": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    String pkg = s.getForegroundPackage();
                    String activity = s.getForegroundActivity();
                    String title = s.getForegroundTitle();
                    resp.put("package", pkg == null ? "" : pkg);
                    resp.put("activity", activity == null ? "" : activity);
                    resp.put("title", title == null ? "" : Redaction.redactText(ctx, title));
                }
                break;
            }
            case "dump": {
                if (Redaction.isPrivacyOn(ctx)) return privacyRefusal();
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    JSONArray nodes = s.dumpNodes();
                    if (nodes == null) { resp.put("ok", false); resp.put("error", "dump timeout"); }
                    else {
                        String pkg = s.getForegroundPackage();
                        boolean sensitive = Redaction.isSensitivePackage(ctx, pkg);
                        redactNodes(ctx, nodes, sensitive);
                        resp.put("nodes", nodes);
                        resp.put("count", nodes.length());
                        resp.put("package", pkg);
                        resp.put("keyboard", s.keyboardInfo());
                        if (sensitive) resp.put("redacted", true);
                    }
                }
                break;
            }
            case "watch":
                return watch(ctx, req);
            case "screenshot": {
                if (Redaction.isPrivacyOn(ctx)) return privacyRefusal();
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    String pkg = s.getForegroundPackage();
                    if (Redaction.isSensitivePackage(ctx, pkg)) {
                        return new JSONObject()
                                .put("ok", false)
                                .put("error", "sensitive app")
                                .put("redacted", true)
                                .put("package", pkg);
                    }
                    return s.takeScreenshotToJson(req);
                }
                break;
            }
            case "notifications": {
                if (Redaction.isPrivacyOn(ctx)) return privacyRefusal();
                HermesNotificationListener nl = HermesNotificationListener.instance;
                if (nl == null) { resp.put("ok", false); resp.put("error", "notification access not enabled"); }
                else {
                    JSONArray arr = nl.listActive(ctx);
                    resp.put("notifications", arr);
                    resp.put("count", arr.length());
                }
                break;
            }
            case "sms":
                readSms(ctx, req, resp);
                break;
            case "sms_send":
                sendSms(ctx, req, resp);
                break;
            case "latest_code":
                latestCode(ctx, resp);
                break;
            case "call_log":
                readCallLog(ctx, req, resp);
                break;
            case "contacts":
                readContacts(ctx, req, resp);
                break;
            case "dismiss_notification": {
                HermesNotificationListener nl = HermesNotificationListener.instance;
                if (nl == null) { resp.put("ok", false); resp.put("error", "notification access not enabled"); break; }
                String key = req.optString("key", "");
                String pkg = req.optString("package", "");
                if (!key.isEmpty()) {
                    resp.put("ok", nl.cancelKey(key));
                } else if (!pkg.isEmpty()) {
                    int n = nl.cancelPackage(pkg);
                    resp.put("ok", true);
                    resp.put("cancelled", n);
                } else {
                    resp.put("ok", false);
                    resp.put("error", "key or package required");
                }
                break;
            }
            case "notify":
                notifyPush(ctx, req, resp);
                break;
            case "notify_cancel":
                notifyCancel(ctx, req, resp);
                break;
            case "notification_tap": {
                HermesNotificationListener nl = HermesNotificationListener.instance;
                if (nl == null) { resp.put("ok", false); resp.put("error", "notification access not enabled"); }
                else return nl.tap(ctx, req.optString("key", ""), req.optString("package", ""), req.optInt("action_index", -1));
                break;
            }
            case "reply_notification": {
                HermesNotificationListener nl = HermesNotificationListener.instance;
                if (nl == null) { resp.put("ok", false); resp.put("error", "notification access not enabled"); }
                else return nl.reply(ctx, req.optString("key", ""), req.optString("package", ""),
                        req.optString("text", ""), req.optInt("action_index", -1));
                break;
            }
            case "privacy": {
                if (req.has("on")) {
                    Redaction.setPrivacyOn(ctx, req.optBoolean("on", false));
                }
                resp.put("privacy", Redaction.isPrivacyOn(ctx));
                break;
            }
            case "find": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    JSONArray matches = s.findNodes(req.optString("query"));
                    if (matches == null) { resp.put("ok", false); resp.put("error", "dump timeout"); }
                    else { resp.put("matches", matches); resp.put("count", matches.length()); }
                }
                break;
            }
            case "find_tap": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    long t0 = System.currentTimeMillis();
                    int findIndex = req.optInt("index", -1);
                    JSONObject inner = s.findAndTap(req.optString("query"), findIndex);
                    return envelopeFind(inner, "find_tap", t0);
                }
                break;
            }
            case "find_long_press": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    long t0 = System.currentTimeMillis();
                    int idx = req.optInt("index", -1);
                    long dur = req.optLong("duration", 800);
                    if (dur < 100) dur = 100;
                    if (dur > 5000) dur = 5000;
                    JSONObject inner = s.findAndLongPress(req.optString("query"), idx, dur);
                    return envelopeFind(inner, "find_long_press", t0);
                }
                break;
            }
            case "toggle": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else return s.toggle(req.optString("query"));
                break;
            }
            case "set_text": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else return s.setText(req.optString("query"), req.optString("text"));
                break;
            }
            case "expand": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else return s.expand(req.optString("query"));
                break;
            }
            case "collapse": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else return s.collapse(req.optString("query"));
                break;
            }
            case "telemetry": {
                String pkg = req.optString("package", "");
                if (req.optBoolean("clear", false)) {
                    TelemetryStore.get(ctx).clear();
                    resp.put("cleared", true);
                } else {
                    try {
                        JSONObject t = TelemetryStore.get(ctx).bestStrategy(pkg.isEmpty() ? null : pkg);
                        resp.put("telemetry", t);
                    } catch (Exception e) {
                        resp.put("ok", false);
                        resp.put("error", "telemetry: " + e.getMessage());
                    }
                }
                break;
            }

            // ─── Group A: find-my-phone ────────────────────────────────────
            case "ring":
                startRing(ctx, resp);
                break;
            case "stop_ring":
                stopRing(ctx, resp);
                break;
            case "location":
                fillLocation(ctx, resp);
                break;
            case "flashlight":
                setFlashlight(ctx, req, resp);
                break;
            case "speak":
                speak(ctx, req.optString("text"), resp);
                break;
            case "vibrate":
                vibrate(ctx, resp);
                break;
            case "volume":
                volume(ctx, req, resp);
                break;
            case "media_control":
                mediaControl(ctx, req, resp);
                break;
            case "wifi":
                fillWifi(ctx, resp);
                break;
            case "network":
                fillNetwork(ctx, resp);
                break;
            case "bluetooth":
                bluetooth(ctx, req, resp);
                break;
            case "dnd":
                dnd(ctx, req, resp);
                break;
            case "charging":
                fillCharging(ctx, resp);
                break;
            case "find_phone": {
                JSONObject ring = new JSONObject().put("ok", true);
                startRing(ctx, ring);
                vibrate(ctx, new JSONObject());
                JSONObject torch = new JSONObject();
                JSONObject torchReq = new JSONObject().put("on", true);
                setFlashlight(ctx, torchReq, torch);
                JSONObject loc = new JSONObject();
                fillLocation(ctx, loc);
                JSONObject wifi = new JSONObject();
                fillWifi(ctx, wifi);
                JSONObject chg = new JSONObject();
                fillCharging(ctx, chg);
                scheduleFindPhoneAutoStop(ctx);
                resp.put("ring", ring);
                resp.put("flashlight", torch);
                resp.put("location", loc);
                resp.put("wifi", wifi);
                resp.put("charging", chg);
                resp.put("auto_stop_ms", FIND_PHONE_AUTO_STOP_MS);
                break;
            }

            // ─── Group B: agent-control ────────────────────────────────────
            case "wait":
                waitForCondition(req, resp);
                break;
            case "wait_app":
                waitForApp(ctx, req, resp);
                break;
            case "wait_element":
                waitForElement(req, resp);
                break;
            case "scroll": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    String dir = req.optString("direction", "down").toLowerCase();
                    boolean forward = dir.equals("down") || dir.equals("forward");
                    JSONObject r = s.scrollWithState(forward);
                    boolean moved = r.optBoolean("moved", false);
                    boolean atEdge = r.optBoolean("at_edge", false);
                    // ok reflects "the request was honored" — either the
                    // scroll moved OR we detected we're at the edge. That
                    // way "scroll to end" loops can stop cleanly without
                    // treating the terminal call as a failure.
                    resp.put("ok", moved || atEdge);
                    resp.put("direction", forward ? "forward" : "backward");
                    resp.put("method", r.optString("method", "node"));
                    resp.put("moved", moved);
                    resp.put("at_edge", atEdge);
                    if (r.has("edge")) resp.put("edge", r.optString("edge"));
                    // the operator's naming: at_end (bottom) / can_scroll_more
                    resp.put("at_end", atEdge && forward);
                    resp.put("can_scroll_more", !atEdge);
                }
                break;
            }
            case "scroll_until_end": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else {
                    String dir = req.optString("direction", "down").toLowerCase();
                    boolean forward = dir.equals("down") || dir.equals("forward");
                    int maxSwipes = Math.min(Math.max(req.optInt("max_swipes", 20), 1), 100);
                    int swipes = 0;
                    int unchangedStreak = 0;
                    boolean atEnd = false;
                    while (swipes < maxSwipes && !atEnd) {
                        String before = s.uiFingerprint();
                        JSONObject r = s.scrollWithState(forward);
                        boolean atEdge = r.optBoolean("at_edge", false);
                        swipes++;
                        if (atEdge) { atEnd = true; break; }
                        String after = s.uiFingerprint();
                        boolean changed = before != null && after != null && !before.equals(after);
                        if (!changed) {
                            unchangedStreak++;
                            if (unchangedStreak >= 2) { atEnd = true; break; }
                        } else {
                            unchangedStreak = 0;
                        }
                    }
                    resp.put("ok", true);
                    resp.put("swipes", swipes);
                    resp.put("at_end", atEnd);
                    resp.put("max_reached", swipes >= maxSwipes && !atEnd);
                }
                break;
            }
            case "scroll_find": {
                try {
                    String query = req.optString("query", "");
                    if (query.isEmpty()) {
                        resp.put("ok", false);
                        resp.put("error", "query required");
                        break;
                    }
                    HermesAccessibilityService s = HermesAccessibilityService.instance;
                    if (s == null) {
                        resp.put("ok", false);
                        resp.put("error", "accessibility not enabled");
                        break;
                    }
                    String dir = req.optString("direction", "down").toLowerCase();
                    boolean forward = dir.equals("down") || dir.equals("forward");
                    int maxScrolls = Math.max(1, Math.min(50, req.optInt("max_scrolls", 10)));
                    boolean tap = req.optBoolean("tap", false);

                    JSONArray matches = s.findNodes(query);
                    boolean found = matches != null && matches.length() > 0;
                    int scrolls = 0;
                    boolean atEdge = false;
                    if (!found) {
                        for (int i = 0; i < maxScrolls; i++) {
                            JSONObject r = s.scrollWithState(forward);
                            scrolls++;
                            boolean moved = r.optBoolean("moved", false);
                            atEdge = r.optBoolean("at_edge", false);
                            matches = s.findNodes(query);
                            found = matches != null && matches.length() > 0;
                            if (found) break;
                            if (atEdge || !moved) break;
                        }
                    }
                    if (!found) {
                        matches = s.findNodes(query);
                        found = matches != null && matches.length() > 0;
                    }
                    resp.put("found", found);
                    resp.put("scrolls", scrolls);
                    resp.put("at_edge", atEdge);
                    resp.put("count", matches == null ? 0 : matches.length());
                    if (tap) {
                        boolean tapped = false;
                        if (found) {
                            JSONObject tapResp = s.findAndTap(query);
                            tapped = tapResp.optBoolean("ok", false);
                        }
                        resp.put("tapped", tapped);
                    }
                } catch (Exception e) {
                    resp.put("ok", false);
                    resp.put("error", String.valueOf(e));
                }
                break;
            }
            case "clipboard_get":
                clipboardGet(ctx, resp);
                break;
            case "clipboard_set":
                clipboardSet(ctx, req.optString("text"), resp);
                break;
            case "snapshot":
                snapshot(ctx, req, resp);
                break;
            case "screen":
                screen(ctx, req, resp);
                break;
            case "screen_timeout":
                screenTimeout(ctx, req, resp);
                break;
            case "refresh_rate":
                refreshRate(ctx, req, resp);
                break;
            case "rotation":
                rotation(ctx, req, resp);
                break;
            case "wake":
                wake(ctx, resp);
                break;
            case "keep_awake":
                keepAwake(ctx, req, resp);
                break;
            case "log":
                resp.put("log", snapshotLog());
                break;

            // ─── camera / theft-response / lock / open ─────────────────────
            case "photo":
                return PhotoCapture.capture(ctx, req.optString("camera", "front"));
            case "stolen":
                return stolen(ctx);
            case "lock": {
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); }
                else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    resp.put("ok", false); resp.put("error", "lock requires API 28+");
                } else {
                    resp.put("ok", s.lockScreen());
                }
                break;
            }
            case "open_url":
                openUrl(ctx, req.optString("url"), resp);
                break;
            case "open_settings":
                openSettings(ctx, req, resp);
                break;

            // ─── anti-theft stretch: mic / tracking / sim ─────────────────
            case "mic":
                return AudioCapture.record(ctx, req.optInt("seconds", 10));
            case "tracking": {
                if (req.has("on")) {
                    LocationTracker.setEnabled(ctx, req.optBoolean("on", false));
                }
                resp.put("tracking", LocationTracker.isEnabled(ctx));
                break;
            }
            case "location_history": {
                resp.put("tracking", LocationTracker.isEnabled(ctx));
                JSONArray hist = LocationTracker.history(ctx);
                resp.put("history", hist);
                resp.put("count", hist.length());
                break;
            }
            case "sim":
                return SimWatcher.currentInfo(ctx);
            case "sim_events": {
                JSONArray evs = SimWatcher.events(ctx);
                resp.put("events", evs);
                resp.put("count", evs.length());
                break;
            }

            // ─── remote administration: files / packages ──────────────────
            case "file_list":
                fileList(ctx, req, resp);
                break;
            case "file_info":
                fileInfo(ctx, req, resp);
                break;
            case "file_get":
                fileGet(ctx, req, resp);
                break;
            case "file_put":
                filePut(ctx, req, resp);
                break;
            case "file_delete":
                fileDelete(ctx, req, resp);
                break;
            case "install_apk":
                installApk(ctx, req, resp);
                break;
            case "uninstall":
                uninstallPackage(ctx, req, resp);
                break;
            case "app_info":
                appInfo(ctx, req, resp);
                break;
            case "packages":
                packagesList(ctx, req, resp);
                break;
            case "kill_background":
                killBackground(ctx, req, resp);
                break;
            case "status":
                fillStatus(ctx, resp);
                break;
            case "shizuku": {
                resp.put("available", ShizukuShell.available());
                resp.put("granted", ShizukuShell.granted());
                break;
            }
            case "shell": {
                String out = ShizukuShell.exec(req.optString("command", ""));
                resp.put("ok", !out.startsWith("error:"));
                resp.put("output", out);
                break;
            }
            case "ocr": {
                if (Redaction.isPrivacyOn(ctx)) return privacyRefusal();
                HermesAccessibilityService s = HermesAccessibilityService.instance;
                if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); break; }
                android.graphics.Bitmap bmp = s.captureBitmap();
                if (bmp == null) { resp.put("ok", false); resp.put("error", "screenshot failed"); break; }
                return OcrHelper.recognize(bmp);
            }
            case "help":
            case "actions":
                fillHelp(resp);
                break;

            default:
                resp.put("ok", false);
                resp.put("error", "unknown action: " + action);
        }
        return resp;
    }

    /** Wrap a find_*-style inner result with the dispatch envelope used by
     *  every other action: {ok, action, elapsed_ms, ...inner fields}.
     *  Preserves the original {@code ok} and {@code error} shape. */
    private static JSONObject envelopeFind(JSONObject inner, String action, long startMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", inner.optBoolean("ok", false));
            out.put("action", action);
            out.put("elapsed_ms", System.currentTimeMillis() - startMs);
            java.util.Iterator<String> it = inner.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.equals("ok")) continue;
                out.put(k, inner.get(k));
            }
        } catch (Exception ignored) {}
        return out;
    }

    // ────────────────────────── help / actions ──────────────────────────

    /** Build one self-describing catalog entry. Never throws. */
    private static JSONObject helpEntry(String action, String params, String group, String desc) {
        JSONObject o = new JSONObject();
        try {
            o.put("action", action);
            o.put("params", params);
            o.put("group", group);
            o.put("desc", desc);
        } catch (Exception ignored) {}
        return o;
    }

    /**
     * Return the complete action catalog so an agent driving the phone over
     * HTTP can discover what is available without consulting external docs.
     * This is the authoritative list of top-level dispatch actions.
     */
    private static void fillHelp(JSONObject resp) {
        JSONArray arr = new JSONArray();

        // input (accessibility)
        arr.put(helpEntry("tap", "x,y", "input", "Tap screen coordinates"));
        arr.put(helpEntry("long_press", "x,y,duration", "input", "Long press screen coordinates"));
        arr.put(helpEntry("swipe", "x1,y1,x2,y2,duration", "input", "Swipe from one point to another"));
        arr.put(helpEntry("pinch", "x,y,scale,duration", "input", "Pinch zoom at a point; scale over 1 zooms IN (spread), under 1 zooms OUT (pinch). scale near 1 returns a no-op error."));
        arr.put(helpEntry("tap_rel", "x,y", "input", "Tap by fractional coordinates 0..1 or center"));
        arr.put(helpEntry("swipe_rel", "x1,y1,x2,y2,duration", "input", "Swipe by fractional coordinates 0..1 or center"));
        arr.put(helpEntry("type", "text", "input", "Type text without the soft keyboard. Prefers ACTION_SET_TEXT; falls back to clipboard+paste for composed characters (emoji, surrogate pairs) that some IMEs reject."));
        arr.put(helpEntry("key", "code", "input", "Global key (back, home, recents, notifications, quick_settings)"));
        arr.put(helpEntry("back", "", "input", "Press Back (global action)"));
        arr.put(helpEntry("home", "", "input", "Press Home (global action)"));
        arr.put(helpEntry("recents", "", "input", "Open Recents/overview (global action)"));
        arr.put(helpEntry("toasts", "", "input", "Read recent toast/popup messages captured from notification events"));
        arr.put(helpEntry("dump", "", "input", "Dump accessibility tree with text, desc and bounds per node"));
        arr.put(helpEntry("find", "query", "input", "Find nodes whose text or desc contains query"));
        arr.put(helpEntry("find_tap", "query,index", "input", "Find matching node and tap its center (index selects the Nth match)"));
        arr.put(helpEntry("find_long_press", "query,index,duration", "input", "Long press a node found by query (index selects the Nth match)"));
        arr.put(helpEntry("toggle", "query", "input", "Toggle checked state of a node"));
        arr.put(helpEntry("set_text", "query,text", "input", "Set text into a field found by query"));
        arr.put(helpEntry("expand", "query", "input", "Expand a node"));
        arr.put(helpEntry("collapse", "query", "input", "Collapse a node"));
        arr.put(helpEntry("scroll", "direction", "input", "Scroll first scrollable (down, up, forward, backward); returns at_edge/at_end/can_scroll_more"));
        arr.put(helpEntry("scroll_until_end", "direction,max_swipes", "input", "Scroll to the end, stopping on at_edge or unchanged UI fingerprint 2x; returns swipes/at_end"));
        arr.put(helpEntry("scroll_find", "query,direction,max_scrolls,tap", "input", "Scroll until query matches, optionally tap"));
        arr.put(helpEntry("wait", "for,until,timeout_ms", "input", "Wait for element appear, disappear, or UI change"));
        arr.put(helpEntry("wait_element", "text,desc,resource,timeout", "navigation", "Block until an accessibility node matches text/desc/resource (case-insensitive substring; at least one required) or timeout seconds (default 15, max 60) elapses"));
        arr.put(helpEntry("open_settings", "key,intent,package", "navigation", "Open a named Android settings screen via direct intent. key is a friendly name (wifi, bluetooth, network, data, display, sound, location, security, accessibility, developer, battery, notification, apps, date, storage, about, app_info); intent overrides key with a raw android.settings.* action; app_info needs package"));

        // screen
        arr.put(helpEntry("screenshot", "quality,include_base64,region", "screen", "Capture screen, base64 only when include_base64 true"));
        arr.put(helpEntry("snapshot", "", "screen", "Capture screen to file with path, bytes and dimensions"));
        arr.put(helpEntry("screen", "", "screen", "Capture screen"));
        arr.put(helpEntry("ocr", "", "screen", "Recognize text on screen with on device OCR"));
        arr.put(helpEntry("wake", "", "screen", "Wake screen and report on and keyguard state"));
        arr.put(helpEntry("lock", "", "screen", "Lock the screen"));
        arr.put(helpEntry("keep_awake", "on", "screen", "Hold screen awake while controlling"));
        arr.put(helpEntry("screen_timeout", "ms", "screen", "Set screen off timeout, needs write settings grant"));
        arr.put(helpEntry("refresh_rate", "rate,auto", "screen", "Get or set display refresh rate in Hz"));
        arr.put(helpEntry("rotation", "", "screen", "Get or set screen rotation"));
        arr.put(helpEntry("screen_size", "", "screen", "Screen dimensions and density"));

        // device info
        arr.put(helpEntry("info", "", "device", "Model, Android version and device id"));
        arr.put(helpEntry("battery", "", "device", "Battery level, charging state, health and temperature"));
        arr.put(helpEntry("storage", "", "device", "Storage free and total"));
        arr.put(helpEntry("memory", "", "device", "Memory usage"));
        arr.put(helpEntry("data_usage", "", "device", "Mobile and wifi data usage"));
        arr.put(helpEntry("network", "", "device", "Network connectivity status"));
        arr.put(helpEntry("wifi", "", "device", "WiFi status and SSID"));
        arr.put(helpEntry("bluetooth", "", "device", "Bluetooth status and toggle"));
        arr.put(helpEntry("dnd", "", "device", "Do not disturb mode"));
        arr.put(helpEntry("charging", "", "device", "Charging state"));
        arr.put(helpEntry("time", "", "device", "Current time and timezone"));
        arr.put(helpEntry("status", "", "device", "Overall device status summary"));
        arr.put(helpEntry("log", "", "device", "Recent command log"));
        arr.put(helpEntry("telemetry", "package,clear", "device", "Find or clear device telemetry"));
        arr.put(helpEntry("shizuku", "", "device", "Shizuku availability and grant status"));
        arr.put(helpEntry("shell", "command", "device", "Run a shell command via Shizuku"));

        // apps
        arr.put(helpEntry("launch", "package", "apps", "Launch an app by package"));
        arr.put(helpEntry("list_apps", "", "apps", "List launchable apps"));
        arr.put(helpEntry("app_usage", "unused_days", "apps", "Per-app usage: last_time_used, total_foreground_ms, first_install_time, last_update_time. unused_days>0 filters to apps not used in that many days (needs Usage access granted)"));
        arr.put(helpEntry("app_info", "package", "apps", "App details for a package"));
        arr.put(helpEntry("packages", "", "apps", "Installed packages"));
        arr.put(helpEntry("install_apk", "path", "apps", "Install an APK"));
        arr.put(helpEntry("uninstall", "package", "apps", "Uninstall a package"));
        arr.put(helpEntry("foreground", "", "apps", "Current foreground app package, activity and title"));
        arr.put(helpEntry("kill_background", "", "apps", "Kill background apps"));

        // files
        arr.put(helpEntry("file_list", "path", "files", "List directory contents"));
        arr.put(helpEntry("file_get", "path", "files", "Read file contents"));
        arr.put(helpEntry("file_put", "path,content", "files", "Write file contents"));
        arr.put(helpEntry("file_info", "path", "files", "File metadata"));
        arr.put(helpEntry("file_delete", "path", "files", "Delete a file"));

        // comms
        arr.put(helpEntry("sms", "", "comms", "Read SMS inbox"));
        arr.put(helpEntry("sms_send", "to,text", "comms", "Send an SMS"));
        arr.put(helpEntry("latest_code", "", "comms", "Most recent verification code from SMS"));
        arr.put(helpEntry("call_log", "", "comms", "Read call log"));
        arr.put(helpEntry("contacts", "", "comms", "Read contacts"));
        arr.put(helpEntry("clipboard_get", "", "comms", "Read clipboard, restricted on Android 10 plus"));
        arr.put(helpEntry("clipboard_set", "text", "comms", "Set clipboard"));
        arr.put(helpEntry("open_url", "url", "comms", "Open a URL in the browser"));

        // notifications
        arr.put(helpEntry("notifications", "", "notifications", "List active notifications"));
        arr.put(helpEntry("notification_tap", "key,package,action_index", "notifications", "Tap a notification"));
        arr.put(helpEntry("reply_notification", "key,package,text,action_index", "notifications", "Reply to a notification"));
        arr.put(helpEntry("dismiss_notification", "key,package", "notifications", "Dismiss notifications"));
        arr.put(helpEntry("notify", "", "notifications", "Push a local notification"));
        arr.put(helpEntry("notify_cancel", "", "notifications", "Cancel a local notification"));

        // find phone
        arr.put(helpEntry("ring", "", "findphone", "Ring loudly to find the phone"));
        arr.put(helpEntry("stop_ring", "", "findphone", "Stop ringing"));
        arr.put(helpEntry("find_phone", "", "findphone", "Ring, flashlight and speak"));
        arr.put(helpEntry("flashlight", "on", "findphone", "Toggle flashlight"));
        arr.put(helpEntry("speak", "text", "findphone", "Text to speech"));
        arr.put(helpEntry("vibrate", "", "findphone", "Vibrate"));
        arr.put(helpEntry("location", "", "findphone", "Current location"));
        arr.put(helpEntry("location_history", "", "findphone", "Location history"));
        arr.put(helpEntry("tracking", "on", "findphone", "Enable location tracking"));

        // camera, theft, misc
        arr.put(helpEntry("photo", "camera", "security", "Take a photo, camera is front or back"));
        arr.put(helpEntry("mic", "seconds", "security", "Record audio for a number of seconds"));
        arr.put(helpEntry("stolen", "", "security", "Theft response, lock and alert"));
        arr.put(helpEntry("sim", "", "security", "SIM info"));
        arr.put(helpEntry("sim_events", "", "security", "SIM change events"));
        arr.put(helpEntry("privacy", "on", "security", "Toggle privacy redaction"));
        arr.put(helpEntry("volume", "", "security", "Get or set volume"));
        arr.put(helpEntry("media_control", "command,position_ms", "security", "Control media playback (play, pause, next, previous, stop, toggle, seek, info) and read current track; needs notification access"));
        arr.put(helpEntry("ping", "", "security", "Health check"));
        arr.put(helpEntry("shutdown", "", "security", "Stop the remote control service"));
        arr.put(helpEntry("watch", "", "security", "Watch for events"));

        try {
            resp.put("count", arr.length());
            resp.put("actions", arr);
        } catch (Exception ignored) {}
    }

    // ────────────────────────── ring / stop_ring ─────────────────────────

    private static void startRing(Context ctx, JSONObject resp) throws Exception {
        synchronized (RING_LOCK) {
            boolean dndBypassed = tryBypassDnd(ctx);
            maxOutStreams(ctx);
            try {
                Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                boolean started = false;
                if (uri != null) {
                    try {
                        MediaPlayer mp = new MediaPlayer();
                        mp.setAudioStreamType(AudioManager.STREAM_ALARM);
                        mp.setDataSource(ctx, uri);
                        mp.setLooping(true);
                        mp.prepare();
                        mp.start();
                        if (ringPlayer != null) safeReleasePlayer(ringPlayer);
                        ringPlayer = mp;
                        started = true;
                    } catch (Throwable t) {
                        try {
                            Ringtone rt = RingtoneManager.getRingtone(ctx, uri);
                            if (rt != null) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    rt.setLooping(true);
                                }
                                rt.play();
                                if (ringRingtone != null) safeStopRingtone(ringRingtone);
                                ringRingtone = rt;
                                started = true;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                startVibrateLoop(ctx);
                showRingNotification(ctx);
                ringActive = true;
                resp.put("ok", started);
                resp.put("dnd_bypassed", dndBypassed);
                if (!started) resp.put("error", "no ringtone available");
            } catch (Exception e) {
                resp.put("ok", false);
                try { resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
            }
        }
    }

    private static void stopRing(Context ctx, JSONObject resp) throws Exception {
        synchronized (RING_LOCK) {
            try {
                cancelFindPhoneAutoStop();
                cancelRingNotification(ctx);
                if (ringPlayer != null) { safeReleasePlayer(ringPlayer); ringPlayer = null; }
                if (ringRingtone != null) { safeStopRingtone(ringRingtone); ringRingtone = null; }
                if (ringVibrator != null) { try { ringVibrator.cancel(); } catch (Throwable ignored) {} ringVibrator = null; }
                restoreStreams(ctx);
                restoreDnd(ctx);
                // If flashlight was turned on by find_phone, turn it off too.
                boolean anyFlashOn = false;
                for (Boolean v : flashCurrentlyOn.values()) if (Boolean.TRUE.equals(v)) { anyFlashOn = true; break; }
                if (anyFlashOn) {
                    try {
                        JSONObject torchReq = new JSONObject().put("on", false);
                        setFlashlight(ctx, torchReq, new JSONObject());
                    } catch (Throwable ignored) {}
                }
                ringActive = false;
                resp.put("ok", true);
            } catch (Exception e) {
                resp.put("ok", false);
                try { resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Public entry point for the notification's Stop tap — silences the ring
     * from a BroadcastReceiver without needing a remote stop_ring command.
     */
    public static void stopRingFromNotification(Context ctx) {
        try {
            stopRing(ctx, new JSONObject());
        } catch (Throwable ignored) {}
    }

    /** Posts a "Find My Phone is ringing" notification with a Stop action. */
    private static void showRingNotification(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            Intent stopIntent = new Intent(ctx, RingStopReceiver.class)
                    .setAction(RingStopReceiver.ACTION_STOP_RING);
            PendingIntent stopPi = PendingIntent.getBroadcast(ctx, 101, stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification n;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        RING_NOTIF_CHANNEL, "Find My Phone",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Alerts when this phone is being located");
                nm.createNotificationChannel(ch);
                n = new Notification.Builder(ctx, RING_NOTIF_CHANNEL)
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle("Find My Phone")
                        .setContentText("This phone is ringing — tap Stop to silence it")
                        .setContentIntent(stopPi)
                        .setCategory(Notification.CATEGORY_ALARM)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setAutoCancel(true)
                        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
                        .build();
            } else {
                n = new Notification.Builder(ctx)
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle("Find My Phone")
                        .setContentText("This phone is ringing — tap Stop to silence it")
                        .setContentIntent(stopPi)
                        .setPriority(Notification.PRIORITY_MAX)
                        .setAutoCancel(true)
                        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
                        .build();
            }
            nm.notify(RING_NOTIF_ID, n);
        } catch (Throwable ignored) {}
    }

    private static void cancelRingNotification(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(RING_NOTIF_ID);
        } catch (Throwable ignored) {}
    }

    /** Posts a local notification so the controlling agent can alert the user. */
    private static void notifyPush(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        try {
            String title = req.optString("title", "");
            String message = req.optString("message", "");
            if (title.isEmpty() && message.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "title or message required");
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) { resp.put("ok", false); resp.put("error", "no notification manager"); return; }

            int id = req.optInt("id", 0);
            if (id == 0) id = (int) (System.currentTimeMillis() & 0x7fffffff);

            Notification n;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        "hermes_alerts", "Hermes Alerts",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Alerts sent by your Hermes agent");
                nm.createNotificationChannel(ch);
                n = new Notification.Builder(ctx, "hermes_alerts")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(title.isEmpty() ? "Hermes" : title)
                        .setContentText(message)
                        .setCategory(Notification.CATEGORY_MESSAGE)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setAutoCancel(true)
                        .build();
            } else {
                n = new Notification.Builder(ctx)
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(title.isEmpty() ? "Hermes" : title)
                        .setContentText(message)
                        .setPriority(Notification.PRIORITY_HIGH)
                        .setAutoCancel(true)
                        .build();
            }
            nm.notify(id, n);
            resp.put("ok", true);
            resp.put("id", id);
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", "notify failed: " + t.getMessage());
        }
    }

    /** Cancels a notification previously posted by the notify action. */
    private static void notifyCancel(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            int id = req.optInt("id", 0);
            if (nm == null) { resp.put("ok", false); resp.put("error", "no notification manager"); return; }
            if (id == 0) {
                nm.cancelAll();
                resp.put("ok", true);
                resp.put("cancelled", "all");
            } else {
                nm.cancel(id);
                resp.put("ok", true);
                resp.put("id", id);
            }
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", "notify_cancel failed: " + t.getMessage());
        }
    }

    private static void scheduleFindPhoneAutoStop(Context ctx) {
        synchronized (RING_LOCK) {
            cancelFindPhoneAutoStop();
            if (findPhoneScheduler == null) {
                findPhoneScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "hermes-findphone-autostop");
                    t.setDaemon(true);
                    return t;
                });
            }
            final Context app = ctx.getApplicationContext();
            findPhoneAutoStopTask = findPhoneScheduler.schedule(() -> {
                try { stopRing(app, new JSONObject()); } catch (Throwable ignored) {}
            }, FIND_PHONE_AUTO_STOP_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void cancelFindPhoneAutoStop() {
        if (findPhoneAutoStopTask != null) {
            try { findPhoneAutoStopTask.cancel(false); } catch (Throwable ignored) {}
            findPhoneAutoStopTask = null;
        }
    }

    private static boolean tryBypassDnd(Context ctx) {
        try {
            if (!PermissionPrefs.wants(ctx, PermissionPrefs.DND)) return false;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            if (!nm.isNotificationPolicyAccessGranted()) return false;
            int current = nm.getCurrentInterruptionFilter();
            if (current != NotificationManager.INTERRUPTION_FILTER_ALL) {
                savedDndFilter = current;
                persistInt(ctx, KEY_SAVED_DND, current);
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void restoreDnd(Context ctx) {
        try {
            if (savedDndFilter == null) { removeKey(ctx, KEY_SAVED_DND); return; }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                nm.setInterruptionFilter(savedDndFilter);
            }
            savedDndFilter = null;
            removeKey(ctx, KEY_SAVED_DND);
        } catch (Throwable ignored) {}
    }

    private static void maxOutStreams(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (savedAlarmVolume == null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM);
                persistInt(ctx, KEY_SAVED_ALARM_VOL, savedAlarmVolume);
            }
            if (savedRingVolume == null) {
                savedRingVolume = am.getStreamVolume(AudioManager.STREAM_RING);
                persistInt(ctx, KEY_SAVED_RING_VOL, savedRingVolume);
            }
            am.setStreamVolume(AudioManager.STREAM_ALARM,
                    am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            am.setStreamVolume(AudioManager.STREAM_RING,
                    am.getStreamMaxVolume(AudioManager.STREAM_RING), 0);
        } catch (Throwable ignored) {}
    }

    private static void restoreStreams(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (savedAlarmVolume != null) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0);
                savedAlarmVolume = null;
            }
            if (savedRingVolume != null) {
                am.setStreamVolume(AudioManager.STREAM_RING, savedRingVolume, 0);
                savedRingVolume = null;
            }
            removeKey(ctx, KEY_SAVED_ALARM_VOL);
            removeKey(ctx, KEY_SAVED_RING_VOL);
        } catch (Throwable ignored) {}
    }

    private static void persistInt(Context ctx, String key, int value) {
        try {
            ctx.getSharedPreferences(RING_PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(key, value).apply();
        } catch (Throwable ignored) {}
    }

    private static void removeKey(Context ctx, String key) {
        try {
            ctx.getSharedPreferences(RING_PREFS, Context.MODE_PRIVATE)
                    .edit().remove(key).apply();
        } catch (Throwable ignored) {}
    }

    /**
     * Called from RemoteControlService.onCreate() and MainActivity.onCreate() to
     * repair state left behind if the process was killed mid-ring: restores the
     * previous DND filter and audio volumes if we persisted them.
     */
    public static void restoreCrashedRingState(Context ctx) {
        try {
            cancelRingNotification(ctx);
            SharedPreferences sp = ctx.getSharedPreferences(RING_PREFS, Context.MODE_PRIVATE);
            if (sp.contains(KEY_SAVED_DND)) {
                int f = sp.getInt(KEY_SAVED_DND, NotificationManager.INTERRUPTION_FILTER_ALL);
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                    try { nm.setInterruptionFilter(f); } catch (Throwable ignored) {}
                }
            }
            if (sp.contains(KEY_SAVED_ALARM_VOL) || sp.contains(KEY_SAVED_RING_VOL)) {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    if (sp.contains(KEY_SAVED_ALARM_VOL)) {
                        try { am.setStreamVolume(AudioManager.STREAM_ALARM,
                                sp.getInt(KEY_SAVED_ALARM_VOL, 0), 0); } catch (Throwable ignored) {}
                    }
                    if (sp.contains(KEY_SAVED_RING_VOL)) {
                        try { am.setStreamVolume(AudioManager.STREAM_RING,
                                sp.getInt(KEY_SAVED_RING_VOL, 0), 0); } catch (Throwable ignored) {}
                    }
                }
            }
            sp.edit().clear().apply();
        } catch (Throwable ignored) {}
    }

    private static void startVibrateLoop(Context ctx) {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            // Cancel any previous ring vibration so back-to-back ring/find_phone
            // calls don't stack an unstoppable loop on the abandoned handle.
            if (ringVibrator != null) {
                try { ringVibrator.cancel(); } catch (Throwable ignored) {}
                ringVibrator = null;
            }
            long[] pattern = { 0, 600, 300 };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                v.vibrate(pattern, 0);
            }
            ringVibrator = v;
        } catch (Throwable ignored) {}
    }

    private static void safeReleasePlayer(MediaPlayer mp) {
        try { if (mp.isPlaying()) mp.stop(); } catch (Throwable ignored) {}
        try { mp.release(); } catch (Throwable ignored) {}
    }

    private static void safeStopRingtone(Ringtone rt) {
        try { if (rt.isPlaying()) rt.stop(); } catch (Throwable ignored) {}
    }

    // ───────────────────────────── location ──────────────────────────────

    private static void fillLocation(Context ctx, JSONObject resp) {
        try {
            if (!PermissionPrefs.wants(ctx, PermissionPrefs.LOC)) {
                resp.put("ok", false);
                resp.put("error", "location disabled by user");
                return;
            }
            if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                    && ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                resp.put("ok", false);
                resp.put("error", "location permission not granted");
                return;
            }
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                resp.put("ok", false);
                resp.put("error", "no location service");
                return;
            }

            Location loc = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                loc = currentLocationBlocking(ctx, lm);
            }
            if (loc == null) {
                loc = lastKnown(lm, LocationManager.FUSED_PROVIDER);
            }
            if (loc == null) loc = lastKnown(lm, LocationManager.GPS_PROVIDER);
            if (loc == null) loc = lastKnown(lm, LocationManager.NETWORK_PROVIDER);

            if (loc == null) {
                resp.put("ok", false);
                resp.put("error", "no location fix available");
                return;
            }
            resp.put("lat", loc.getLatitude());
            resp.put("lng", loc.getLongitude());
            resp.put("accuracy", loc.getAccuracy());
            resp.put("provider", loc.getProvider() == null ? "" : loc.getProvider());
            resp.put("time", loc.getTime());
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static Location lastKnown(LocationManager lm, String provider) {
        try { return lm.getLastKnownLocation(provider); }
        catch (SecurityException se) { return null; }
        catch (IllegalArgumentException iae) { return null; }
    }

    @SuppressWarnings("MissingPermission")
    private static Location currentLocationBlocking(Context ctx, LocationManager lm) {
        final Location[] out = { null };
        final Object lock = new Object();
        final boolean[] done = { false };
        try {
            String provider = LocationManager.FUSED_PROVIDER;
            if (!lm.isProviderEnabled(provider)) {
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) provider = LocationManager.GPS_PROVIDER;
                else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) provider = LocationManager.NETWORK_PROVIDER;
                else return null;
            }
            CancellationSignal cs = new CancellationSignal();
            lm.getCurrentLocation(provider, cs,
                    locationCallbackExec(),
                    location -> {
                        synchronized (lock) { out[0] = location; done[0] = true; lock.notifyAll(); }
                    });
            synchronized (lock) {
                long deadline = System.currentTimeMillis() + 10_000;
                while (!done[0]) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) { cs.cancel(); break; }
                    try { lock.wait(left); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); cs.cancel(); break; }
                }
            }
        } catch (Throwable ignored) {}
        return out[0];
    }

    // ─────────────────────────── flashlight ──────────────────────────────

    private static void setFlashlight(Context ctx, JSONObject req, JSONObject resp) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                resp.put("ok", false);
                resp.put("error", "flashlight requires API 23+");
                return;
            }
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) { resp.put("ok", false); resp.put("error", "no camera service"); return; }
            String targetId = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash)
                        && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    targetId = id;
                    break;
                }
            }
            if (targetId == null) {
                for (String id : cm.getCameraIdList()) {
                    Boolean hasFlash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (Boolean.TRUE.equals(hasFlash)) { targetId = id; break; }
                }
            }
            if (targetId == null) { resp.put("ok", false); resp.put("error", "no flash unit"); return; }
            boolean on;
            if (req.optBoolean("toggle", false)) {
                on = !flashCurrentlyOn.getOrDefault(targetId, false);
            } else {
                on = req.optBoolean("on", true);
            }
            cm.setTorchMode(targetId, on);
            flashCurrentlyOn.put(targetId, on);
            resp.put("on", on);
            resp.put("cameraId", targetId);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // Concurrent map: flash state is read/written from UI, ring, and location-
    // callback threads. ConcurrentHashMap gives atomic get/put/getOrDefault and
    // a snapshot-safe values() iterator for stopRing's "any flash on?" check.
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> flashCurrentlyOn =
            new java.util.concurrent.ConcurrentHashMap<>();

    // ────────────────────────────── speak ────────────────────────────────

    private static void speak(Context ctx, String text, JSONObject resp) {
        try {
            if (text == null || text.isEmpty()) {
                resp.put("ok", false); resp.put("error", "no text"); return;
            }
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                try { am.setStreamVolume(AudioManager.STREAM_MUSIC,
                        am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0); } catch (Throwable ignored) {}
                try { am.setStreamVolume(AudioManager.STREAM_ALARM,
                        am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0); } catch (Throwable ignored) {}
            }
            final Object initLock = new Object();
            final boolean[] initDone = { false };
            final int[] initStatus = { TextToSpeech.ERROR };
            final Context app = ctx.getApplicationContext();
            new Handler(Looper.getMainLooper()).post(() -> {
                // Reuse existing engine only if it truly initialized. A stale
                // instance from a failed init would silently no-op on speak().
                if (tts != null && ttsReady) {
                    synchronized (initLock) { initStatus[0] = TextToSpeech.SUCCESS; initDone[0] = true; initLock.notifyAll(); }
                    return;
                }
                if (tts != null) {
                    try { tts.shutdown(); } catch (Throwable ignored) {}
                    tts = null;
                }
                tts = new TextToSpeech(app, status -> {
                    ttsReady = (status == TextToSpeech.SUCCESS);
                    synchronized (initLock) { initStatus[0] = status; initDone[0] = true; initLock.notifyAll(); }
                });
            });
            synchronized (initLock) {
                long deadline = System.currentTimeMillis() + 3000;
                while (!initDone[0]) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { initLock.wait(left); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
            if (initStatus[0] != TextToSpeech.SUCCESS || tts == null) {
                resp.put("ok", false); resp.put("error", "tts init failed"); return;
            }
            int r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "hermes-speak-" + System.currentTimeMillis());
            resp.put("ok", r == TextToSpeech.SUCCESS);
            if (r != TextToSpeech.SUCCESS) resp.put("error", "speak returned " + r);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ────────────────────────────── vibrate ──────────────────────────────

    private static void vibrate(Context ctx, JSONObject resp) {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) {
                try { resp.put("ok", false); resp.put("error", "no vibrator"); } catch (Exception ignored) {}
                return;
            }
            long[] pattern = { 0, 800, 200, 800, 200, 800 };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, -1));
            } else {
                v.vibrate(pattern, -1);
            }
            try { resp.put("ok", true); } catch (Exception ignored) {}
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ────────────────────────────── volume ───────────────────────────────

    private static void volume(Context ctx, JSONObject req, JSONObject resp) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                resp.put("ok", false); resp.put("error", "no audio manager"); return;
            }
            String streamName = req.optString("stream", "");
            String modeName = req.optString("mode", "");
            boolean hasStream = req.has("stream") && !streamName.isEmpty();
            boolean hasMode = req.has("mode") && !modeName.isEmpty();

            if (hasStream) {
                int stream;
                switch (streamName.toLowerCase(Locale.US)) {
                    case "call": case "voice": stream = AudioManager.STREAM_VOICE_CALL; break;
                    case "system": stream = AudioManager.STREAM_SYSTEM; break;
                    case "ring": stream = AudioManager.STREAM_RING; break;
                    case "music": case "media": stream = AudioManager.STREAM_MUSIC; break;
                    case "alarm": stream = AudioManager.STREAM_ALARM; break;
                    case "notification": stream = AudioManager.STREAM_NOTIFICATION; break;
                    case "dtmf": stream = AudioManager.STREAM_DTMF; break;
                    default:
                        resp.put("ok", false); resp.put("error", "unknown stream: " + streamName); return;
                }
                int max = am.getStreamMaxVolume(stream);
                int level = req.optInt("level", am.getStreamVolume(stream));
                int clamped = Math.max(0, Math.min(max, level));
                am.setStreamVolume(stream, clamped, 0);
                // Fallback: Android 15+ can no-op setStreamVolume for non-system apps.
                // Step with adjustStreamVolume (the volume-button path) until it lands.
                int actual = am.getStreamVolume(stream);
                if (actual != clamped) {
                    int dir = actual < clamped ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
                    for (int i = 0; i < 200; i++) {
                        am.adjustStreamVolume(stream, dir, 0);
                        int next = am.getStreamVolume(stream);
                        if (next == actual) break;
                        actual = next;
                        if (dir == AudioManager.ADJUST_RAISE && actual >= clamped) break;
                        if (dir == AudioManager.ADJUST_LOWER && actual <= clamped) break;
                    }
                }
                resp.put("stream", streamName.toLowerCase(Locale.US));
                resp.put("level", clamped);
                resp.put("max", max);
                return;
            }

            if (hasMode) {
                int mode;
                switch (modeName.toLowerCase(Locale.US)) {
                    case "normal": mode = AudioManager.RINGER_MODE_NORMAL; break;
                    case "vibrate": mode = AudioManager.RINGER_MODE_VIBRATE; break;
                    case "silent": mode = AudioManager.RINGER_MODE_SILENT; break;
                    default:
                        resp.put("ok", false); resp.put("error", "unknown mode: " + modeName); return;
                }
                am.setRingerMode(mode);
                resp.put("mode", modeName.toLowerCase(Locale.US));
                return;
            }

            String currentMode;
            switch (am.getRingerMode()) {
                case AudioManager.RINGER_MODE_NORMAL: currentMode = "normal"; break;
                case AudioManager.RINGER_MODE_VIBRATE: currentMode = "vibrate"; break;
                case AudioManager.RINGER_MODE_SILENT: currentMode = "silent"; break;
                default: currentMode = "unknown";
            }
            resp.put("mode", currentMode);

            JSONObject streams = new JSONObject();
            int[] ids = {
                    AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_SYSTEM,
                    AudioManager.STREAM_RING, AudioManager.STREAM_MUSIC,
                    AudioManager.STREAM_ALARM, AudioManager.STREAM_NOTIFICATION,
                    AudioManager.STREAM_DTMF
            };
            String[] names = { "call", "system", "ring", "music", "alarm", "notification", "dtmf" };
            for (int i = 0; i < ids.length; i++) {
                JSONObject o = new JSONObject();
                o.put("level", am.getStreamVolume(ids[i]));
                o.put("max", am.getStreamMaxVolume(ids[i]));
                streams.put(names[i], o);
            }
            resp.put("streams", streams);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ────────────────────────── media_control ────────────────────────────

    private static void mediaControl(Context ctx, JSONObject req, JSONObject resp) {
        try {
            String command = req.optString("command", "");
            if (command.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "command required");
                return;
            }
            MediaSessionManager mgr = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (mgr == null) {
                resp.put("ok", false);
                resp.put("error", "no media session service");
                return;
            }
            List<MediaController> controllers;
            try {
                controllers = mgr.getActiveSessions(new ComponentName(ctx, HermesNotificationListener.class));
            } catch (SecurityException se) {
                resp.put("ok", false);
                resp.put("error", "notification access not granted");
                return;
            }
            if (controllers == null || controllers.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "no active media session (grant notification access)");
                return;
            }
            MediaController controller = controllers.get(0);
            activeController = controller;

            switch (command) {
                case "play":
                    controller.getTransportControls().play();
                    break;
                case "pause":
                    controller.getTransportControls().pause();
                    break;
                case "next":
                    controller.getTransportControls().skipToNext();
                    break;
                case "previous":
                    controller.getTransportControls().skipToPrevious();
                    break;
                case "stop":
                    controller.getTransportControls().stop();
                    break;
                case "toggle": {
                    PlaybackState tps = controller.getPlaybackState();
                    if (tps != null && tps.getState() == PlaybackState.STATE_PLAYING) {
                        controller.getTransportControls().pause();
                    } else {
                        controller.getTransportControls().play();
                    }
                    break;
                }
                case "seek": {
                    if (!req.has("position_ms")) {
                        resp.put("ok", false);
                        resp.put("error", "position_ms required for seek");
                        return;
                    }
                    long positionMs = req.optLong("position_ms", 0L);
                    controller.getTransportControls().seekTo(positionMs);
                    break;
                }
                case "info":
                    break;
                default:
                    resp.put("ok", false);
                    resp.put("error", "unknown command: " + command);
                    return;
            }

            PlaybackState ps = controller.getPlaybackState();
            MediaMetadata md = controller.getMetadata();
            String stateStr;
            int rawState = ps != null ? ps.getState() : -1;
            switch (rawState) {
                case PlaybackState.STATE_PLAYING: stateStr = "playing"; break;
                case PlaybackState.STATE_PAUSED: stateStr = "paused"; break;
                case PlaybackState.STATE_STOPPED: stateStr = "stopped"; break;
                case PlaybackState.STATE_BUFFERING: stateStr = "buffering"; break;
                case PlaybackState.STATE_CONNECTING: stateStr = "connecting"; break;
                case PlaybackState.STATE_ERROR: stateStr = "error"; break;
                case PlaybackState.STATE_NONE: stateStr = "none"; break;
                case PlaybackState.STATE_SKIPPING_TO_NEXT: stateStr = "skipping_next"; break;
                case PlaybackState.STATE_SKIPPING_TO_PREVIOUS: stateStr = "skipping_previous"; break;
                case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM: stateStr = "skipping_queue"; break;
                default: stateStr = "unknown";
            }
            resp.put("command", command);
            resp.put("state", stateStr);
            resp.put("playing", rawState == PlaybackState.STATE_PLAYING);
            resp.put("position_ms", ps != null ? ps.getPosition() : 0);
            resp.put("package", controller.getPackageName());
            if (md != null) {
                resp.put("track", md.getString(MediaMetadata.METADATA_KEY_TITLE));
                resp.put("artist", md.getString(MediaMetadata.METADATA_KEY_ARTIST));
                resp.put("album", md.getString(MediaMetadata.METADATA_KEY_ALBUM));
                resp.put("duration_ms", md.getLong(MediaMetadata.METADATA_KEY_DURATION));
            }
            resp.put("ok", true);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ─────────────────────────────── wifi ────────────────────────────────

    private static void fillWifi(Context ctx, JSONObject resp) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            boolean isWifi = false;
            if (cm != null && cm.getActiveNetwork() != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
                isWifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            }
            resp.put("isWifi", isWifi);
            if (wm == null) { resp.put("ok", true); return; }
            WifiInfo info = wm.getConnectionInfo();
            if (info != null) {
                String ssid = info.getSSID();
                if (ssid != null) {
                    if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) {
                        ssid = ssid.substring(1, ssid.length() - 1);
                    }
                    resp.put("ssid", ssid);
                }
                if (info.getBSSID() != null) resp.put("bssid", info.getBSSID());
                resp.put("rssi", info.getRssi());
            }
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ───────────────────────────── bluetooth ─────────────────────────────

    @SuppressWarnings("deprecation")
    private static void bluetooth(Context ctx, JSONObject req, JSONObject resp) {
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
            if (adapter == null) {
                resp.put("ok", false);
                resp.put("error", "bluetooth not supported");
                return;
            }
            if (Build.VERSION.SDK_INT >= 31
                    && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                resp.put("ok", false);
                resp.put("error", "bluetooth connect permission not granted");
                return;
            }

            if (req.has("on")) {
                if (req.optBoolean("on", false)) adapter.enable();
                else adapter.disable();
            }

            resp.put("enabled", adapter.isEnabled());
            String name = adapter.getName();
            resp.put("name", name == null ? "" : name);

            String discoverable;
            switch (adapter.getScanMode()) {
                case BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE:
                    discoverable = "discoverable"; break;
                case BluetoothAdapter.SCAN_MODE_CONNECTABLE:
                    discoverable = "connectable"; break;
                default:
                    discoverable = "none";
            }
            resp.put("discoverable", discoverable);

            JSONArray paired = new JSONArray();
            int connectedCount = 0;
            java.util.Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    JSONObject o = new JSONObject();
                    String dn = d.getName();
                    o.put("name", dn == null ? "" : dn);
                    o.put("address", d.getAddress() == null ? "" : d.getAddress());
                    String bs;
                    switch (d.getBondState()) {
                        case BluetoothDevice.BOND_BONDED: bs = "bonded"; break;
                        case BluetoothDevice.BOND_BONDING: bs = "bonding"; break;
                        default: bs = "none";
                    }
                    o.put("bond_state", bs);
                    boolean connected = false;
                    try {
                        Object state = BluetoothDevice.class
                                .getMethod("getConnectionState")
                                .invoke(d);
                        connected = state instanceof Integer
                                && ((Integer) state) == BluetoothAdapter.STATE_CONNECTED;
                    } catch (Throwable ignored) {}
                    o.put("connected", connected);
                    if (connected) connectedCount++;
                    paired.put(o);
                }
            }
            resp.put("paired", paired);
            resp.put("connected_count", connectedCount);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ──────────────────────────────── dnd ────────────────────────────────

    private static void dnd(Context ctx, JSONObject req, JSONObject resp) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.isNotificationPolicyAccessGranted()) {
                resp.put("ok", false);
                resp.put("error", "notification policy access not granted");
                return;
            }
            if (req.has("set")) {
                String v = req.optString("set", "").toLowerCase(Locale.US);
                int filter;
                switch (v) {
                    case "all":      filter = NotificationManager.INTERRUPTION_FILTER_ALL; break;
                    case "priority": filter = NotificationManager.INTERRUPTION_FILTER_PRIORITY; break;
                    case "alarms":   filter = NotificationManager.INTERRUPTION_FILTER_ALARMS; break;
                    case "none":     filter = NotificationManager.INTERRUPTION_FILTER_NONE; break;
                    default:
                        resp.put("ok", false);
                        resp.put("error", "invalid set value: " + req.optString("set", ""));
                        return;
                }
                nm.setInterruptionFilter(filter);
            }
            int current = nm.getCurrentInterruptionFilter();
            resp.put("ok", true);
            resp.put("code", current);
            resp.put("filter", nameOfDndFilter(current));
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static String nameOfDndFilter(int filter) {
        switch (filter) {
            case NotificationManager.INTERRUPTION_FILTER_ALL:      return "all";
            case NotificationManager.INTERRUPTION_FILTER_PRIORITY: return "priority";
            case NotificationManager.INTERRUPTION_FILTER_ALARMS:   return "alarms";
            case NotificationManager.INTERRUPTION_FILTER_NONE:     return "none";
            default: return "unknown";
        }
    }

    // ─────────────────────────────── network ─────────────────────────────

    @SuppressWarnings("deprecation")
    private static void fillNetwork(Context ctx, JSONObject resp) {
        try {
            boolean airplane = false;
            try {
                airplane = Settings.Global.getInt(ctx.getContentResolver(),
                        Settings.Global.AIRPLANE_MODE_ON, 0) == 1;
            } catch (Exception ignored) {}
            resp.put("airplane", airplane);

            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);

            boolean dataSaver = false;
            try {
                if (cm != null) {
                    dataSaver = cm.getRestrictBackgroundStatus()
                            == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED;
                }
            } catch (Exception ignored) {}
            resp.put("data_saver", dataSaver);

            Network active = cm != null ? cm.getActiveNetwork() : null;
            NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;

            if (active == null || caps == null) {
                resp.put("type", "none");
                resp.put("transports", new JSONArray());
                resp.put("internet", false);
                resp.put("validated", false);
                resp.put("metered", false);
                resp.put("ips", new JSONArray());
                return;
            }

            JSONArray transports = new JSONArray();
            boolean hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
            boolean hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            boolean hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
            boolean hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
            boolean hasBluetooth = caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH);
            boolean hasWifiAware = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE);
            if (hasVpn) transports.put("vpn");
            if (hasWifi) transports.put("wifi");
            if (hasEthernet) transports.put("ethernet");
            if (hasCellular) transports.put("cellular");
            if (hasBluetooth) transports.put("bluetooth");
            if (hasWifiAware) transports.put("wifi_aware");
            resp.put("transports", transports);

            String type;
            if (hasVpn) type = "vpn";
            else if (hasWifi) type = "wifi";
            else if (hasEthernet) type = "ethernet";
            else if (hasCellular) type = "mobile";
            else if (hasBluetooth) type = "bluetooth";
            else type = "none";
            resp.put("type", type);

            resp.put("internet", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
            resp.put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
            resp.put("metered", !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));

            JSONArray ips = new JSONArray();
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            try {
                LinkProperties lp = cm.getLinkProperties(active);
                if (lp != null) {
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress a = la.getAddress();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                            String h = a.getHostAddress();
                            if (h != null && seen.add(h)) ips.put(h);
                        }
                    }
                }
            } catch (Exception ignored) {}
            if (seen.isEmpty()) {
                try {
                    WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        int raw = wm.getConnectionInfo().getIpAddress();
                        if (raw != 0) {
                            String h = String.format(Locale.US, "%d.%d.%d.%d",
                                    (raw & 0xff), (raw >> 8 & 0xff), (raw >> 16 & 0xff), (raw >> 24 & 0xff));
                            if (seen.add(h)) ips.put(h);
                        }
                    }
                } catch (Exception ignored) {}
            }
            resp.put("ips", ips);

            if (hasWifi) {
                try {
                    JSONObject w = new JSONObject();
                    WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        WifiInfo info = wm.getConnectionInfo();
                        if (info != null) {
                            String ssid = info.getSSID();
                            if (ssid != null) {
                                if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) {
                                    ssid = ssid.substring(1, ssid.length() - 1);
                                }
                                w.put("ssid", ssid);
                            }
                            if (info.getBSSID() != null) w.put("bssid", info.getBSSID());
                            w.put("rssi", info.getRssi());
                        }
                    }
                    resp.put("wifi", w);
                } catch (Exception ignored) {}
            }

            TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
            boolean includeMobile = hasCellular;
            if (!includeMobile && tm != null) {
                try {
                    int dnt = tm.getDataNetworkType();
                    includeMobile = dnt != TelephonyManager.NETWORK_TYPE_UNKNOWN;
                } catch (Exception ignored) {}
            }
            if (includeMobile && tm != null) {
                JSONObject m = new JSONObject();
                try {
                    String carrier = tm.getNetworkOperatorName();
                    m.put("carrier", carrier == null ? "" : carrier);
                } catch (Exception ignored) {}
                try {
                    m.put("network_type", networkTypeName(tm.getDataNetworkType()));
                } catch (Exception ignored) {}
                try {
                    m.put("roaming", tm.isNetworkRoaming());
                } catch (Exception ignored) {}
                try {
                    int ds = tm.getDataState();
                    String dsName;
                    switch (ds) {
                        case TelephonyManager.DATA_DISCONNECTED: dsName = "disconnected"; break;
                        case TelephonyManager.DATA_CONNECTING:   dsName = "connecting"; break;
                        case TelephonyManager.DATA_CONNECTED:    dsName = "connected"; break;
                        case TelephonyManager.DATA_SUSPENDED:    dsName = "suspended"; break;
                        default: dsName = "unknown";
                    }
                    m.put("data_state", dsName);
                } catch (Exception ignored) {}
                try {
                    if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                            == PackageManager.PERMISSION_GRANTED) {
                        SignalStrength ss = tm.getSignalStrength();
                        if (ss != null) {
                            try { m.put("signal_level", ss.getLevel()); } catch (Exception ignored) {}
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                try {
                                    java.util.List<android.telephony.CellSignalStrength> list =
                                            ss.getCellSignalStrengths();
                                    if (list != null && !list.isEmpty()) {
                                        int dbm = list.get(0).getDbm();
                                        if (dbm != Integer.MAX_VALUE) m.put("signal_dbm", dbm);
                                    }
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                } catch (Exception ignored) {}
                resp.put("mobile", m);
            }
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private static String networkTypeName(int t) {
        switch (t) {
            case TelephonyManager.NETWORK_TYPE_NR:      return "NR";
            case TelephonyManager.NETWORK_TYPE_LTE:     return "LTE";
            case TelephonyManager.NETWORK_TYPE_HSPAP:
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:   return "HSPA";
            case TelephonyManager.NETWORK_TYPE_UMTS:    return "UMTS";
            case TelephonyManager.NETWORK_TYPE_GPRS:    return "GPRS";
            case TelephonyManager.NETWORK_TYPE_EDGE:    return "EDGE";
            case TelephonyManager.NETWORK_TYPE_CDMA:
            case TelephonyManager.NETWORK_TYPE_EVDO_0:
            case TelephonyManager.NETWORK_TYPE_EVDO_A:
            case TelephonyManager.NETWORK_TYPE_EVDO_B:  return "CDMA";
            case TelephonyManager.NETWORK_TYPE_1xRTT:   return "1xRTT";
            case TelephonyManager.NETWORK_TYPE_IWLAN:   return "IWLAN";
            case TelephonyManager.NETWORK_TYPE_GSM:     return "GSM";
            case TelephonyManager.NETWORK_TYPE_TD_SCDMA:return "TD_SCDMA";
            default: return "unknown";
        }
    }

    // ──────────────────────────── charging ───────────────────────────────

    private static void fillCharging(Context ctx, JSONObject resp) {
        try {
            android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent batt = ctx.registerReceiver(null, f);
            boolean charging = false;
            String type = "unknown";
            int level = -1;
            if (batt != null) {
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
                switch (plugged) {
                    case BatteryManager.BATTERY_PLUGGED_USB: type = "usb"; break;
                    case BatteryManager.BATTERY_PLUGGED_AC: type = "ac"; break;
                    case BatteryManager.BATTERY_PLUGGED_WIRELESS: type = "wireless"; break;
                    case 0: type = "none"; break;
                    default: type = "unknown";
                }
                int l = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (l >= 0 && scale > 0) level = Math.round(100f * l / scale);
            }
            resp.put("charging", charging);
            resp.put("charge_type", type);
            resp.put("level", level);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void fillBattery(Context ctx, JSONObject resp) throws Exception {
        BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
        Intent batt = null;
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            batt = ctx.registerReceiver(null, f);
        } catch (Throwable ignored) {}

        int level = -1;
        try {
            if (bm != null) {
                int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) level = cap;
            }
        } catch (Throwable ignored) {}
        if (level < 0 && batt != null) {
            try {
                int l = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (l >= 0 && scale > 0) level = Math.round(100f * l / scale);
            } catch (Throwable ignored) {}
        }
        resp.put("level", level);

        if (batt != null) {
            try {
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                resp.put("charging", charging);
                String statusStr;
                switch (status) {
                    case BatteryManager.BATTERY_STATUS_CHARGING: statusStr = "charging"; break;
                    case BatteryManager.BATTERY_STATUS_DISCHARGING: statusStr = "discharging"; break;
                    case BatteryManager.BATTERY_STATUS_FULL: statusStr = "full"; break;
                    case BatteryManager.BATTERY_STATUS_NOT_CHARGING: statusStr = "not_charging"; break;
                    default: statusStr = "unknown";
                }
                resp.put("status", statusStr);
            } catch (Throwable ignored) {}

            try {
                int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
                String type;
                switch (plugged) {
                    case BatteryManager.BATTERY_PLUGGED_USB: type = "usb"; break;
                    case BatteryManager.BATTERY_PLUGGED_AC: type = "ac"; break;
                    case BatteryManager.BATTERY_PLUGGED_WIRELESS: type = "wireless"; break;
                    case 0: type = "none"; break;
                    default: type = "unknown";
                }
                resp.put("charge_type", type);
            } catch (Throwable ignored) {}

            try {
                int health = batt.getIntExtra(BatteryManager.EXTRA_HEALTH, -1);
                String healthStr;
                switch (health) {
                    case BatteryManager.BATTERY_HEALTH_GOOD: healthStr = "good"; break;
                    case BatteryManager.BATTERY_HEALTH_OVERHEAT: healthStr = "overheat"; break;
                    case BatteryManager.BATTERY_HEALTH_DEAD: healthStr = "dead"; break;
                    case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: healthStr = "over_voltage"; break;
                    case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: healthStr = "unspecified_failure"; break;
                    case BatteryManager.BATTERY_HEALTH_COLD: healthStr = "cold"; break;
                    default: healthStr = "unknown";
                }
                resp.put("health", healthStr);
            } catch (Throwable ignored) {}

            try {
                int tempTenths = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (tempTenths != Integer.MIN_VALUE) {
                    resp.put("temperature_c", tempTenths / 10.0);
                }
            } catch (Throwable ignored) {}

            try {
                String tech = batt.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
                if (tech != null && tech.length() > 0) resp.put("technology", tech);
            } catch (Throwable ignored) {}
        }

        if (batt != null) {
            try {
                int v = batt.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Integer.MIN_VALUE);
                if (v != Integer.MIN_VALUE) resp.put("voltage_mv", v);
            } catch (Throwable ignored) {}
        }

        try {
            if (bm != null) {
                int cur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                if (cur != Integer.MIN_VALUE) resp.put("current_ua", cur);
            }
        } catch (Throwable ignored) {}
    }

    // ─────────────────────────────── data_usage ─────────────────────────────

    private static void fillDataUsage(Context ctx, JSONObject resp) {
        try {
            long mobileRx = TrafficStats.getMobileRxBytes();
            long mobileTx = TrafficStats.getMobileTxBytes();
            long totalRx  = TrafficStats.getTotalRxBytes();
            long totalTx  = TrafficStats.getTotalTxBytes();
            long wifiRx   = Math.max(0L, totalRx - mobileRx);
            long wifiTx   = Math.max(0L, totalTx - mobileTx);
            long uptimeMs = SystemClock.elapsedRealtime();
            resp.put("mobile_rx", mobileRx);
            resp.put("mobile_tx", mobileTx);
            resp.put("total_rx",  totalRx);
            resp.put("total_tx",  totalTx);
            resp.put("wifi_rx",   wifiRx);
            resp.put("wifi_tx",   wifiTx);
            resp.put("uptime_ms", uptimeMs);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ─────────────────────────────── storage ─────────────────────────────

    private static void fillStorage(Context ctx, JSONObject resp) {
        try {
            JSONArray volumes = new JSONArray();
            addVolume(volumes, "internal", ctx.getFilesDir());
            File[] exts = ctx.getExternalFilesDirs(null);
            if (exts != null) {
                int idx = 0;
                for (File dir : exts) {
                    if (dir == null) continue;
                    String name = idx == 0 ? "external" : ("external" + (idx + 1));
                    addVolume(volumes, name, dir);
                    idx++;
                }
            }
            resp.put("volumes", volumes);
        } catch (Exception e) {
            try {
                resp.put("ok", false);
                resp.put("error", "storage read failed: " + e.getMessage());
            } catch (Exception ignored) {}
        }
    }

    private static void addVolume(JSONArray volumes, String name, File dir) throws Exception {
        StatFs sf = new StatFs(dir.getAbsolutePath());
        long total = sf.getTotalBytes();
        long free = sf.getAvailableBytes();
        long used = total - free;
        int freePercent = total > 0 ? (int) Math.round(100.0 * free / total) : 0;
        JSONObject v = new JSONObject();
        v.put("name", name);
        v.put("path", dir.getAbsolutePath());
        v.put("total", total);
        v.put("free", free);
        v.put("used", used);
        v.put("free_percent", freePercent);
        volumes.put(v);
    }

    // ─────────────────────────────── memory ──────────────────────────────

    private static double mb(long bytes) {
        return Math.round(bytes / 1024.0 / 1024.0 * 10.0) / 10.0;
    }

    private static void fillMemory(Context ctx, JSONObject resp) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                long total = mi.totalMem;
                long avail = mi.availMem;
                long used = total - avail;
                double usedPct = total > 0
                        ? Math.round(10000.0 * used / total) / 100.0
                        : 0.0;
                resp.put("total_mb", mb(total));
                resp.put("available_mb", mb(avail));
                resp.put("used_mb", mb(used));
                resp.put("used_pct", usedPct);
                resp.put("low_memory", mi.lowMemory);
                resp.put("threshold_mb", mb(mi.threshold));
            }

            try {
                if (am != null) resp.put("low_ram_device", am.isLowRamDevice());
            } catch (Throwable ignored) {}

            Long buffersKb = null, cachedKb = null, swapTotalKb = null, swapFreeKb = null;
            java.io.BufferedReader br = null;
            try {
                br = new java.io.BufferedReader(new java.io.FileReader("/proc/meminfo"));
                String line;
                while ((line = br.readLine()) != null) {
                    try {
                        int colon = line.indexOf(':');
                        if (colon <= 0) continue;
                        String key = line.substring(0, colon);
                        String rest = line.substring(colon + 1).trim();
                        int sp = rest.indexOf(' ');
                        String numStr = sp > 0 ? rest.substring(0, sp) : rest;
                        long kb = Long.parseLong(numStr.trim());
                        if ("Buffers".equals(key)) buffersKb = kb;
                        else if ("Cached".equals(key)) cachedKb = kb;
                        else if ("SwapTotal".equals(key)) swapTotalKb = kb;
                        else if ("SwapFree".equals(key)) swapFreeKb = kb;
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {
            } finally {
                if (br != null) try { br.close(); } catch (Throwable ignored) {}
            }
            if (buffersKb != null) resp.put("buffers_mb", mb(buffersKb * 1024L));
            if (cachedKb != null) resp.put("cached_mb", mb(cachedKb * 1024L));
            if (swapTotalKb != null) resp.put("swap_total_mb", mb(swapTotalKb * 1024L));
            if (swapFreeKb != null) resp.put("swap_free_mb", mb(swapFreeKb * 1024L));
            if (swapTotalKb != null && swapFreeKb != null) {
                resp.put("swap_used_mb", mb((swapTotalKb - swapFreeKb) * 1024L));
            }

            try {
                Runtime rt = Runtime.getRuntime();
                long heapTotal = rt.totalMemory();
                long heapFree = rt.freeMemory();
                long heapMax = rt.maxMemory();
                resp.put("heap_used_mb", mb(heapTotal - heapFree));
                resp.put("heap_allocated_mb", mb(heapTotal));
                resp.put("heap_max_mb", mb(heapMax));
            } catch (Throwable ignored) {}
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ─────────────────────────────── wait ────────────────────────────────

    private static void waitForCondition(JSONObject req, JSONObject resp) throws Exception {
        HermesAccessibilityService s = HermesAccessibilityService.instance;
        if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); return; }
        String needle = req.optString("for", "");
        String until = req.optString("until", "appear");
        long timeout = Math.max(100, req.optLong("timeout_ms", 5000));
        long start = System.currentTimeMillis();
        long deadline = start + timeout;
        boolean matched = false;

        if (until.equalsIgnoreCase("change")) {
            String baseline = s.uiFingerprint();
            resp.put("baseline_fingerprint", baseline == null ? "" : baseline);
            while (System.currentTimeMillis() < deadline) {
                String now = s.uiFingerprint();
                if (baseline != null && now != null && !now.equals(baseline)) {
                    matched = true;
                    resp.put("fingerprint", now);
                    break;
                }
                try { Thread.sleep(300); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        } else {
            boolean wantAppear = !until.equalsIgnoreCase("disappear");
            while (System.currentTimeMillis() < deadline) {
                JSONArray hits = s.findNodes(needle);
                boolean present = hits != null && hits.length() > 0;
                if (wantAppear ? present : !present) { matched = true; break; }
                try { Thread.sleep(300); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        resp.put("ok", matched);
        resp.put("matched", matched);
        resp.put("elapsed_ms", elapsed);
        resp.put("timed_out", !matched);
        resp.put("until", until);
    }

    private static void waitForApp(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String pkg = req.optString("package", "");
        if (pkg == null || pkg.isEmpty()) { resp.put("ok", false); resp.put("error", "package required"); return; }
        HermesAccessibilityService s = HermesAccessibilityService.instance;
        if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); return; }
        String activity = req.optString("activity", "");
        boolean hasActivity = activity != null && !activity.isEmpty();
        String actLower = hasActivity ? activity.toLowerCase(java.util.Locale.ROOT) : "";
        String until = req.optString("until", "appear");
        boolean wantAppear = !until.equalsIgnoreCase("disappear");
        long timeout = Math.max(100, Math.min(60000, req.optLong("timeout_ms", 10000)));
        long start = System.currentTimeMillis();
        long deadline = start + timeout;
        boolean matched = false;
        String curPkg = "";
        String curAct = "";

        while (true) {
            String fgPkg = s.getForegroundPackage();
            String fgAct = s.getForegroundActivity();
            curPkg = fgPkg == null ? "" : fgPkg;
            curAct = fgAct == null ? "" : fgAct;
            if (wantAppear) {
                boolean pkgOk = pkg.equals(curPkg);
                boolean actOk = !hasActivity || curAct.toLowerCase(java.util.Locale.ROOT).contains(actLower);
                if (pkgOk && actOk) { matched = true; break; }
            } else {
                if (!pkg.equals(curPkg)) { matched = true; break; }
            }
            long now = System.currentTimeMillis();
            if (now >= deadline) break;
            long remaining = deadline - now;
            long nap = remaining < 300 ? remaining : 300;
            try { Thread.sleep(nap); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }

        long elapsed = System.currentTimeMillis() - start;
        resp.put("ok", true);
        resp.put("matched", matched);
        resp.put("package", curPkg);
        resp.put("activity", curAct);
        resp.put("elapsed_ms", elapsed);
        resp.put("timed_out", !matched);
        resp.put("until", until);
    }

    private static void waitForElement(JSONObject req, JSONObject resp) throws Exception {
        HermesAccessibilityService s = HermesAccessibilityService.instance;
        if (s == null) { resp.put("ok", false); resp.put("error", "accessibility not enabled"); return; }
        String textQ = req.optString("text", "");
        String descQ = req.optString("desc", "");
        String resQ = req.optString("resource", "");
        boolean hasText = !textQ.isEmpty();
        boolean hasDesc = !descQ.isEmpty();
        boolean hasRes = !resQ.isEmpty();
        if (!hasText && !hasDesc && !hasRes) {
            resp.put("ok", false);
            resp.put("error", "text, desc or resource required");
            return;
        }
        long timeoutSec = Math.max(1L, Math.min(60L, req.optLong("timeout", 15L)));
        long timeoutMs = timeoutSec * 1000L;
        String textLc = textQ.toLowerCase(java.util.Locale.ROOT);
        String descLc = descQ.toLowerCase(java.util.Locale.ROOT);
        String resLc = resQ.toLowerCase(java.util.Locale.ROOT);
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        JSONObject match = null;

        while (true) {
            JSONArray nodes = s.dumpNodes();
            if (nodes != null) {
                for (int i = 0; i < nodes.length(); i++) {
                    JSONObject n = nodes.optJSONObject(i);
                    if (n == null) continue;
                    if (hasText && !n.optString("text", "").toLowerCase(java.util.Locale.ROOT).contains(textLc)) continue;
                    if (hasDesc && !n.optString("desc", "").toLowerCase(java.util.Locale.ROOT).contains(descLc)) continue;
                    if (hasRes && !n.optString("resource", "").toLowerCase(java.util.Locale.ROOT).contains(resLc)) continue;
                    match = n;
                    break;
                }
            }
            if (match != null) break;
            long now = System.currentTimeMillis();
            if (now >= deadline) break;
            long remaining = deadline - now;
            long nap = remaining < 500 ? remaining : 500;
            try { Thread.sleep(nap); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }

        long elapsed = System.currentTimeMillis() - start;
        resp.put("ok", true);
        resp.put("found", match != null);
        resp.put("elapsed_ms", elapsed);
        if (match != null) {
            JSONObject nodeOut = new JSONObject();
            nodeOut.put("text", match.optString("text", ""));
            nodeOut.put("desc", match.optString("desc", ""));
            nodeOut.put("id", match.optString("resource", ""));
            nodeOut.put("bounds", match.optJSONArray("bounds"));
            resp.put("node", nodeOut);
        }
    }

    // ───────────────────────────── clipboard ─────────────────────────────

    private static void clipboardGet(Context ctx, JSONObject resp) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) { resp.put("ok", false); resp.put("error", "no clipboard service"); return; }
            ClipData cd = cm.getPrimaryClip();
            String text = "";
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence cs = cd.getItemAt(0).coerceToText(ctx);
                text = cs == null ? "" : cs.toString();
            }
            resp.put("text", text);
            // On Android 10+ getPrimaryClip returns null/empty when the calling
            // app has no visible Activity — which is our case (we run from a
            // background Service). There is no legitimate workaround: the
            // platform intentionally blocks background clipboard reads.
            if ((cd == null || text.isEmpty()) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resp.put("note", "clipboard read restricted to foreground app (Android 10+)");
            }
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void clipboardSet(Context ctx, String text, JSONObject resp) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) { resp.put("ok", false); resp.put("error", "no clipboard service"); return; }
            cm.setPrimaryClip(ClipData.newPlainText("hermes", text == null ? "" : text));
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ─────────────────────────────── snapshot ────────────────────────────

    private static void snapshot(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        if (Redaction.isPrivacyOn(ctx)) {
            resp.put("ok", false);
            resp.put("error", "privacy mode");
            resp.put("privacy", true);
            return;
        }
        HermesAccessibilityService s = HermesAccessibilityService.instance;
        DisplayMetrics dm = readDisplayMetrics(ctx);
        JSONObject screen = new JSONObject();
        screen.put("width", dm.widthPixels);
        screen.put("height", dm.heightPixels);
        screen.put("densityDpi", dm.densityDpi);
        resp.put("screen", screen);
        JSONObject battery = new JSONObject();
        fillCharging(ctx, battery);
        resp.put("battery", battery);
        if (s != null) {
            String pkg = s.getForegroundPackage();
            boolean sensitive = Redaction.isSensitivePackage(ctx, pkg);
            resp.put("package", pkg);
            if (sensitive) resp.put("redacted", true);
            JSONArray nodes = s.dumpNodes();
            if (nodes != null) {
                resp.put("node_count", nodes.length());
                JSONArray digest = new JSONArray();
                int max = 40;
                for (int i = 0; i < nodes.length() && digest.length() < max; i++) {
                    JSONObject n = nodes.optJSONObject(i);
                    if (n == null) continue;
                    String t = n.optString("text", "");
                    String d = n.optString("desc", "");
                    String pick = !t.isEmpty() ? t : d;
                    if (pick.isEmpty()) continue;
                    digest.put(sensitive ? Redaction.MASK : Redaction.redactText(ctx, pick));
                }
                resp.put("digest", digest);
            } else {
                resp.put("node_count", -1);
            }
            if (req.optBoolean("include_screenshot", false)) {
                if (sensitive) {
                    resp.put("screenshot", new JSONObject()
                            .put("ok", false)
                            .put("error", "sensitive app")
                            .put("redacted", true));
                } else {
                    resp.put("screenshot", s.takeScreenshotToJson(req));
                }
            }
        } else {
            resp.put("package", "");
            resp.put("node_count", -1);
            resp.put("accessibility", false);
        }
    }

    // ────────────────────────────── stolen ───────────────────────────────

    /**
     * Stealth theft-response combo: screen screenshot, front + back photo,
     * GPS, wifi, charging, timestamp — then locks the screen. Captures the
     * screen BEFORE locking so we see what the thief was doing; no visible
     * or audible feedback at any point.
     */
    private static JSONObject stolen(Context ctx) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("timestamp", System.currentTimeMillis());

        HermesAccessibilityService s = HermesAccessibilityService.instance;

        // Kick off the front-camera capture first (thief's face — highest value)
        // on a background thread and overlap the cheap reads (screenshot +
        // location + wifi + charging) with its warm-up. Front and back still run
        // sequentially on purpose: most camera HALs (including this device's)
        // cannot open both sensors concurrently.
        ExecutorService camExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "hermes-stolen-front");
            t.setDaemon(true);
            return t;
        });
        Future<JSONObject> frontFuture = camExec.submit(() -> PhotoCapture.capture(ctx, "front"));

        // Screenshot of the current screen (before lock) — small + fast.
        JSONObject shot = new JSONObject();
        if (s != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                JSONObject opts = new JSONObject();
                opts.put("scale", 0.5);
                opts.put("quality", 60);
                shot = s.takeScreenshotToJson(opts);
            } catch (Throwable t) {
                shot.put("ok", false);
                shot.put("error", String.valueOf(t));
            }
        } else {
            shot.put("ok", false);
            shot.put("error", "screenshot unavailable (accessibility not enabled / API < 30)");
        }
        resp.put("screenshot", shot);

        JSONObject loc = new JSONObject();
        fillLocation(ctx, loc);
        resp.put("location", loc);
        JSONObject wifi = new JSONObject();
        fillWifi(ctx, wifi);
        resp.put("wifi", wifi);
        JSONObject charging = new JSONObject();
        fillCharging(ctx, charging);
        resp.put("charging", charging);

        // Reap the front photo (usually already done by now), then grab the back.
        JSONObject front;
        try {
            front = frontFuture.get(10, TimeUnit.SECONDS);
        } catch (Throwable t) {
            front = new JSONObject().put("ok", false).put("error", "front capture: " + t);
        } finally {
            camExec.shutdownNow();
        }
        resp.put("front", front);
        resp.put("back", PhotoCapture.capture(ctx, "back"));

        // Lock the screen last (after all captures), so the device is
        // unusable but we already grabbed the screen + photos.
        boolean locked = false;
        if (s != null) {
            try {
                locked = s.lockScreen();
            } catch (Throwable t) {
                locked = false;
            }
        }
        resp.put("locked", locked);

        return resp;
    }

    // ─────────────────────────────── watch ───────────────────────────────

    private static JSONObject watch(Context ctx, JSONObject req) throws Exception {
        if (Redaction.isPrivacyOn(ctx)) return privacyRefusal();
        HermesAccessibilityService s = HermesAccessibilityService.instance;
        if (s == null) {
            return new JSONObject().put("ok", false).put("error", "accessibility not enabled");
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return new JSONObject().put("ok", false).put("error", "screenshot unavailable");
        }

        int duration = (int) Math.max(1, Math.min(60, Math.round(req.optDouble("duration", 20.0))));
        double interval = Math.max(0.5, Math.min(5.0, req.optDouble("interval", 1.5)));
        long intervalMs = (long) (interval * 1000);
        float watchScale = (float) Math.max(0.1, Math.min(1.0, req.optDouble("scale", 0.5)));
        int watchQuality = Math.max(1, Math.min(100, req.optInt("quality", 60)));
        int watchMaxEdge = Math.max(0, req.optInt("max_edge", 1080));

        String base = normalizeRelayUrl(RemoteRelayClient.getRelayUrl(ctx));
        String deviceId = RemoteRelayClient.ensureDeviceId(ctx);
        String token = RemoteControlService.ensureToken(ctx);

        ExecutorService postExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "hermes-watch-post");
            t.setDaemon(true);
            return t;
        });

        long startMs = System.currentTimeMillis();
        long endMs = startMs + duration * 1000L;
        int frames = 0;
        try {
            while (System.currentTimeMillis() < endMs) {
                long tickStart = System.currentTimeMillis();
                byte[] jpeg = s.captureScreenJpeg(watchScale, watchQuality, watchMaxEdge);
                if (jpeg != null) {
                    final String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
                    if (!base.isEmpty()) {
                        postExec.submit(() -> postFrameSilent(base, deviceId, token, b64));
                    }
                    frames++;
                }
                long remaining = endMs - System.currentTimeMillis();
                if (remaining <= 0) break;
                long sleepMs = Math.min(intervalMs - (System.currentTimeMillis() - tickStart), remaining);
                if (sleepMs > 0) {
                    try { Thread.sleep(sleepMs); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        } finally {
            postExec.shutdown();
            try { postExec.awaitTermination(5, TimeUnit.SECONDS); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }

        double actualDuration = (System.currentTimeMillis() - startMs) / 1000.0;
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("frames", frames);
        resp.put("duration", actualDuration);
        resp.put("interval", interval);
        return resp;
    }

    private static String normalizeRelayUrl(String url) {
        if (url == null) return "";
        String u = url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static void postFrameSilent(String base, String deviceId, String token, String frameB64) {
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", deviceId);
            body.put("token", token);
            body.put("frame", frameB64);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) new URL(base + "/frame").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/json");
            c.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            }
            // Drain the response so the connection can be reused / closed cleanly.
            try { c.getResponseCode(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
            // fire-and-forget
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    // ────────────────────────────── open_url ─────────────────────────────

    private static void openUrl(Context ctx, String url, JSONObject resp) {
        try {
            if (url == null || url.isEmpty()) {
                resp.put("ok", false); resp.put("error", "url required"); return;
            }
            Uri parsed = Uri.parse(url);
            String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(java.util.Locale.ROOT);
            // Restrict to safe view schemes. intent://, content://, file://,
            // android-app://, and android.resource:// can invoke arbitrary
            // components or expose private files — refuse them even from a
            // token-bearing controller so a compromised token can't pivot.
            switch (scheme) {
                case "http": case "https":
                case "mailto": case "tel": case "sms": case "smsto":
                case "geo": case "market": case "maps":
                    break;
                default:
                    resp.put("ok", false);
                    resp.put("error", "scheme not allowed: " + scheme);
                    return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW, parsed);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                ctx.startActivity(i);
                resp.put("ok", true);
                resp.put("url", url);
            } catch (android.content.ActivityNotFoundException anf) {
                resp.put("ok", false);
                resp.put("error", "no handler for url");
            }
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ──────────────────────────── open_settings ──────────────────────────

    private static void openSettings(Context ctx, JSONObject req, JSONObject resp) {
        try {
            // Raw android.settings.* action override, via the "intent" field
            // (distinct from the top-level "action" dispatch field).
            String rawAction = req.optString("intent", "");
            String key = req.optString("key", "").toLowerCase(java.util.Locale.ROOT).trim();
            String pkg = req.optString("package", "");

            String resolved;
            Intent intent;
            Intent fallback = null;

            if (!rawAction.isEmpty()) {
                resolved = rawAction;
                intent = new Intent(resolved);
            } else if (key.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "key or intent required");
                return;
            } else {
                switch (key) {
                    case "wifi": resolved = Settings.ACTION_WIFI_SETTINGS; break;
                    case "bluetooth": resolved = Settings.ACTION_BLUETOOTH_SETTINGS; break;
                    case "network": resolved = Settings.ACTION_WIRELESS_SETTINGS; break;
                    case "data": resolved = Settings.ACTION_DATA_USAGE_SETTINGS; break;
                    case "display":
                        // OnePlus replaces the display page with a custom
                        // "Display & brightness" activity (class android.view.View),
                        // so BOTH the generic DISPLAY_SETTINGS action and the AOSP
                        // DisplaySettingsActivity land wrong (Sound & vibration /
                        // About device). Open the main settings list and tap the
                        // "Display & brightness" entry via the accessibility service.
                        resolved = Settings.ACTION_SETTINGS;
                        intent = new Intent(resolved);
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            ctx.startActivity(intent);
                            resp.put("opened", true);
                            resp.put("action", resolved);
                            resp.put("method", "settings+tap");
                            HermesAccessibilityService s = HermesAccessibilityService.instance;
                            if (s != null) {
                                try { Thread.sleep(1600); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                                org.json.JSONArray nodes = s.dumpNodes();
                                if (nodes != null) {
                                    for (int i = 0; i < nodes.length(); i++) {
                                        org.json.JSONObject n = nodes.optJSONObject(i);
                                        if (n == null) continue;
                                        String tl = (n.optString("text", "") + " " + n.optString("desc", ""))
                                                .toLowerCase(java.util.Locale.ROOT);
                                        if (tl.contains("display & brightness") || tl.trim().equals("display")) {
                                            org.json.JSONArray b = n.optJSONArray("bounds");
                                            if (b != null && b.length() == 4) {
                                                int cx = (b.optInt(0) + b.optInt(2)) / 2;
                                                int cy = (b.optInt(1) + b.optInt(3)) / 2;
                                                resp.put("display_tapped", s.tap(cx, cy));
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Exception e) {
                            Intent generic = new Intent(Settings.ACTION_DISPLAY_SETTINGS);
                            generic.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            try {
                                ctx.startActivity(generic);
                                resp.put("opened", true);
                                resp.put("action", generic.getAction());
                            } catch (Exception e2) {
                                resp.put("ok", false);
                                resp.put("error", "no activity for " + resolved);
                            }
                        }
                        return;
                    case "sound": resolved = Settings.ACTION_SOUND_SETTINGS; break;
                    case "location": resolved = Settings.ACTION_LOCATION_SOURCE_SETTINGS; break;
                    case "security": resolved = Settings.ACTION_SECURITY_SETTINGS; break;
                    case "accessibility": resolved = Settings.ACTION_ACCESSIBILITY_SETTINGS; break;
                    case "developer": resolved = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS; break;
                    case "battery":
                        resolved = Settings.ACTION_BATTERY_SAVER_SETTINGS;
                        fallback = new Intent(Intent.ACTION_POWER_USAGE_SUMMARY);
                        break;
                    case "notification":
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            resolved = Settings.ACTION_APP_NOTIFICATION_SETTINGS;
                            intent = new Intent(resolved);
                            intent.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            try {
                                ctx.startActivity(intent);
                                resp.put("opened", true);
                                resp.put("action", resolved);
                            } catch (android.content.ActivityNotFoundException e) {
                                resp.put("ok", false);
                                resp.put("error", "no activity for " + resolved);
                            }
                            return;
                        } else {
                            resolved = "android.settings.NOTIFICATION_SETTINGS";
                        }
                        break;
                    case "apps": resolved = Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS; break;
                    case "date": resolved = Settings.ACTION_DATE_SETTINGS; break;
                    case "storage": resolved = Settings.ACTION_INTERNAL_STORAGE_SETTINGS; break;
                    case "about": resolved = Settings.ACTION_DEVICE_INFO_SETTINGS; break;
                    case "app_info":
                    case "app_details":
                        if (pkg.isEmpty()) {
                            resp.put("ok", false);
                            resp.put("error", "package required for " + key);
                            return;
                        }
                        resolved = Settings.ACTION_APPLICATION_DETAILS_SETTINGS;
                        intent = new Intent(resolved, Uri.parse("package:" + pkg));
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            ctx.startActivity(intent);
                            resp.put("opened", true);
                            resp.put("action", resolved);
                        } catch (android.content.ActivityNotFoundException e) {
                            resp.put("ok", false);
                            resp.put("error", "no activity for " + resolved);
                        }
                        return;
                    default:
                        resp.put("ok", false);
                        resp.put("error", "unknown key: " + key);
                        return;
                }
                intent = new Intent(resolved);
            }

            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                ctx.startActivity(intent);
                resp.put("opened", true);
                resp.put("action", resolved);
            } catch (android.content.ActivityNotFoundException e) {
                if (fallback != null) {
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        ctx.startActivity(fallback);
                        resp.put("opened", true);
                        resp.put("action", fallback.getAction());
                    } catch (android.content.ActivityNotFoundException e2) {
                        resp.put("ok", false);
                        resp.put("error", "no activity for " + resolved);
                    }
                } else {
                    resp.put("ok", false);
                    resp.put("error", "no activity for " + resolved);
                }
            }
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ──────────────────────────────── wake ───────────────────────────────

    private static void screen(Context ctx, JSONObject req, JSONObject resp) {
        try {
            if (req.has("on")) {
                boolean turnOn = req.optBoolean("on", true);
                if (turnOn) {
                    try { wake(ctx, new JSONObject()); } catch (Throwable ignored) {}
                } else {
                    HermesAccessibilityService s = HermesAccessibilityService.instance;
                    if (s == null) {
                        resp.put("ok", false);
                        resp.put("error", "accessibility not enabled");
                        return;
                    }
                    if (!s.lockScreen()) {
                        resp.put("ok", false);
                        resp.put("error", "screen off failed");
                        return;
                    }
                }
            }

            boolean hasBrightness = req.has("brightness");
            boolean hasBrightnessMode = req.has("brightness_mode");
            if (hasBrightness || hasBrightnessMode) {
                if (!Settings.System.canWrite(ctx)) {
                    resp.put("ok", false);
                    resp.put("error", "system settings write permission not granted");
                    return;
                }
                android.content.ContentResolver resolver = ctx.getContentResolver();
                if (hasBrightnessMode) {
                    String modeStr = req.optString("brightness_mode", "");
                    int modeVal = "auto".equalsIgnoreCase(modeStr)
                            ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                            : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL;
                    try {
                        Settings.System.putInt(resolver,
                                Settings.System.SCREEN_BRIGHTNESS_MODE, modeVal);
                    } catch (Throwable ignored) {}
                }
                if (hasBrightness) {
                    int value = req.optInt("brightness", 0);
                    if (value < 0) value = 0;
                    if (value > 255) value = 255;
                    try {
                        Settings.System.putInt(resolver,
                                Settings.System.SCREEN_BRIGHTNESS_MODE,
                                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                    } catch (Throwable ignored) {}
                    try {
                        Settings.System.putInt(resolver,
                                Settings.System.SCREEN_BRIGHTNESS, value);
                    } catch (Throwable ignored) {}
                }
            }

            boolean on = false;
            try {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) on = pm.isInteractive();
            } catch (Throwable ignored) {}
            resp.put("on", on);

            boolean locked = false;
            boolean secure = false;
            try {
                KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
                if (km != null) {
                    locked = km.isKeyguardLocked();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        secure = km.isKeyguardSecure();
                    }
                }
            } catch (Throwable ignored) {}
            resp.put("locked", locked);
            resp.put("secure", secure);

            try {
                android.content.ContentResolver resolver = ctx.getContentResolver();
                int b = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1);
                resp.put("brightness", b);
                int m = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                resp.put("brightness_mode",
                        m == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ? "auto" : "manual");
            } catch (Throwable ignored) {}

            resp.put("ok", true);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void screenTimeout(Context ctx, JSONObject req, JSONObject resp) {
        try {
            if (req.has("ms")) {
                if (!Settings.System.canWrite(ctx)) {
                    resp.put("ok", false);
                    resp.put("error", "system settings write permission not granted");
                    return;
                }
                int value = req.optInt("ms", 30000);
                if (value < 5000) value = 5000;
                if (value > 1800000) value = 1800000;
                Settings.System.putInt(ctx.getContentResolver(),
                        Settings.System.SCREEN_OFF_TIMEOUT, value);
            }
            int current = Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, -1);
            resp.put("ms", current);
            resp.put("ok", true);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void refreshRate(Context ctx, JSONObject req, JSONObject resp) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            float current = display == null ? -1f : display.getMode().getRefreshRate();
            Display.Mode[] modes = display == null ? new Display.Mode[0] : display.getSupportedModes();
            JSONArray supported = new JSONArray();
            float maxHz = 0f, minHz = Float.MAX_VALUE;
            for (Display.Mode m : modes) {
                float hz = m.getRefreshRate();
                supported.put(hz);
                if (hz > maxHz) maxHz = hz;
                if (hz < minHz) minHz = hz;
            }
            resp.put("current_hz", current);
            resp.put("supported_hz", supported);
            if (minHz == Float.MAX_VALUE) { minHz = current; maxHz = current; }

            boolean auto = req.optBoolean("auto", false);
            boolean hasRate = req.has("rate");
            if (auto || hasRate) {
                if (!Settings.System.canWrite(ctx)) {
                    resp.put("ok", false);
                    resp.put("error", "system settings write permission not granted");
                    return;
                }
                ContentResolver resolver = ctx.getContentResolver();
                if (auto) {
                    Settings.System.putFloat(resolver, "min_refresh_rate", minHz);
                    Settings.System.putFloat(resolver, "peak_refresh_rate", maxHz);
                } else {
                    float rate = (float) req.optDouble("rate", -1);
                    if (rate < 1f) {
                        resp.put("ok", false);
                        resp.put("error", "rate must be a positive Hz value");
                        return;
                    }
                    if (rate < minHz) rate = minHz;
                    if (rate > maxHz) rate = maxHz;
                    Settings.System.putFloat(resolver, "min_refresh_rate", rate);
                    Settings.System.putFloat(resolver, "peak_refresh_rate", rate);
                }
                resp.put("set_hz", auto ? maxHz : (float) req.optDouble("rate", -1));
            }

            resp.put("peak_hz", Settings.System.getFloat(ctx.getContentResolver(),
                    "peak_refresh_rate", -1f));
            resp.put("min_hz", Settings.System.getFloat(ctx.getContentResolver(),
                    "min_refresh_rate", -1f));
            resp.put("ok", true);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void rotation(Context ctx, JSONObject req, JSONObject resp) {
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            if (req.has("mode")) {
                if (!Settings.System.canWrite(ctx)) {
                    resp.put("ok", false);
                    resp.put("error", "system settings write permission not granted");
                    return;
                }
                String mode = req.optString("mode", "").toLowerCase(Locale.US);
                switch (mode) {
                    case "portrait":
                        Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0);
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION,
                                android.view.Surface.ROTATION_0);
                        break;
                    case "landscape":
                        Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0);
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION,
                                android.view.Surface.ROTATION_90);
                        break;
                    case "reverse_portrait":
                        Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0);
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION,
                                android.view.Surface.ROTATION_180);
                        break;
                    case "reverse_landscape":
                        Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0);
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION,
                                android.view.Surface.ROTATION_270);
                        break;
                    case "auto":
                        Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1);
                        break;
                    default:
                        resp.put("ok", false);
                        resp.put("error", "invalid mode: " + req.optString("mode", ""));
                        return;
                }
            }

            int rotationDegrees = 0;
            try {
                WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null && wm.getDefaultDisplay() != null) {
                    switch (wm.getDefaultDisplay().getRotation()) {
                        case android.view.Surface.ROTATION_90:  rotationDegrees = 90; break;
                        case android.view.Surface.ROTATION_180: rotationDegrees = 180; break;
                        case android.view.Surface.ROTATION_270: rotationDegrees = 270; break;
                        default: rotationDegrees = 0;
                    }
                }
            } catch (Throwable ignored) {}

            DisplayMetrics dm = readDisplayMetrics(ctx);
            resp.put("rotation", rotationDegrees);
            resp.put("orientation", dm.widthPixels < dm.heightPixels ? "portrait" : "landscape");
            resp.put("auto_rotate",
                    Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1) == 1);
            resp.put("user_rotation",
                    Settings.System.getInt(resolver, Settings.System.USER_ROTATION, 0));
            resp.put("width", dm.widthPixels);
            resp.put("height", dm.heightPixels);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void wake(Context ctx, JSONObject resp) {
        boolean screenOn = false;
        boolean dismissed = false;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "hermes:wake");
                wl.acquire(3000);
                screenOn = pm.isInteractive();
                try { wl.release(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        try {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                dismissed = !km.isKeyguardLocked();
            }
        } catch (Throwable ignored) {}
        try {
            resp.put("ok", true);
            resp.put("screen_on", screenOn);
            resp.put("keyguard_dismissed", dismissed);
        } catch (Exception ignored) {}
    }

    private static void keepAwake(Context ctx, JSONObject req, JSONObject resp) {
        try {
            if (req.has("on")) {
                RemoteControlService.setKeepAwake(ctx, req.optBoolean("on", false));
            }
            resp.put("ok", true);
            resp.put("keep_awake", RemoteControlService.isKeepAwake(ctx));
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    // ─────────────────────────────── log ─────────────────────────────────

    private static void recordLog(String action, boolean ok, String summary) {
        try {
            JSONObject entry = new JSONObject();
            entry.put("timestamp", System.currentTimeMillis());
            entry.put("action", action == null ? "" : action);
            entry.put("ok", ok);
            if (summary != null) entry.put("summary", Redaction.redactText(summary));
            synchronized (LOG) {
                if (LOG.size() >= LOG_CAPACITY) LOG.pollFirst();
                LOG.offerLast(entry);
            }
        } catch (Exception ignored) {}
    }

    // ─────────────────────────── sms / latest_code ───────────────────────

    private static void readSms(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        if (ctx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            resp.put("ok", false);
            resp.put("error", "READ_SMS permission not granted");
            return;
        }
        int count = req.optInt("count", 20);
        if (count < 1) count = 20;
        if (count > 100) count = 100;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Telephony.Sms.Inbox.CONTENT_URI, null, null, null, "date DESC");
            if (c == null) { resp.put("ok", false); resp.put("error", "no sms provider"); return; }
            JSONArray out = new JSONArray();
            int n = 0;
            while (c.moveToNext() && n < count) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("address", c.getString(c.getColumnIndexOrThrow("address")));
                    o.put("body", c.getString(c.getColumnIndexOrThrow("body")));
                    o.put("date", c.getLong(c.getColumnIndexOrThrow("date")));
                    out.put(o);
                    n++;
                } catch (Throwable ignored) {}
            }
            resp.put("ok", true);
            resp.put("messages", out);
            resp.put("count", out.length());
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", String.valueOf(t));
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private static void sendSms(Context ctx, JSONObject req, JSONObject resp) {
        try {
            if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                resp.put("ok", false);
                resp.put("error", "SEND_SMS permission not granted");
                return;
            }
            String to = req.optString("to", "");
            if (to.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "to number required");
                return;
            }
            String text = req.optString("text", req.optString("body", ""));
            if (text.isEmpty()) {
                resp.put("ok", false);
                resp.put("error", "text required");
                return;
            }
            SmsManager smsManager = SmsManager.getDefault();
            ArrayList<String> parts = smsManager.divideMessage(text);
            smsManager.sendMultipartTextMessage(to, null, parts, null, null);
            resp.put("ok", true);
            resp.put("to", to);
            resp.put("parts", parts.size());
            resp.put("sent", true);
        } catch (Throwable t) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(t)); } catch (Exception ignored) {}
        }
    }

    private static void latestCode(Context ctx, JSONObject resp) throws Exception {
        if (ctx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            resp.put("ok", false);
            resp.put("error", "READ_SMS permission not granted");
            return;
        }
        Pattern code = Pattern.compile("\\b\\d{4,8}\\b");
        Pattern kw = Pattern.compile("(?i)code|verify|otp|one-?time|login|sign|access|security|authenticat|passcode");
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Telephony.Sms.Inbox.CONTENT_URI, null, null, null, "date DESC");
            if (c == null) { resp.put("ok", false); resp.put("error", "no sms provider"); return; }
            String fallbackCode = null, fallbackAddr = null, fallbackBody = null;
            long fallbackDate = 0;
            while (c.moveToNext()) {
                String addr = c.getString(c.getColumnIndexOrThrow("address"));
                String body = c.getString(c.getColumnIndexOrThrow("body"));
                long date = c.getLong(c.getColumnIndexOrThrow("date"));
                if (body == null || body.isEmpty()) continue;
                Matcher m = code.matcher(body);
                if (!m.find()) continue;
                String cd = m.group();
                if (kw.matcher(body).find()) {
                    resp.put("ok", true);
                    resp.put("code", cd);
                    resp.put("address", addr == null ? "" : addr);
                    resp.put("body", body);
                    resp.put("date", date);
                    resp.put("keyword_match", true);
                    return;
                }
                if (fallbackCode == null) {
                    fallbackCode = cd; fallbackAddr = addr; fallbackBody = body; fallbackDate = date;
                }
            }
            if (fallbackCode != null) {
                resp.put("ok", true);
                resp.put("code", fallbackCode);
                resp.put("address", fallbackAddr == null ? "" : fallbackAddr);
                resp.put("body", fallbackBody);
                resp.put("date", fallbackDate);
                resp.put("keyword_match", false);
            } else {
                resp.put("ok", false);
                resp.put("error", "no code found in recent SMS");
            }
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", String.valueOf(t));
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private static void readCallLog(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            resp.put("ok", false);
            resp.put("error", "READ_CALL_LOG permission not granted");
            return;
        }
        int count = req.optInt("count", 50);
        if (count < 1) count = 1;
        if (count > 200) count = 200;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(CallLog.Calls.CONTENT_URI, null, null, null, CallLog.Calls.DATE + " DESC");
            if (c == null) { resp.put("ok", false); resp.put("error", "no call log provider"); return; }
            JSONArray out = new JSONArray();
            int n = 0;
            while (c.moveToNext() && n < count) {
                try {
                    JSONObject o = new JSONObject();
                    int numIdx = c.getColumnIndex(CallLog.Calls.NUMBER);
                    o.put("number", numIdx >= 0 ? c.getString(numIdx) : "");
                    int typeIdx = c.getColumnIndex(CallLog.Calls.TYPE);
                    o.put("type", callTypeName(typeIdx >= 0 ? c.getInt(typeIdx) : -1));
                    int dateIdx = c.getColumnIndex(CallLog.Calls.DATE);
                    o.put("date", dateIdx >= 0 ? c.getLong(dateIdx) : 0L);
                    int durIdx = c.getColumnIndex(CallLog.Calls.DURATION);
                    o.put("duration", durIdx >= 0 ? c.getLong(durIdx) : 0L);
                    int nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME);
                    if (nameIdx >= 0) {
                        String name = c.getString(nameIdx);
                        if (name != null && !name.isEmpty()) o.put("name", name);
                    }
                    out.put(o);
                    n++;
                } catch (Throwable ignored) {}
            }
            resp.put("ok", true);
            resp.put("calls", out);
            resp.put("count", out.length());
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", String.valueOf(t));
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private static void readContacts(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            resp.put("ok", false);
            resp.put("error", "READ_CONTACTS permission not granted");
            return;
        }
        int count = req.optInt("count", 25);
        if (count < 1) count = 1;
        if (count > 200) count = 200;
        String query = req.optString("query", "").trim();
        Cursor c = null;
        try {
            String selection = null;
            String[] selectionArgs = null;
            if (!query.isEmpty()) {
                selection = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ?";
                selectionArgs = new String[]{"%" + query + "%", "%" + query + "%"};
            }
            String[] projection = new String[]{
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID
            };
            c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE NOCASE ASC");
            if (c == null) { resp.put("ok", false); resp.put("error", "no contacts provider"); return; }
            java.util.LinkedHashMap<Long, JSONObject> map = new java.util.LinkedHashMap<>();
            while (c.moveToNext()) {
                try {
                    int idIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID);
                    if (idIdx < 0) continue;
                    long id = c.getLong(idIdx);
                    JSONObject o = map.get(id);
                    if (o == null) {
                        if (map.size() >= count) continue;
                        o = new JSONObject();
                        int nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                        if (nameIdx >= 0) {
                            String name = c.getString(nameIdx);
                            if (name != null) o.put("name", name);
                        }
                        o.put("numbers", new JSONArray());
                        map.put(id, o);
                    }
                    int numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                    if (numIdx >= 0) {
                        String number = c.getString(numIdx);
                        if (number != null && !number.isEmpty()) {
                            JSONArray nums = o.getJSONArray("numbers");
                            boolean dup = false;
                            for (int i = 0; i < nums.length(); i++) {
                                if (number.equals(nums.optString(i, ""))) { dup = true; break; }
                            }
                            if (!dup) nums.put(number);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            try { c.close(); } catch (Throwable ignored) {}
            c = null;
            if (!map.isEmpty()) {
                StringBuilder idList = new StringBuilder();
                for (Long id : map.keySet()) {
                    if (idList.length() > 0) idList.append(",");
                    idList.append(id);
                }
                String emailSelection = ContactsContract.CommonDataKinds.Email.CONTACT_ID + " IN (" + idList + ")";
                String[] emailProjection = new String[]{
                        ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                        ContactsContract.CommonDataKinds.Email.ADDRESS
                };
                Cursor ec = null;
                try {
                    ec = ctx.getContentResolver().query(
                            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                            emailProjection,
                            emailSelection,
                            null,
                            null);
                    if (ec != null) {
                        while (ec.moveToNext()) {
                            try {
                                int idIdx = ec.getColumnIndex(ContactsContract.CommonDataKinds.Email.CONTACT_ID);
                                int addrIdx = ec.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS);
                                if (idIdx < 0 || addrIdx < 0) continue;
                                long id = ec.getLong(idIdx);
                                String addr = ec.getString(addrIdx);
                                if (addr == null || addr.isEmpty()) continue;
                                JSONObject o = map.get(id);
                                if (o == null) continue;
                                JSONArray emails = o.optJSONArray("emails");
                                if (emails == null) {
                                    emails = new JSONArray();
                                    o.put("emails", emails);
                                }
                                boolean dup = false;
                                for (int i = 0; i < emails.length(); i++) {
                                    if (addr.equals(emails.optString(i, ""))) { dup = true; break; }
                                }
                                if (!dup) emails.put(addr);
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (ec != null) try { ec.close(); } catch (Throwable ignored) {}
                }
            }
            JSONArray out = new JSONArray();
            for (JSONObject o : map.values()) {
                try {
                    if (!o.has("name")) o.put("name", "");
                    JSONArray nums = o.optJSONArray("numbers");
                    if (nums == null) { nums = new JSONArray(); o.put("numbers", nums); }
                    JSONArray emails = o.optJSONArray("emails");
                    if (emails == null) { emails = new JSONArray(); o.put("emails", emails); }
                    o.put("number", nums.length() > 0 ? nums.optString(0, "") : "");
                    o.put("email", emails.length() > 0 ? emails.optString(0, "") : "");
                    out.put(o);
                } catch (Throwable ignored) {}
            }
            resp.put("ok", true);
            resp.put("contacts", out);
            resp.put("count", out.length());
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", String.valueOf(t));
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private static String callTypeName(int type) {
        switch (type) {
            case CallLog.Calls.INCOMING_TYPE: return "incoming";
            case CallLog.Calls.OUTGOING_TYPE: return "outgoing";
            case CallLog.Calls.MISSED_TYPE: return "missed";
            case CallLog.Calls.VOICEMAIL_TYPE: return "voicemail";
            case CallLog.Calls.REJECTED_TYPE: return "rejected";
            case CallLog.Calls.BLOCKED_TYPE: return "blocked";
            case CallLog.Calls.ANSWERED_EXTERNALLY_TYPE: return "answered_externally";
            default: return "unknown";
        }
    }

    // ─────────────────────── privacy / redaction helpers ─────────────────

    private static JSONObject privacyRefusal() throws Exception {
        return new JSONObject()
                .put("ok", false)
                .put("error", "privacy mode")
                .put("privacy", true);
    }

    private static void redactNodes(Context ctx, JSONArray nodes, boolean sensitive) {
        if (nodes == null) return;
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject n = nodes.optJSONObject(i);
            if (n == null) continue;
            try {
                String t = n.optString("text", "");
                String d = n.optString("desc", "");
                if (sensitive) {
                    if (!t.isEmpty()) n.put("text", Redaction.MASK);
                    if (!d.isEmpty()) n.put("desc", Redaction.MASK);
                } else {
                    if (!t.isEmpty()) n.put("text", Redaction.redactText(ctx, t));
                    if (!d.isEmpty()) n.put("desc", Redaction.redactText(ctx, d));
                }
            } catch (Exception ignored) {}
        }
    }

    private static JSONArray snapshotLog() {
        JSONArray arr = new JSONArray();
        synchronized (LOG) {
            java.util.Iterator<JSONObject> it = LOG.descendingIterator();
            while (it.hasNext()) arr.put(it.next());
        }
        return arr;
    }

    // ─────────────────────────── shared helpers ──────────────────────────

    /** Resolve a tap/swipe coordinate to absolute pixels.
     *
     *  Accepts a fractional value in [0,1] ("tap at 50 percent width"), a
     *  bare number greater than 1 (treated as absolute pixels), or the
     *  string "center" / "middle" (the midpoint). The result is clamped to
     *  the display span. Returns -1 when the value is absent or unparseable
     *  so callers can report a validation error.
     */
    private static int resolveCoord(Object v, int span) {
        if (span <= 0) return -1;
        if (v instanceof String) {
            String str = ((String) v).trim().toLowerCase(Locale.US);
            if (str.equals("center") || str.equals("middle") || str.equals("c")) {
                return span / 2;
            }
            try {
                v = Double.parseDouble(str);
            } catch (NumberFormatException nfe) {
                return -1;
            }
        }
        if (!(v instanceof Number)) return -1;
        double d = ((Number) v).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) return -1;
        int px = (d >= 0.0 && d <= 1.0) ? (int) Math.round(d * (span - 1)) : (int) Math.round(d);
        return Math.max(0, Math.min(span - 1, px));
    }

    private static DisplayMetrics readDisplayMetrics(Context ctx) {
        final DisplayMetrics dm = new DisplayMetrics();
        final Object lock = new Object();
        final boolean[] done = { false };
        Handler h = new Handler(Looper.getMainLooper());
        h.post(() -> {
            try {
                WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null && wm.getDefaultDisplay() != null) {
                    wm.getDefaultDisplay().getRealMetrics(dm);
                } else {
                    DisplayMetrics r = ctx.getResources().getDisplayMetrics();
                    dm.setTo(r);
                }
            } catch (Exception e) {
                DisplayMetrics r = ctx.getResources().getDisplayMetrics();
                dm.setTo(r);
            } finally {
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            }
        });
        synchronized (lock) {
            long deadline = System.currentTimeMillis() + 2000;
            while (!done[0]) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try { lock.wait(left); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        if (!done[0]) {
            DisplayMetrics r = ctx.getResources().getDisplayMetrics();
            dm.setTo(r);
        }
        return dm;
    }

    private static JSONArray listLaunchableApps(Context ctx) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(main, 0);
        List<ResolveInfo> list = new ArrayList<>(resolved);
        Collections.sort(list, new Comparator<ResolveInfo>() {
            @Override public int compare(ResolveInfo a, ResolveInfo b) {
                CharSequence la = a.loadLabel(pm);
                CharSequence lb = b.loadLabel(pm);
                String sa = la == null ? "" : la.toString();
                String sb = lb == null ? "" : lb.toString();
                return sa.compareToIgnoreCase(sb);
            }
        });
        JSONArray out = new JSONArray();
        for (ResolveInfo ri : list) {
            if (ri.activityInfo == null) continue;
            JSONObject o = new JSONObject();
            o.put("package", ri.activityInfo.packageName);
            CharSequence label = ri.loadLabel(pm);
            o.put("label", label == null ? ri.activityInfo.packageName : label.toString());
            out.put(o);
        }
        return out;
    }

    private static void fillAppUsage(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        // Usage access is a special runtime grant (Settings -> Usage access).
        android.app.AppOpsManager aom = (android.app.AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
        if (aom.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), ctx.getPackageName()) != android.app.AppOpsManager.MODE_ALLOWED) {
            resp.put("ok", false);
            resp.put("error", "usage access not granted");
            resp.put("grant_hint", "Settings -> Apps -> Special access -> Usage access -> Hermes CoAgent");
            return;
        }
        android.app.usage.UsageStatsManager usm =
                (android.app.usage.UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        long now = System.currentTimeMillis();
        // Aggregate per package: max lastTimeUsed + summed foreground time
        // across whatever intervals the system returned.
        java.util.Map<String, long[]> agg = new java.util.HashMap<>();
        List<android.app.usage.UsageStats> stats = usm.queryUsageStats(
                android.app.usage.UsageStatsManager.INTERVAL_BEST, 0L, now);
        if (stats != null) {
            for (android.app.usage.UsageStats us : stats) {
                long[] e = agg.get(us.getPackageName());
                if (e == null) { e = new long[]{0L, 0L}; agg.put(us.getPackageName(), e); }
                if (us.getLastTimeUsed() > e[0]) e[0] = us.getLastTimeUsed();
                e[1] += us.getTotalTimeInForeground();
            }
        }
        PackageManager pm = ctx.getPackageManager();
        long unusedDays = req.optLong("unused_days", 0);
        long cutoff = unusedDays > 0 ? now - unusedDays * 86400_000L : 0L;
        java.util.List<JSONObject> list = new java.util.ArrayList<>();
        for (android.content.pm.ApplicationInfo ai : pm.getInstalledApplications(0)) {
            String pkg = ai.packageName;
            long[] e = agg.get(pkg);
            long lastUsed = e != null ? e[0] : 0L;
            long fg = e != null ? e[1] : 0L;
            long firstInstall = 0L;
            long lastUpdate = 0L;
            try {
                android.content.pm.PackageInfo pi = pm.getPackageInfo(pkg, 0);
                firstInstall = pi.firstInstallTime;
                lastUpdate = pi.lastUpdateTime;
            } catch (Throwable ignored) {}
            // "unused since" heuristic: an app with no recorded usage falls back
            // to its install time, so "installed >1yr ago but never opened" counts
            // as unused for >1yr instead of being indistinguishable from a fresh
            // install. Install times before 2010 are bogus epoch-ish placeholders
            // (system overlays) that would yield absurd days_unused — clamp them.
            long MIN_INSTALL_MS = 1262304000000L; // 2010-01-01
            long unusedSince = lastUsed > 0 ? lastUsed
                    : (firstInstall >= MIN_INSTALL_MS ? firstInstall : 0L);
            if (unusedDays > 0 && (unusedSince == 0L || unusedSince > cutoff)) continue;
            JSONObject o = new JSONObject();
            o.put("package", pkg);
            try { o.put("label", ai.loadLabel(pm).toString()); } catch (Throwable ignored) { o.put("label", pkg); }
            o.put("last_time_used", lastUsed);
            o.put("total_foreground_ms", fg);
            o.put("first_install_time", firstInstall);
            o.put("last_update_time", lastUpdate);
            o.put("is_system", (ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0);
            o.put("unused_since_ms", unusedSince);
            o.put("days_unused", unusedSince > 0 ? Math.min((now - unusedSince) / 86400_000L, 9999L) : 0L);
            list.add(o);
        }
        java.util.Collections.sort(list, (a, b) -> Long.compare(a.optLong("unused_since_ms"), b.optLong("unused_since_ms")));
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        resp.put("ok", true);
        resp.put("apps", arr);
        resp.put("count", arr.length());
    }

    // ─────────────────── file transfer / package admin ───────────────────

    private static final long FILE_GET_CAP_BYTES = 8L * 1024 * 1024;

    // Absolute paths are honored as-is; scoped storage already prevents a
    // normal app from reaching another app's private data. Relative paths
    // (and "") resolve under the app's own external files dir.
    private static File resolvePath(Context ctx, String path) {
        if (path == null || path.isEmpty()) return ctx.getExternalFilesDir(null);
        File p = new File(path);
        if (p.isAbsolute()) return p;
        File base = ctx.getExternalFilesDir(null);
        return base == null ? p : new File(base, path);
    }

    private static void fileList(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        File dir = resolvePath(ctx, req.optString("path", ""));
        if (dir == null || !dir.exists()) { resp.put("ok", false); resp.put("error", "not found"); return; }
        if (!dir.isDirectory()) { resp.put("ok", false); resp.put("error", "not a directory"); return; }
        File[] items = dir.listFiles();
        if (items == null) { resp.put("ok", false); resp.put("error", "unreadable"); return; }
        java.util.Arrays.sort(items, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        JSONArray arr = new JSONArray();
        for (File f : items) {
            JSONObject o = new JSONObject();
            o.put("name", f.getName());
            o.put("dir", f.isDirectory());
            o.put("size", f.isDirectory() ? 0 : f.length());
            o.put("mtime_ms", f.lastModified());
            arr.put(o);
        }
        resp.put("files", arr);
        resp.put("count", arr.length());
    }

    private static void fileInfo(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        File f = resolvePath(ctx, req.optString("path", ""));
        boolean exists = f != null && f.exists();
        resp.put("exists", exists);
        if (!exists) {
            resp.put("is_dir", false);
            resp.put("size", 0);
            resp.put("mtime_ms", 0);
            resp.put("readable", false);
            resp.put("writable", false);
            return;
        }
        resp.put("is_dir", f.isDirectory());
        resp.put("size", f.isDirectory() ? 0 : f.length());
        resp.put("mtime_ms", f.lastModified());
        resp.put("readable", f.canRead());
        resp.put("writable", f.canWrite());
    }

    private static void fileGet(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        File f = resolvePath(ctx, req.optString("path", ""));
        if (f == null || !f.exists()) { resp.put("exists", false); return; }
        if (!f.isFile()) { resp.put("ok", false); resp.put("error", "not a file"); return; }
        long size = f.length();
        if (size > FILE_GET_CAP_BYTES) {
            resp.put("ok", false);
            resp.put("error", "file too large (" + size + " bytes, cap 8 MB)");
            return;
        }
        try {
            byte[] data = new byte[(int) size];
            int off = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n < 0) break;
                    off += n;
                }
            }
            resp.put("exists", true);
            resp.put("size", off);
            if (off < data.length) resp.put("truncated", true);
            resp.put("base64", Base64.encodeToString(data, 0, off, Base64.NO_WRAP));
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", "read failed: " + e.getMessage());
        }
    }

    private static void filePut(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String path = req.optString("path", "");
        if (path.isEmpty()) { resp.put("ok", false); resp.put("error", "path required"); return; }
        boolean append = req.optBoolean("append", false);
        byte[] bytes;
        try {
            bytes = Base64.decode(req.optString("data", ""), Base64.DEFAULT);
        } catch (IllegalArgumentException iae) {
            resp.put("ok", false); resp.put("error", "bad base64: " + iae.getMessage()); return;
        }
        File f = resolvePath(ctx, path);
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f, append)) {
                out.write(bytes);
            }
            resp.put("bytes_written", bytes.length);
            resp.put("path", f.getAbsolutePath());
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", "write failed: " + e.getMessage());
        }
    }

    private static void fileDelete(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String path = req.optString("path", "");
        if (path.isEmpty()) { resp.put("ok", false); resp.put("error", "path required"); return; }
        File f = resolvePath(ctx, path);
        if (!f.exists()) { resp.put("ok", false); resp.put("error", "not found"); return; }
        if (f.isDirectory()) {
            String[] children = f.list();
            if (children != null && children.length > 0) {
                resp.put("ok", false); resp.put("error", "directory not empty"); return;
            }
        }
        boolean ok = f.delete();
        if (!ok) { resp.put("ok", false); resp.put("error", "delete failed"); return; }
        resp.put("deleted", true);
    }

    /** Wrap a path in single quotes for sh -c, escaping any embedded quotes. */
    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static void installApk(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String url = req.optString("url", "");
        if (url.isEmpty()) { resp.put("ok", false); resp.put("error", "url required"); return; }
        Uri parsed;
        try { parsed = Uri.parse(url); }
        catch (Throwable t) { resp.put("ok", false); resp.put("error", "bad url"); return; }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            resp.put("ok", false);
            resp.put("error", "scheme not allowed: " + scheme);
            return;
        }

        File dir = new File(ctx.getExternalFilesDir(null), "downloads");
        if (!dir.exists()) dir.mkdirs();
        String last = parsed.getLastPathSegment();
        if (last == null || last.isEmpty()) last = "download.apk";
        last = last.replaceAll("[^A-Za-z0-9._-]", "_");
        if (!last.toLowerCase(Locale.ROOT).endsWith(".apk")) last = last + ".apk";
        File apk = new File(dir, last);

        long downloaded = 0;
        String sha256Hex;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            int code = c.getResponseCode();
            if (code != 200) {
                resp.put("ok", false);
                resp.put("error", "http " + code);
                return;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = c.getInputStream();
                 FileOutputStream out = new FileOutputStream(apk)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    downloaded += n;
                }
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            sha256Hex = sb.toString();
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", "download failed: " + e.getMessage());
            resp.put("downloaded_bytes", downloaded);
            return;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }

        resp.put("downloaded_bytes", downloaded);
        resp.put("sha256", sha256Hex);

        // Silent install via Shizuku first (no dialog, no background-activity restriction).
        // This is what makes "install on its own" actually work when Shizuku is running.
        if (ShizukuShell.available() && ShizukuShell.granted()) {
            String p = apk.getAbsolutePath();
            String out = ShizukuShell.exec("pm install -r -d " + shellQuote(p));
            resp.put("install_method", "shizuku");
            resp.put("install_output", out);
            boolean ok = out != null && (out.contains("Success") || out.contains("success"));
            resp.put("install_started", ok);
            resp.put("ok", ok);
            if (!ok) resp.put("error", "shizuku install failed: " + out);
            return;
        }

        // No Shizuku: fall back to PackageInstaller (needs the install dialog / "install
        // unknown apps" permission). Report the permission state so the agent can guide the user.
        if (!ctx.getPackageManager().canRequestPackageInstalls()) {
            resp.put("ok", false);
            resp.put("error", "no Shizuku and 'install unknown apps' not granted for this app");
            resp.put("install_started", false);
            return;
        }

        boolean started = false;
        String startError = null;
        PackageInstaller.Session session = null;
        InstallStatusHandle statusHandle = null;
        try {
            PackageInstaller pkgInstaller = ctx.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            int sessionId = pkgInstaller.createSession(params);
            session = pkgInstaller.openSession(sessionId);
            try (OutputStream sOut = session.openWrite("hermes_install", 0, apk.length());
                 FileInputStream fin = new FileInputStream(apk)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = fin.read(buf)) > 0) sOut.write(buf, 0, n);
                session.fsync(sOut);
            }
            statusHandle = installStatusSender(ctx, "INSTALL", sessionId);
            // Capture the handle locally so we can null the finally guard
            // BEFORE commit() — if commit throws AFTER handing off ownership to
            // PackageInstaller (platform behavior on some ROMs), the finally
            // block must not try to unregister an already-handed-off receiver.
            final InstallStatusHandle local = statusHandle;
            statusHandle = null;
            try {
                session.commit(local.sender);
                started = true;
            } catch (Throwable commitErr) {
                // Handoff never happened (or partially) — unregister ourselves
                // to avoid leaking the receiver. Idempotent.
                local.unregister();
                throw commitErr;
            }
        } catch (Throwable t) {
            startError = String.valueOf(t);
        } finally {
            if (statusHandle != null) statusHandle.unregister();
            if (session != null) try { session.close(); } catch (Throwable ignored) {}
        }

        resp.put("install_started", started);
        if (!started) {
            resp.put("ok", false);
            resp.put("error", "install failed: " + startError);
        }
    }

    private static void uninstallPackage(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String pkg = req.optString("package", "");
        if (pkg.isEmpty()) { resp.put("ok", false); resp.put("error", "package required"); return; }
        boolean requested = false;
        String method = "";
        String piError = null;
        InstallStatusHandle statusHandle = null;
        try {
            PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
            statusHandle = installStatusSender(ctx, "UNINSTALL", pkg.hashCode());
            pi.uninstall(pkg, statusHandle.sender);
            statusHandle = null;
            requested = true;
            method = "package_installer";
        } catch (Throwable t) {
            piError = String.valueOf(t);
        } finally {
            if (statusHandle != null) statusHandle.unregister();
        }
        if (!requested) {
            try {
                Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                requested = true;
                method = "action_delete";
            } catch (Throwable t2) {
                resp.put("ok", false);
                resp.put("error", "uninstall failed: " + (piError != null ? piError + " / " : "") + t2.getMessage());
                return;
            }
        }
        resp.put("requested", requested);
        resp.put("method", method);
    }

    // ──────────────────────────────── time ────────────────────────────────

    private static void fillTime(Context ctx, JSONObject resp) {
        try {
            long now = System.currentTimeMillis();
            resp.put("epoch_ms", now);

            java.util.TimeZone tz = java.util.TimeZone.getDefault();
            int tzOffsetMs = tz.getOffset(now);
            resp.put("timezone", tz.getID());
            resp.put("tz_offset_ms", tzOffsetMs);
            resp.put("tz_offset_min", tzOffsetMs / 60000);

            java.text.SimpleDateFormat utc =
                    new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            utc.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            resp.put("iso_utc", utc.format(new java.util.Date(now)));

            java.text.SimpleDateFormat local =
                    new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            local.setTimeZone(tz);
            resp.put("iso_local", local.format(new java.util.Date(now)));

            java.util.Calendar cal = java.util.Calendar.getInstance();
            resp.put("hour", cal.get(java.util.Calendar.HOUR_OF_DAY));
            resp.put("minute", cal.get(java.util.Calendar.MINUTE));

            long uptime = android.os.SystemClock.elapsedRealtime();
            resp.put("uptime_ms", uptime);
            resp.put("boot_epoch_ms", now - uptime);

            try {
                resp.put("is_24h", android.text.format.DateFormat.is24HourFormat(ctx));
            } catch (Throwable ignored) {
                resp.put("is_24h", true);
            }

            resp.put("ok", true);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void fillStatus(Context ctx, JSONObject resp) {
        try {
            resp.put("accessibility", HermesAccessibilityService.instance != null);
            resp.put("notification_listener", HermesNotificationListener.instance != null);
            resp.put("foreground_service", RemoteControlService.isRunning);
            resp.put("write_settings", Settings.System.canWrite(ctx));

            try {
                PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                long versionCode;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    versionCode = info.getLongVersionCode();
                } else {
                    versionCode = info.versionCode;
                }
                resp.put("version_name", info.versionName == null ? "" : info.versionName);
                resp.put("version_code", versionCode);
            } catch (Exception ignored) {
                resp.put("version_name", "");
                resp.put("version_code", 0L);
            }

            JSONObject remote = new JSONObject();
            try {
                remote.put("enabled", RemoteRelayClient.isEnabled(ctx));
                RemoteRelayClient client = RemoteRelayClient.get(ctx);
                remote.put("status", client.status().name().toLowerCase(Locale.US));
                String detail = client.statusDetail();
                remote.put("detail", detail == null ? "" : detail);
            } catch (Throwable t) {
                remote.put("enabled", false);
                remote.put("status", "off");
                remote.put("detail", String.valueOf(t));
            }
            resp.put("remote_mode", remote);

            String[] keys = {
                    PermissionPrefs.LOC, PermissionPrefs.BG_LOC, PermissionPrefs.CAM,
                    PermissionPrefs.MIC, PermissionPrefs.PHONE, PermissionPrefs.POST_NOTIF,
                    PermissionPrefs.DND, PermissionPrefs.NOTIF_LISTENER, PermissionPrefs.BATT,
                    PermissionPrefs.OVERLAY, PermissionPrefs.BT
            };
            JSONObject perms = new JSONObject();
            for (String key : keys) {
                JSONObject entry = new JSONObject();
                try {
                    entry.put("wanted", PermissionPrefs.wants(ctx, key));
                    entry.put("granted", PermissionPrefs.isGranted(ctx, key));
                    entry.put("enabled", PermissionPrefs.enabled(ctx, key));
                    entry.put("applicable", PermissionPrefs.isApplicable(key));
                } catch (Throwable ignored) {}
                perms.put(key, entry);
            }
            resp.put("permissions", perms);

            resp.put("ok", true);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", String.valueOf(e)); } catch (Exception ignored) {}
        }
    }

    private static void appInfo(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String pkg = req.optString("package", "");
        if (pkg.isEmpty()) { resp.put("ok", false); resp.put("error", "package required"); return; }
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo info = pm.getPackageInfo(pkg, 0);
            ApplicationInfo ai = info.applicationInfo;
            CharSequence label = ai != null ? ai.loadLabel(pm) : null;
            long versionCode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                versionCode = info.getLongVersionCode();
            } else {
                versionCode = info.versionCode;
            }
            resp.put("package", pkg);
            resp.put("label", label == null ? pkg : label.toString());
            resp.put("version_name", info.versionName == null ? "" : info.versionName);
            resp.put("version_code", versionCode);
            resp.put("target_sdk", ai == null ? 0 : ai.targetSdkVersion);
            resp.put("first_install_ms", info.firstInstallTime);
            resp.put("last_update_ms", info.lastUpdateTime);
        } catch (PackageManager.NameNotFoundException nnfe) {
            resp.put("ok", false);
            resp.put("error", "package not found");
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", String.valueOf(e));
        }
    }

    private static void packagesList(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String filter = req.optString("filter", "all").toLowerCase(Locale.US);
        String q = req.optString("q", "").toLowerCase(Locale.US);
        int limit = req.optInt("limit", 500);
        if (limit < 0) limit = 0;

        final PackageManager pm = ctx.getPackageManager();
        List<PackageInfo> all = pm.getInstalledPackages(0);
        List<PackageInfo> matched = new ArrayList<>();
        final java.util.HashMap<String, String> labels = new java.util.HashMap<>();

        for (PackageInfo pi : all) {
            ApplicationInfo ai = pi.applicationInfo;
            int flags = ai == null ? 0 : ai.flags;
            boolean isSystem = (flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
            boolean isUpdatedSystem = (flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
            switch (filter) {
                case "third_party":
                    if (isSystem) continue;
                    break;
                case "system":
                    if (!isSystem) continue;
                    break;
                case "updated":
                    if (!isUpdatedSystem) continue;
                    break;
                case "all":
                default:
                    break;
            }
            CharSequence lbl = ai != null ? ai.loadLabel(pm) : null;
            String label = (lbl == null || lbl.length() == 0) ? pi.packageName : lbl.toString();
            if (!q.isEmpty()) {
                if (!pi.packageName.toLowerCase(Locale.US).contains(q)
                        && !label.toLowerCase(Locale.US).contains(q)) continue;
            }
            labels.put(pi.packageName, label);
            matched.add(pi);
        }

        Collections.sort(matched, new Comparator<PackageInfo>() {
            @Override public int compare(PackageInfo a, PackageInfo b) {
                return labels.get(a.packageName).compareToIgnoreCase(labels.get(b.packageName));
            }
        });

        JSONArray arr = new JSONArray();
        int n = Math.min(limit, matched.size());
        for (int i = 0; i < n; i++) {
            PackageInfo pi = matched.get(i);
            ApplicationInfo ai = pi.applicationInfo;
            int flags = ai == null ? 0 : ai.flags;
            boolean isSystem = (flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
            long versionCode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                versionCode = pi.getLongVersionCode();
            } else {
                versionCode = pi.versionCode;
            }
            JSONObject o = new JSONObject();
            o.put("package", pi.packageName);
            o.put("label", labels.get(pi.packageName));
            o.put("version_name", pi.versionName == null ? "" : pi.versionName);
            o.put("version_code", versionCode);
            o.put("first_install_ms", pi.firstInstallTime);
            o.put("last_update_ms", pi.lastUpdateTime);
            o.put("system", isSystem);
            arr.put(o);
        }
        resp.put("count", arr.length());
        resp.put("packages", arr);
    }

    private static void killBackground(Context ctx, JSONObject req, JSONObject resp) throws Exception {
        String pkg = req.optString("package", "");
        if (pkg.isEmpty()) { resp.put("ok", false); resp.put("error", "package required"); return; }
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) { resp.put("ok", false); resp.put("error", "no activity manager"); return; }
            am.killBackgroundProcesses(pkg);
            resp.put("killed", true);
            resp.put("note", "force-stop of foreground apps requires root/device-owner");
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", String.valueOf(e));
        }
    }

    // Small holder so callers can unregister the receiver when the PackageInstaller
    // call (commit / uninstall) fails before the sender is handed to the platform.
    private static final class InstallStatusHandle {
        final IntentSender sender;
        private final Context app;
        private final BroadcastReceiver receiver;
        private boolean unregistered;
        InstallStatusHandle(Context app, BroadcastReceiver receiver, IntentSender sender) {
            this.app = app; this.receiver = receiver; this.sender = sender;
        }
        synchronized void unregister() {
            if (unregistered) return;
            unregistered = true;
            try { app.unregisterReceiver(receiver); } catch (Throwable ignored) {}
        }
    }

    // Wires up a PackageInstaller status callback that (a) auto-launches the
    // system's install/uninstall confirmation dialog when STATUS_PENDING_USER_ACTION
    // arrives, and (b) unregisters itself on any terminal status.
    private static InstallStatusHandle installStatusSender(Context ctx, String kind, int requestId) {
        final Context app = ctx.getApplicationContext();
        final String action = "com.hermescoagent.phone.PKG_STATUS." + kind + "." + requestId + "." + System.nanoTime();
        final InstallStatusHandle[] handleRef = new InstallStatusHandle[1];
        BroadcastReceiver rcv = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try { app.startActivity(confirm); } catch (Throwable ignored) {}
                    }
                    return;
                }
                if (handleRef[0] != null) handleRef[0].unregister();
            }
        };
        IntentFilter filter = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            app.registerReceiver(rcv, filter);
        }
        Intent intent = new Intent(action).setPackage(app.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        PendingIntent p = PendingIntent.getBroadcast(app, requestId, intent, flags);
        InstallStatusHandle handle = new InstallStatusHandle(app, rcv, p.getIntentSender());
        handleRef[0] = handle;
        return handle;
    }
}
