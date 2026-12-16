package com.hermescoagent.phone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Accessibility service — the input-injection core for remote control.
 * Tap, swipe, type, and global actions (back/home/recents/notifications).
 */
public class HermesAccessibilityService extends AccessibilityService {

    public static HermesAccessibilityService instance;

    /** Current driving agent (echo/hermes/claude/human), set by the command
     *  executor from the action's `agent` field so the cursor + presence can
     *  label who is controlling the phone. */
    public static volatile String agentName = "unknown";

    // Most-recent foreground state, updated from TYPE_WINDOW_STATE_CHANGED events
    // so `foreground` can answer instantly without walking the accessibility tree.
    private volatile String lastForegroundPackage = "";
    private volatile String lastForegroundActivity = "";
    private volatile String lastForegroundTitle = "";

    // StrokeDescription rejects durations <=0 and (implementation-defined) very
    // large values. Clamp to a sensible interactive range.
    private static final long MIN_SWIPE_MS = 50L;
    private static final long MAX_SWIPE_MS = 2000L;

    // Runaway-guard for tree dumps. 400 nodes covers dense UIs; 24 depth exceeds
    // any real Android view hierarchy but stops pathological cases.
    private static final int MAX_DUMP_NODES = 400;
    private static final int MAX_DUMP_DEPTH = 24;
    private static final int MAX_FIND_MATCHES = 20;
    private static final long DUMP_TIMEOUT_MS = 3000L;
    // If dumpNodes() times out and we have a recent snapshot, return it so a
    // stuck UI doesn't starve every subsequent find/toggle.
    private static final long STALE_DUMP_FALLBACK_MS = 10_000L;

    private volatile JSONArray lastGoodDump;
    private volatile long lastGoodDumpTs;

    private final java.util.ArrayDeque<JSONObject> toastLog = new java.util.ArrayDeque<>();
    private static final int MAX_TOASTS = 50;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null) return;
            int type = event.getEventType();
            if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                captureToast(event);
                return;
            }
            if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
            try {
                CharSequence pkg = event.getPackageName();
                lastForegroundPackage = pkg == null ? "" : pkg.toString();
            } catch (Throwable ignored) {}
            try {
                CharSequence cls = event.getClassName();
                lastForegroundActivity = cls == null ? "" : cls.toString();
            } catch (Throwable ignored) {}
            String title = "";
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    for (AccessibilityWindowInfo w : getWindows()) {
                        if (w == null) continue;
                        if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            CharSequence t = w.getTitle();
                            if (t != null) { title = t.toString(); break; }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            lastForegroundTitle = title;
        } catch (Throwable ignored) {}
    }

    /** Capture a toast/popup (TYPE_NOTIFICATION_STATE_CHANGED) into a bounded
     *  ring buffer so the agent can read transient messages after the fact. */
    private void captureToast(AccessibilityEvent event) {
        try {
            String text = "";
            try {
                java.util.List<CharSequence> texts = event.getText();
                if (texts != null && !texts.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (CharSequence t : texts) if (t != null) sb.append(t).append(' ');
                    text = sb.toString().trim();
                }
            } catch (Throwable ignored) {}
            String pkg = "";
            String cls = "";
            try { pkg = event.getPackageName() == null ? "" : event.getPackageName().toString(); } catch (Throwable ignored) {}
            try { cls = event.getClassName() == null ? "" : event.getClassName().toString(); } catch (Throwable ignored) {}
            JSONObject o = new JSONObject();
            o.put("text", text);
            o.put("pkg", pkg);
            o.put("class", cls);
            o.put("ts", System.currentTimeMillis());
            synchronized (toastLog) {
                toastLog.addLast(o);
                while (toastLog.size() > MAX_TOASTS) toastLog.removeFirst();
            }
        } catch (Throwable ignored) {}
    }

    /** Most recent toasts/popups, oldest first. */
    public JSONArray recentToasts() {
        JSONArray arr = new JSONArray();
        synchronized (toastLog) {
            for (JSONObject o : toastLog) arr.put(o);
        }
        return arr;
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public boolean tap(int x, int y) {
        return tap(x, y, 80L);
    }

    /** Tap with explicit press-hold duration. Short ~60ms → cleaner tap on
     *  twitchy UIs; ~200ms → nearly long-press territory, use sparingly. */
    public boolean tap(int x, int y, long holdMs) {
        PointerOverlay.show(this, x, y, agentName);
        long hold = Math.max(10L, Math.min(300L, holdMs));
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, hold)).build();
        GestureOutcome o = dispatchBlocking(g, hold + 400L);
        return o.completed;
    }

    public boolean longPress(int x, int y, long durationMs) {
        PointerOverlay.show(this, x, y, agentName);
        long duration = Math.max(MIN_SWIPE_MS, Math.min(MAX_SWIPE_MS, durationMs));
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, duration)).build();
        GestureOutcome o = dispatchBlocking(g, duration + 400L);
        return o.completed;
    }

    public boolean swipe(int x1, int y1, int x2, int y2, long durationMs) {
        PointerOverlay.show(this, x1, y1, agentName);
        PointerOverlay.show(this, x2, y2, agentName);
        long duration = Math.max(MIN_SWIPE_MS, Math.min(MAX_SWIPE_MS, durationMs));
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, duration)).build();
        GestureOutcome o = dispatchBlocking(g, duration + 400L);
        return o.completed;
    }

    /** Result of a dispatched gesture: whether the system accepted the
     *  gesture, whether it ran to completion, or whether it was cancelled. */
    private static final class GestureOutcome {
        final boolean dispatched;
        final boolean completed;
        final boolean cancelled;
        GestureOutcome(boolean d, boolean c, boolean x) {
            dispatched = d; completed = c; cancelled = x;
        }
    }

    /** Dispatch a gesture and block (up to {@code timeoutMs}) for the result
     *  callback. Used so {@code ok} in command responses reflects whether the
     *  gesture actually ran, not merely whether it was accepted. */
    private GestureOutcome dispatchBlocking(GestureDescription g, long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] state = { false, false }; // [completed, cancelled]
        boolean dispatched;
        try {
            dispatched = dispatchGesture(g, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gesture) {
                    state[0] = true; latch.countDown();
                }
                @Override public void onCancelled(GestureDescription gesture) {
                    state[1] = true; latch.countDown();
                }
            }, null);
        } catch (Throwable t) {
            return new GestureOutcome(false, false, false);
        }
        if (!dispatched) return new GestureOutcome(false, false, false);
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                // Callback never fired — treat as dispatched-but-unknown.
                return new GestureOutcome(true, false, false);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new GestureOutcome(true, false, false);
        }
        return new GestureOutcome(true, state[0], state[1]);
    }

    /**
     * Two-finger pinch at (cx,cy). {@code scale} > 1 spreads the fingers
     * apart → zoom IN; {@code scale} < 1 brings them together → zoom OUT.
     * Radius is density-scaled (~40dp baseline) and clamped to the distance
     * from the nearest screen edge so endpoints never land off-screen.
     * Returns an error when {@code scale ≈ 1} (would be a stationary
     * two-finger hold, not a real pinch gesture).
     */
    public JSONObject pinchDetailed(int cx, int cy, float scale, long durationMs) throws JSONException {
        JSONObject resp = new JSONObject();
        if (Float.isNaN(scale) || Math.abs(scale - 1.0f) < 0.02f) {
            resp.put("ok", false);
            resp.put("error", "scale ≈ 1 is a no-op");
            return resp;
        }
        long duration = Math.max(MIN_SWIPE_MS, Math.min(MAX_SWIPE_MS, durationMs));

        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        // 40dp baseline — a single-element tap target is ~48dp, so the fingers
        // start outside one UI element on normal-density displays.
        float baseRadius = 40f * dm.density;
        // Clamp to the distance to the nearest edge so BOTH stroke endpoints
        // stay on-screen even near the sides — some OEMs silently drop
        // gestures that start outside the display rect.
        float edgeMargin = Math.max(1f, Math.min(cx, dm.widthPixels - cx) - dm.density * 2f);
        float pinchRadius = Math.max(1f, Math.min(baseRadius, edgeMargin));
        float endRadius = pinchRadius * scale;
        // Keep the end-radius on-screen too.
        endRadius = Math.max(1f, Math.min(edgeMargin, endRadius));
        float effectiveScale = pinchRadius > 0 ? (endRadius / pinchRadius) : 1f;

        float leftStartX = cx - pinchRadius, leftEndX = cx - endRadius;
        float rightStartX = cx + pinchRadius, rightEndX = cx + endRadius;

        // Show the cursor at BOTH fingers so the owner can see what the agent
        // is actually doing (not just the center).
        PointerOverlay.show(this, (int) leftStartX, cy, agentName);
        PointerOverlay.show(this, (int) rightStartX, cy, agentName);

        Path p1 = new Path();
        p1.moveTo(leftStartX, cy);
        p1.lineTo(leftEndX, cy);
        Path p2 = new Path();
        p2.moveTo(rightStartX, cy);
        p2.lineTo(rightEndX, cy);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, duration))
                .addStroke(new GestureDescription.StrokeDescription(p2, 0, duration))
                .build();
        GestureOutcome o = dispatchBlocking(g, duration + 400L);
        resp.put("ok", o.completed);
        resp.put("dispatched", o.dispatched);
        resp.put("completed", o.completed);
        resp.put("cancelled", o.cancelled);
        resp.put("scale", scale);
        resp.put("effective_scale", (double) effectiveScale);
        resp.put("pinch_radius", (int) pinchRadius);
        resp.put("duration", duration);
        return resp;
    }

    public boolean pinch(int cx, int cy, float scale, long durationMs) {
        try {
            JSONObject r = pinchDetailed(cx, cy, scale, durationMs);
            return r.optBoolean("ok", false);
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean globalAction(String code) {
        if (code == null) return false;
        switch (code) {
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings": return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "power": return performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            case "lock": return lockScreen();
            default: return false;
        }
    }

    /** Lock the screen via accessibility. Requires API 28+. */
    public boolean lockScreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
        return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    /** Detect the soft keyboard (IME) window: visible + height + top edge. */
    public org.json.JSONObject keyboardInfo() {
        org.json.JSONObject out = new org.json.JSONObject();
        try {
            out.put("visible", false);
            out.put("height", 0);
            out.put("top", 0);
            java.util.List<android.view.accessibility.AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (android.view.accessibility.AccessibilityWindowInfo w : wins) {
                    if (w != null && w.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        android.graphics.Rect b = new android.graphics.Rect();
                        w.getBoundsInScreen(b);
                        out.put("visible", true);
                        out.put("height", b.height());
                        out.put("top", b.top);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public boolean type(String text) {
        if (text == null) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo node = findFocusedEditable(root);
        if (node == null) node = findFirstEditable(root);
        if (node == null) return false;
        // ACTION_SET_TEXT silently no-ops on unfocused nodes on some OEM ROMs.
        if (!node.isFocused()) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true;
        // Some OEM ROMs land focus asynchronously — retry once after a brief
        // settle before falling back to the paste path. Prefer this to paste
        // because paste leaves the clipboard dirty for the user.
        try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true;
        // Fallback: set clipboard + paste on focused node. Robust for composed
        // characters (emoji, surrogate pairs) that some IMEs reject via SET_TEXT.
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("hermes", text));
                return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Capture the current screen as a software ARGB_8888 bitmap (API 30+),
     *  or null on failure/timeout. Used by the OCR action. */
    public Bitmap captureBitmap() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> ref = new AtomicReference<>();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, screenshotCallbackExec(),
                    new TakeScreenshotCallback() {
                        @Override public void onSuccess(ScreenshotResult result) {
                            HardwareBuffer hb = null; Bitmap wrapped = null;
                            try {
                                hb = result.getHardwareBuffer();
                                wrapped = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                                if (wrapped != null) ref.set(wrapped.copy(Bitmap.Config.ARGB_8888, false));
                            } catch (Throwable ignored) {
                            } finally {
                                if (wrapped != null) wrapped.recycle();
                                if (hb != null) hb.close();
                                latch.countDown();
                            }
                        }
                        @Override public void onFailure(int errorCode) { latch.countDown(); }
                    });
            latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
        return ref.get();
    }

    /** Find the best-matching live node by text/label query. Delegates to
     *  {@link #findMatchByIndex} so ranking logic lives in one place. */
    private AccessibilityNodeInfo findLiveNode(String query) {
        try {
            JSONObject best = findMatchByIndex(query, -1);
            if (best == null) return null;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            final AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
            walkLiveNode(root, 0, best.optInt("id", -1), 0, found);
            return found[0];
        } catch (JSONException je) {
            return null;
        }
    }

    /** Type into a specific node found by query (uses ACTION_SET_TEXT directly,
     *  no need to tap/focus first). */
    public JSONObject setText(String query, String text) throws JSONException {
        JSONObject resp = new JSONObject();
        AccessibilityNodeInfo node = findLiveNode(query);
        if (node == null) { resp.put("ok", false); resp.put("error", "no matching node"); return resp; }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text == null ? "" : text);
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        resp.put("ok", ok);
        resp.put("query", query);
        return resp;
    }

    /** Expand a collapsible node (accordion, dropdown) found by query. */
    public JSONObject expand(String query) throws JSONException {
        JSONObject resp = new JSONObject();
        AccessibilityNodeInfo node = findLiveNode(query);
        if (node == null) { resp.put("ok", false); resp.put("error", "no matching node"); return resp; }
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_EXPAND);
        resp.put("ok", ok);
        resp.put("query", query);
        return resp;
    }

    /** Collapse an expanded node (accordion, dropdown) found by query. */
    public JSONObject collapse(String query) throws JSONException {
        JSONObject resp = new JSONObject();
        AccessibilityNodeInfo node = findLiveNode(query);
        if (node == null) { resp.put("ok", false); resp.put("error", "no matching node"); return resp; }
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_COLLAPSE);
        resp.put("ok", ok);
        resp.put("query", query);
        return resp;
    }

    /** Scroll the first scrollable node in the tree. dir=true → forward/down.
     *  Thin wrapper around {@link #scrollWithState(boolean)}; retained for
     *  callers that only need a boolean. */
    public boolean scroll(boolean forward) {
        try {
            JSONObject r = scrollWithState(forward);
            return r.optBoolean("moved", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Scroll and report edge state. Prefers a real accessibility scroll on
     * the first scrollable node; falls back to a swipe gesture only when no
     * scrollable node exists (e.g. launcher home). Returns
     * {@code {method, moved, at_edge, edge?}} where {@code edge} is
     * {@code "top"} or {@code "bottom"} when at the edge.
     */
    public JSONObject scrollWithState(boolean forward) throws JSONException {
        JSONObject out = new JSONObject();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo n = root == null ? null : findFirstScrollable(root);
        if (n != null) {
            int action = forward
                    ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
            boolean moved = n.performAction(action);
            out.put("method", "node");
            out.put("moved", moved);
            out.put("at_edge", !moved);
            if (!moved) out.put("edge", forward ? "bottom" : "top");
            return out;
        }
        // No scrollable node: swipe fallback + fingerprint diff to detect
        // whether anything actually moved (so the agent can stop after the
        // last page instead of blind-swiping forever).
        String before = uiFingerprint();
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int cx = Math.max(1, dm.widthPixels / 2);
        int yHi = (int) (dm.heightPixels * 0.8);
        int yLo = (int) (dm.heightPixels * 0.2);
        int y1 = forward ? yHi : yLo;
        int y2 = forward ? yLo : yHi;
        boolean dispatched = swipe(cx, y1, cx, y2, 300);
        try { Thread.sleep(400); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        String after = uiFingerprint();
        boolean moved = dispatched && before != null && after != null && !before.equals(after);
        out.put("method", "swipe");
        out.put("moved", moved);
        out.put("at_edge", !moved);
        if (!moved) out.put("edge", forward ? "bottom" : "top");
        return out;
    }

    /**
     * Short hash of the current UI tree (text + desc + bounds of each node).
     * Used to detect motion in the swipe fallback and by the {@code wait
     * until:"change"} sub-condition. Returns null when the tree dump fails.
     */
    public String uiFingerprint() {
        JSONArray arr = dumpNodes();
        if (arr == null) return null;
        StringBuilder sb = new StringBuilder(arr.length() * 24);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            sb.append(o.optString("text", "")).append('|')
              .append(o.optString("desc", "")).append('|')
              .append(o.optJSONArray("bounds")).append('\n');
        }
        return shortHash(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** SHA-256 of the input, hex-encoded and truncated to 16 chars. */
    static String shortHash(byte[] bytes) {
        if (bytes == null) return null;
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format(Locale.ROOT, "%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private AccessibilityNodeInfo findFirstScrollable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isScrollable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = findFirstScrollable(c);
            if (r != null) return r;
            // Recycle only if this wasn't the one we're returning — the
            // caller owns the returned node's lifetime on pre-API-33.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try { c.recycle(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findFocusedEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable() && node.isFocused()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = findFocusedEditable(c);
            if (r != null) return r;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try { c.recycle(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = findFirstEditable(c);
            if (r != null) return r;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try { c.recycle(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    /**
     * Walk the active-window accessibility tree and produce a flat JSONArray of
     * node objects (id, text, desc, cls, clickable, scrollable, bounds). The
     * root is always id 0. Marshals the accessibility calls to the main thread.
     *
     * @return array of nodes (possibly empty when no root is available), or
     *         null when the main-thread call times out.
     */
    public JSONArray dumpNodes() {
        final JSONArray[] result = { new JSONArray() };
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root == null) return;
                JSONArray arr = new JSONArray();
                walkNode(root, 0, arr);
                result[0] = arr;
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(DUMP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                // Fall back to the most recent successful dump if it's fresh
                // enough. Keeps find/toggle responsive while the main thread
                // is briefly blocked (OEM animations, cold activity start).
                JSONArray stale = lastGoodDump;
                long age = System.currentTimeMillis() - lastGoodDumpTs;
                if (stale != null && age < STALE_DUMP_FALLBACK_MS) return stale;
                return null;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
        JSONArray out = result[0];
        if (out != null && out.length() > 0) {
            lastGoodDump = out;
            lastGoodDumpTs = System.currentTimeMillis();
        }
        return out;
    }

    private void walkNode(AccessibilityNodeInfo n, int depth, JSONArray out) throws JSONException {
        if (n == null || out.length() >= MAX_DUMP_NODES) return;
        JSONObject obj = new JSONObject();
        obj.put("id", out.length());
        CharSequence text = n.getText();
        obj.put("text", text == null ? "" : text.toString());
        CharSequence desc = n.getContentDescription();
        obj.put("desc", desc == null ? "" : desc.toString());
        CharSequence cls = n.getClassName();
        obj.put("cls", cls == null ? "" : cls.toString());
        obj.put("clickable", n.isClickable());
        obj.put("scrollable", n.isScrollable());
        obj.put("checked", n.isChecked());
        obj.put("selected", n.isSelected());
        obj.put("focused", n.isFocused());
        obj.put("editable", n.isEditable());
        obj.put("enabled", n.isEnabled());
        CharSequence res = n.getViewIdResourceName();
        obj.put("resource", res == null ? "" : res.toString());
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        JSONArray bounds = new JSONArray();
        bounds.put(r.left); bounds.put(r.top); bounds.put(r.right); bounds.put(r.bottom);
        obj.put("bounds", bounds);
        out.put(obj);
        if (depth >= MAX_DUMP_DEPTH) return;
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            if (out.length() >= MAX_DUMP_NODES) return;
            AccessibilityNodeInfo child = n.getChild(i);
            if (child == null) continue;
            try {
                walkNode(child, depth + 1, out);
            } finally {
                // On API ≤ 32 every getChild() returns a node that must be
                // recycle()d or long sessions leak memory in the system_server
                // accessibility cache. Deprecated no-op on API 33+.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    /**
     * Substring search (case-insensitive) over dumped node text + desc. Returns
     * up to MAX_FIND_MATCHES matches, or null if the tree dump failed.
     */
    public JSONArray findNodes(String query) throws JSONException {
        long t0 = System.currentTimeMillis();
        JSONArray all = dumpNodes();
        if (all == null) return null;
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        JSONArray out = new JSONArray();
        String field = "";
        for (int i = 0; i < all.length() && out.length() < MAX_FIND_MATCHES; i++) {
            JSONObject n = all.optJSONObject(i);
            if (n == null) continue;
            if (matches(n, q)) {
                if (field.isEmpty()) field = matchField(n, q);
                out.put(n);
            }
        }
        logFindSafe(query, out.length() > 0, all.length(), field, t0);
        return out;
    }

    /**
     * Shared selector: returns the Nth matching node (0-based) when index >= 0,
     * or the "best" match (smallest clickable area, prefer clickable, else
     * first) when index is negative. Returns null when nothing matches.
     */
    private JSONObject findMatchByIndex(String query, int index) throws JSONException {
        JSONArray all = dumpNodes();
        if (all == null) return null;
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        if (index >= 0) {
            int seen = 0;
            for (int i = 0; i < all.length(); i++) {
                JSONObject n = all.optJSONObject(i);
                if (n != null && matches(n, q)) {
                    if (seen == index) return n;
                    seen++;
                }
            }
            return null;
        }
        JSONObject best = null;
        JSONObject first = null;
        long bestArea = Long.MAX_VALUE;
        boolean bestClickable = false;
        for (int i = 0; i < all.length(); i++) {
            JSONObject n = all.optJSONObject(i);
            if (n == null || !matches(n, q)) continue;
            if (first == null) first = n;
            JSONArray b = n.optJSONArray("bounds");
            if (b == null || b.length() < 4) continue;
            long area = (long) (b.optInt(2) - b.optInt(0)) * (long) (b.optInt(3) - b.optInt(1));
            if (area <= 0) continue;
            boolean clickable = n.optBoolean("clickable", false);
            boolean better;
            if (best == null) better = true;
            else if (clickable && !bestClickable) better = true;
            else if (clickable == bestClickable && area < bestArea) better = true;
            else better = false;
            if (better) { best = n; bestArea = area; bestClickable = clickable; }
        }
        return best != null ? best : first;
    }

    /**
     * Find the best matching node for the query and dispatch a tap on its
     * center. Returns a JSON response ready to send back to the client.
     */
    public JSONObject findAndTap(String query) throws JSONException {
        return findAndTap(query, -1);
    }

    public JSONObject findAndTap(String query, int index) throws JSONException {
        long t0 = System.currentTimeMillis();
        JSONObject resp = new JSONObject();
        JSONObject best = findMatchByIndex(query, index);
        if (best == null) {
            resp.put("ok", false);
            resp.put("error", index >= 0 ? "no match at index" : "no match");
            logFindSafe(query, false, 0, "", t0);
            return resp;
        }
        JSONArray b = best.optJSONArray("bounds");
        if (b == null || b.length() < 4) {
            resp.put("ok", false);
            resp.put("error", "no bounds");
            return resp;
        }
        int cx = (b.getInt(0) + b.getInt(2)) / 2;
        int cy = (b.getInt(1) + b.getInt(3)) / 2;
        boolean tapped = tap(cx, cy);
        JSONObject info = new JSONObject();
        info.put("text", best.optString("text", ""));
        info.put("desc", best.optString("desc", ""));
        info.put("bounds", b);
        info.put("cx", cx);
        info.put("cy", cy);
        if (index >= 0) info.put("index", index);
        resp.put("ok", tapped);
        resp.put("tapped", info);
        logFindSafe(query, tapped, 0, matchField(best, query == null ? "" : query.toLowerCase(Locale.ROOT)), t0);
        return resp;
    }

    /**
     * Find a node by query (best or Nth match) and long press its center.
     * durationMs is clamped by {@link #longPress(int, int, long)}.
     */
    public JSONObject findAndLongPress(String query, int index, long durationMs) throws JSONException {
        long t0 = System.currentTimeMillis();
        JSONObject resp = new JSONObject();
        JSONObject node = findMatchByIndex(query, index);
        if (node == null) {
            resp.put("ok", false);
            resp.put("error", index >= 0 ? "no match at index" : "no match");
            logFindSafe(query, false, 0, "", t0);
            return resp;
        }
        JSONArray b = node.optJSONArray("bounds");
        if (b == null || b.length() < 4) {
            resp.put("ok", false);
            resp.put("error", "no bounds");
            return resp;
        }
        int cx = (b.getInt(0) + b.getInt(2)) / 2;
        int cy = (b.getInt(1) + b.getInt(3)) / 2;
        boolean ok = longPress(cx, cy, durationMs);
        resp.put("ok", ok);
        JSONObject info = new JSONObject();
        info.put("text", node.optString("text", ""));
        info.put("desc", node.optString("desc", ""));
        info.put("bounds", b);
        info.put("cx", cx);
        info.put("cy", cy);
        if (index >= 0) info.put("index", index);
        resp.put("long_pressed", info);
        logFindSafe(query, ok, 0, matchField(node, query == null ? "" : query.toLowerCase(Locale.ROOT)), t0);
        return resp;
    }

    /**
     * Find the best matching node for the query and toggle it via
     * ACTION_CLICK, reporting checked state before and after so callers can
     * decide switch/checkbox/radio state without a screenshot.
     */
    public JSONObject toggle(String query) throws JSONException {
        JSONObject resp = new JSONObject();
        JSONObject best = findMatchByIndex(query, -1);
        if (best == null) {
            // Distinguish "dump failed" from "no match" so the caller knows
            // whether to retry or move on.
            JSONArray all = dumpNodes();
            if (all == null) { resp.put("ok", false); resp.put("error", "dump timeout"); return resp; }
            resp.put("ok", false); resp.put("error", "no matching node"); return resp;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) { resp.put("ok", false); resp.put("error", "no active window"); return resp; }
        int targetIndex = best.optInt("id", -1);
        final AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
        walkLiveNode(root, 0, targetIndex, 0, found);
        AccessibilityNodeInfo node = found[0];
        if (node == null) { resp.put("ok", false); resp.put("error", "node vanished"); return resp; }
        boolean wasChecked = node.isChecked();
        boolean checkable = node.isCheckable();
        if (!checkable && !node.isClickable()) {
            resp.put("ok", false); resp.put("error", "not checkable"); return resp;
        }
        boolean toggled = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        boolean nowChecked = node.isChecked();
        resp.put("ok", true);
        resp.put("query", query);
        resp.put("toggled", toggled);
        resp.put("was_checked", wasChecked);
        resp.put("now_checked", nowChecked);
        resp.put("text", best.optString("text", best.optString("desc", "")));
        return resp;
    }

    // Walk the live AccessibilityNodeInfo tree in the same pre-order as
    // dumpNodes so an "id" from the dump maps to a real node. Depth and node
    // caps mirror walkNode so indices stay aligned even in dense trees.
    //
    // CRITICAL: countSubtree must share the same flat-index cap that walkNode
    // applies (dump stops at MAX_DUMP_NODES total nodes, not per subtree). We
    // thread the current flat index through so countSubtree knows how many
    // slots remain and reports the subtree size the dump actually consumed.
    private void walkLiveNode(AccessibilityNodeInfo n, int index, int targetIndex,
                              int depth, AccessibilityNodeInfo[] out) {
        if (n == null || out[0] != null) return;
        if (index >= MAX_DUMP_NODES) return;
        if (index == targetIndex) { out[0] = n; return; }
        if (depth >= MAX_DUMP_DEPTH) return;
        int childIndex = index + 1;
        int cc = n.getChildCount();
        for (int i = 0; i < cc && out[0] == null; i++) {
            if (childIndex >= MAX_DUMP_NODES) return;
            AccessibilityNodeInfo child = n.getChild(i);
            if (child == null) continue;
            walkLiveNode(child, childIndex, targetIndex, depth + 1, out);
            if (out[0] != null) return;
            int subtree = countSubtreeBounded(child, depth + 1, childIndex + 1);
            childIndex += subtree + 1;
        }
    }

    /**
     * Count how many nodes the dump-order walker would consume for this
     * subtree, respecting both the depth cap AND the global {@link
     * #MAX_DUMP_NODES} flat-index cap (so the index returned matches what
     * {@link #walkNode} actually indexed into the dump).
     *
     * @param flatIndexStart the flat dump-index this subtree would start at.
     */
    private int countSubtreeBounded(AccessibilityNodeInfo n, int depth, int flatIndexStart) {
        if (n == null) return 0;
        if (depth >= MAX_DUMP_DEPTH) return 0;
        if (flatIndexStart >= MAX_DUMP_NODES) return 0;
        int total = 0;
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            if (flatIndexStart + total >= MAX_DUMP_NODES) return total;
            AccessibilityNodeInfo child = n.getChild(i);
            if (child == null) continue;
            total += 1;
            total += countSubtreeBounded(child, depth + 1, flatIndexStart + total);
            if (flatIndexStart + total >= MAX_DUMP_NODES) return total;
        }
        return total;
    }

    private static boolean matches(JSONObject node, String lowerQuery) {
        String text = node.optString("text", "").toLowerCase(Locale.ROOT);
        if (text.contains(lowerQuery)) return true;
        String desc = node.optString("desc", "").toLowerCase(Locale.ROOT);
        return desc.contains(lowerQuery);
    }

    /** Which field (text vs desc) satisfied the query, or "" if none. */
    private static String matchField(JSONObject node, String lowerQuery) {
        if (lowerQuery.isEmpty()) return "";
        String text = node.optString("text", "").toLowerCase(Locale.ROOT);
        if (text.contains(lowerQuery)) return "text";
        String desc = node.optString("desc", "").toLowerCase(Locale.ROOT);
        if (desc.contains(lowerQuery)) return "desc";
        return "";
    }

    /** Fire-and-forget find telemetry; never throws into the caller. */
    private void logFindSafe(String query, boolean success, int treeNodes, String field, long t0) {
        try {
            TelemetryStore.get(this).logFind(lastForegroundPackage, query, success,
                    treeNodes, field, System.currentTimeMillis() - t0);
        } catch (Throwable ignored) {
        }
    }

    /** Package name of the app in the active window, or "" if unknown. */
    public String getForegroundPackage() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return "";
            CharSequence pkg = root.getPackageName();
            return pkg == null ? "" : pkg.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    public String getForegroundActivity() {
        return lastForegroundActivity;
    }

    public String getForegroundTitle() {
        return lastForegroundTitle;
    }

    // Screenshot rate limit is ~1/sec on many OEM ROMs, but the callback usually
    // completes within a few hundred ms. 5s covers cold-start jank.
    private static final long SCREENSHOT_TIMEOUT_MS = 5000L;
    // Defaults tuned for vision-round-trip latency: ~50% resize, JPEG q60, and
    // a 1080px longest-edge cap keep frames small (~15–30KB) without hurting
    // text legibility. Callers can override each via opts on takeScreenshotToJson.
    private static final float DEFAULT_SCREENSHOT_SCALE = 0.5f;
    private static final int DEFAULT_JPEG_QUALITY = 60;
    private static final int DEFAULT_MAX_EDGE = 1080;

    // Shared executor for takeScreenshot callbacks. Previously we created a new
    // single-thread executor per call — each leaked a live thread forever.
    private static ExecutorService screenshotCallbackExec;
    private static synchronized ExecutorService screenshotCallbackExec() {
        if (screenshotCallbackExec == null) {
            screenshotCallbackExec = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hermes-shot-cb");
                t.setDaemon(true);
                return t;
            });
        }
        return screenshotCallbackExec;
    }

    /**
     * Capture the current screen using AccessibilityService.takeScreenshot (API 30+).
     * Saves a JPEG to the app cache dir and returns { ok, path, width, height,
     * orig_width, orig_height, bytes, base64 (optional) }.
     *
     * Options in {@code opts}:
     *   scale         (double, default 0.5)   — resize factor before compression
     *   quality       (int,    default 60)    — JPEG quality 1..100
     *   max_edge      (int,    default 1080)  — cap for the longest edge (0 = no cap)
     *   include_base64(boolean,default true)  — embed base64 JPEG in the response
     *   x, y, width, height (int, all-or-none, optional) — crop to this rectangle
     *       (original screen pixels) before resizing; out-of-bounds values ignored
     *
     * Pass {@code max_edge=0} (and typically {@code scale=1.0}) to bypass the
     * optimized-frame path and get a full-resolution capture.
     */
    public JSONObject takeScreenshotToJson(JSONObject opts) throws JSONException {
        JSONObject resp = new JSONObject();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            resp.put("ok", false);
            resp.put("error", "screenshot requires API 30+");
            return resp;
        }

        final float scale = clampScale((float) opts.optDouble("scale", DEFAULT_SCREENSHOT_SCALE));
        final int quality = Math.max(1, Math.min(100, opts.optInt("quality", DEFAULT_JPEG_QUALITY)));
        final int maxEdge = Math.max(0, opts.optInt("max_edge", DEFAULT_MAX_EDGE));
        final boolean includeBase64 = opts.optBoolean("include_base64", true);

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> bitmapRef = new AtomicReference<>();
        final AtomicInteger errRef = new AtomicInteger(0);
        final AtomicReference<String> errMsgRef = new AtomicReference<>("");

        try {
            takeScreenshot(Display.DEFAULT_DISPLAY,
                    screenshotCallbackExec(),
                    new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(ScreenshotResult result) {
                            HardwareBuffer hb = null;
                            Bitmap wrapped = null;
                            try {
                                hb = result.getHardwareBuffer();
                                ColorSpace cs = result.getColorSpace();
                                wrapped = Bitmap.wrapHardwareBuffer(hb, cs);
                                if (wrapped == null) {
                                    errMsgRef.set("wrapHardwareBuffer returned null");
                                    errRef.set(-2);
                                } else {
                                    // Copy to a software bitmap so we can compress.
                                    bitmapRef.set(wrapped.copy(Bitmap.Config.ARGB_8888, false));
                                }
                            } catch (Throwable t) {
                                errMsgRef.set(String.valueOf(t));
                                errRef.set(-2);
                            } finally {
                                if (wrapped != null) wrapped.recycle();
                                if (hb != null) hb.close();
                                latch.countDown();
                            }
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            errRef.set(errorCode);
                            errMsgRef.set("takeScreenshot error " + errorCode);
                            latch.countDown();
                        }
                    });
        } catch (Throwable t) {
            resp.put("ok", false);
            resp.put("error", "takeScreenshot threw: " + t);
            return resp;
        }

        try {
            if (!latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                resp.put("ok", false);
                resp.put("error", "screenshot timeout");
                return resp;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            resp.put("ok", false);
            resp.put("error", "interrupted");
            return resp;
        }

        Bitmap bmp = bitmapRef.get();
        if (bmp == null) {
            resp.put("ok", false);
            resp.put("error", errMsgRef.get().isEmpty() ? "no bitmap" : errMsgRef.get());
            return resp;
        }

        int fullW = bmp.getWidth();
        int fullH = bmp.getHeight();

        // Optional region crop: capture only a rectangle of the screen so an
        // agent can grab a small area (notification, verification code) at
        // higher effective resolution with a smaller payload.
        boolean cropped = false;
        int cropX = 0, cropY = 0, cropW = 0, cropH = 0;
        if (opts.has("x") && opts.has("y") && opts.has("width") && opts.has("height")) {
            cropX = opts.optInt("x", 0);
            cropY = opts.optInt("y", 0);
            cropW = opts.optInt("width", 0);
            cropH = opts.optInt("height", 0);
            if (cropW > 0 && cropH > 0
                    && cropX >= 0 && cropY >= 0
                    && cropX + cropW <= bmp.getWidth() && cropY + cropH <= bmp.getHeight()) {
                Bitmap croppedBmp = Bitmap.createBitmap(bmp, cropX, cropY, cropW, cropH);
                bmp.recycle();
                bmp = croppedBmp;
                cropped = true;
            }
        }

        int origW = bmp.getWidth();
        int origH = bmp.getHeight();

        int targetW = origW;
        int targetH = origH;
        if (scale > 0f && scale < 0.999f) {
            targetW = Math.max(1, Math.round(origW * scale));
            targetH = Math.max(1, Math.round(origH * scale));
        }
        if (maxEdge > 0) {
            int longest = Math.max(targetW, targetH);
            if (longest > maxEdge) {
                float cap = (float) maxEdge / (float) longest;
                targetW = Math.max(1, Math.round(targetW * cap));
                targetH = Math.max(1, Math.round(targetH * cap));
            }
        }

        Bitmap toEncode = bmp;
        if (targetW != origW || targetH != origH) {
            toEncode = Bitmap.createScaledBitmap(bmp, targetW, targetH, true);
        }

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
            toEncode.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            byte[] jpeg = baos.toByteArray();

            File dir = new File(getCacheDir(), "screenshots");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            // Keep the most recent N frames so an agent can fetch the previous
            // screenshot by `path` (diffing without re-capturing). Older ones
            // get deleted to cap cache growth.
            File[] existing = dir.listFiles();
            if (existing != null && existing.length > 0) {
                final int KEEP = 3;
                if (existing.length >= KEEP) {
                    java.util.Arrays.sort(existing, new java.util.Comparator<File>() {
                        @Override public int compare(File a, File b) {
                            return Long.compare(a.lastModified(), b.lastModified());
                        }
                    });
                    int remove = existing.length - (KEEP - 1);
                    for (int i = 0; i < remove; i++) {
                        //noinspection ResultOfMethodCallIgnored
                        existing[i].delete();
                    }
                }
            }
            File out = new File(dir, "screenshot-" + System.currentTimeMillis() + ".jpg");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(jpeg);
            }

            resp.put("ok", true);
            resp.put("path", out.getAbsolutePath());
            resp.put("width", toEncode.getWidth());
            resp.put("height", toEncode.getHeight());
            resp.put("orig_width", fullW);
            resp.put("orig_height", fullH);
            if (cropped) {
                JSONObject cropObj = new JSONObject();
                cropObj.put("x", cropX);
                cropObj.put("y", cropY);
                cropObj.put("width", cropW);
                cropObj.put("height", cropH);
                resp.put("crop", cropObj);
            }
            resp.put("format", "jpeg");
            resp.put("quality", quality);
            resp.put("scale", scale);
            resp.put("max_edge", maxEdge);
            resp.put("bytes", jpeg.length);
            // Short hash of the encoded JPEG so callers can diff two frames
            // without decoding them (or without receiving base64 at all).
            String hash = shortHash(jpeg);
            if (hash != null) resp.put("hash", hash);
            if (includeBase64) {
                resp.put("base64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
            }
        } catch (Exception e) {
            resp.put("ok", false);
            resp.put("error", "encode/save failed: " + e);
        } finally {
            if (toEncode != bmp) toEncode.recycle();
            bmp.recycle();
        }
        return resp;
    }

    private static float clampScale(float s) {
        if (Float.isNaN(s) || s <= 0f) return DEFAULT_SCREENSHOT_SCALE;
        if (s > 1f) return 1f;
        return s;
    }

    /**
     * Capture the current screen and return raw JPEG bytes, or null on failure.
     * Used by the streaming {@code watch} action to avoid the disk I/O and
     * metadata overhead of {@link #takeScreenshotToJson(JSONObject)}.
     */
    public byte[] captureScreenJpeg(float scale, int quality) {
        return captureScreenJpeg(scale, quality, DEFAULT_MAX_EDGE);
    }

    /** Variant that lets the caller cap the longest edge (0 = no cap).
     *  Used by watch/streaming callers that may want higher-res frames. */
    public byte[] captureScreenJpeg(float scale, int quality, int maxEdgeOverride) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        final float s = clampScale(scale);
        final int q = Math.max(1, Math.min(100, quality));
        final int maxEdge = Math.max(0, maxEdgeOverride);

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> bitmapRef = new AtomicReference<>();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY,
                    screenshotCallbackExec(),
                    new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(ScreenshotResult result) {
                            HardwareBuffer hb = null;
                            Bitmap wrapped = null;
                            try {
                                hb = result.getHardwareBuffer();
                                ColorSpace cs = result.getColorSpace();
                                wrapped = Bitmap.wrapHardwareBuffer(hb, cs);
                                if (wrapped != null) {
                                    bitmapRef.set(wrapped.copy(Bitmap.Config.ARGB_8888, false));
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                if (wrapped != null) wrapped.recycle();
                                if (hb != null) hb.close();
                                latch.countDown();
                            }
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            latch.countDown();
                        }
                    });
        } catch (Throwable t) {
            return null;
        }
        try {
            if (!latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
        Bitmap bmp = bitmapRef.get();
        if (bmp == null) return null;

        int origW = bmp.getWidth();
        int origH = bmp.getHeight();
        int targetW = origW;
        int targetH = origH;
        if (s > 0f && s < 0.999f) {
            targetW = Math.max(1, Math.round(origW * s));
            targetH = Math.max(1, Math.round(origH * s));
        }
        if (maxEdge > 0) {
            int longest = Math.max(targetW, targetH);
            if (longest > maxEdge) {
                float cap = (float) maxEdge / (float) longest;
                targetW = Math.max(1, Math.round(targetW * cap));
                targetH = Math.max(1, Math.round(targetH * cap));
            }
        }

        Bitmap toEncode = bmp;
        try {
            if (targetW != origW || targetH != origH) {
                toEncode = Bitmap.createScaledBitmap(bmp, targetW, targetH, true);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
            toEncode.compress(Bitmap.CompressFormat.JPEG, q, baos);
            return baos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (toEncode != bmp) toEncode.recycle();
            bmp.recycle();
        }
    }
}
