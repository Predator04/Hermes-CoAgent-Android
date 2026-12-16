package com.hermescoagent.phone;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * Full-screen transparent overlay that shows a persistent agent cursor at the
 * exact coordinates of the last tap/swipe so the owner can always SEE where the
 * agent is. The cursor is colored per-agent (echo=fox-orange, hermes=green,
 * claude=blue, human=amber) with the agent's name beside it, glides smoothly
 * between touch points, and fades out after a few seconds of inactivity.
 * {@link #hide()} tears it down when the control session ends. Touch passthrough
 * via FLAG_NOT_TOUCHABLE. Silent no-op without the overlay permission.
 */
public final class PointerOverlay extends View {

    private static final Object LOCK = new Object();
    private static PointerOverlay instance;

    private static final long IDLE_FADE_MS = 8000L;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler main = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private float cx, cy;
    private String agentName = "";
    private int agentColor = Color.WHITE;
    private float pulse = 0.6f; // breathing ring, 0..1
    private float alphaScale = 1f;
    private boolean attached;
    private ValueAnimator pulseAnim;
    private ValueAnimator moveAnim;
    private ValueAnimator fadeAnim;
    private final Runnable fadeRunnable = this::fadeOut;

    private PointerOverlay(Context ctx) {
        super(ctx);
        setWillNotDraw(false);
        ringPaint.setStyle(Paint.Style.STROKE);
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setTextSize(dp(12));
        textPaint.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
    }

    /** Resolve the per-agent cursor color. Unknown agents get white. */
    public static int colorForAgent(String agent) {
        String a = agent == null ? "" : agent.trim().toLowerCase();
        switch (a) {
            case "echo":   return Color.rgb(255, 140, 26);   // fox orange
            case "hermes": return Color.rgb(46, 204, 113);   // green
            case "claude": return Color.rgb(59, 130, 246);   // blue
            case "human":  return Color.rgb(255, 191, 0);    // amber
            default:       return Color.WHITE;
        }
    }

    /** Capitalize the agent id for the label; unknown shows no label. */
    private static String displayName(String agent) {
        String a = agent == null ? "" : agent.trim().toLowerCase();
        switch (a) {
            case "echo":   return "Echo";
            case "hermes": return "Hermes";
            case "claude": return "Claude";
            case "human":  return "Human";
            default:       return "";
        }
    }

    /** Move the persistent cursor to (x, y). Attaches lazily on first use. */
    public static void show(Context ctx, int x, int y) {
        show(ctx, x, y, "unknown");
    }

    /** Move the persistent cursor to (x, y) for the given agent. */
    public static void show(Context ctx, int x, int y, String agent) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(app)) {
            return;
        }
        PointerOverlay inst;
        synchronized (LOCK) {
            if (instance == null) instance = new PointerOverlay(app);
            inst = instance;
        }
        inst.moveTo(app, x, y, agent);
    }

    /** Remove the cursor overlay entirely (control session ended). */
    public static void hide() {
        PointerOverlay inst;
        synchronized (LOCK) { inst = instance; }
        if (inst != null) inst.detach();
    }

    private void moveTo(Context app, int x, int y, String agent) {
        main.post(() -> {
            try {
                attachIfNeeded(app);
                agentName = displayName(agent);
                agentColor = colorForAgent(agent);
                alphaScale = 1f;
                cancelFade();
                main.removeCallbacks(fadeRunnable);
                main.postDelayed(fadeRunnable, IDLE_FADE_MS);
                final float fromX = cx, fromY = cy;
                final float toX = x, toY = y;
                if (moveAnim != null) { try { moveAnim.cancel(); } catch (Throwable ignored) {} }
                moveAnim = ValueAnimator.ofFloat(0f, 1f);
                moveAnim.setDuration(140);
                moveAnim.addUpdateListener(a -> {
                    float t = (float) a.getAnimatedValue();
                    float ease = t * t * (3f - 2f * t); // smoothstep
                    cx = fromX + (toX - fromX) * ease;
                    cy = fromY + (toY - fromY) * ease;
                    invalidate();
                });
                moveAnim.start();
                startPulse();
            } catch (Throwable ignored) {}
        });
    }

    private void attachIfNeeded(Context app) {
        synchronized (LOCK) {
            if (attached) return;
            wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;
            int type = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            try {
                wm.addView(this, lp);
                attached = true;
            } catch (Throwable ignored) {
                attached = false;
            }
        }
    }

    private void detach() {
        main.post(() -> {
            stopPulse();
            cancelFade();
            main.removeCallbacks(fadeRunnable);
            synchronized (LOCK) {
                if (attached && wm != null) {
                    try { wm.removeView(this); } catch (Throwable ignored) {}
                }
                attached = false;
                if (instance == this) instance = null;
            }
        });
    }

    private void cancelFade() {
        if (fadeAnim != null) {
            try { fadeAnim.cancel(); } catch (Throwable ignored) {}
            fadeAnim = null;
        }
    }

    private void fadeOut() {
        main.post(() -> {
            if (!attached) return;
            cancelFade();
            fadeAnim = ValueAnimator.ofFloat(alphaScale, 0f);
            fadeAnim.setDuration(350);
            fadeAnim.addUpdateListener(a -> { alphaScale = (float) a.getAnimatedValue(); invalidate(); });
            fadeAnim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    detach();
                }
            });
            fadeAnim.start();
        });
    }

    private void startPulse() {
        if (pulseAnim != null) return;
        try {
            pulseAnim = ValueAnimator.ofFloat(0.35f, 1f);
            pulseAnim.setDuration(700);
            pulseAnim.setRepeatCount(ValueAnimator.INFINITE);
            pulseAnim.setRepeatMode(ValueAnimator.REVERSE);
            pulseAnim.addUpdateListener(a -> { pulse = (float) a.getAnimatedValue(); invalidate(); });
            pulseAnim.start();
        } catch (Throwable ignored) {}
    }

    private void stopPulse() {
        if (pulseAnim != null) {
            try { pulseAnim.cancel(); } catch (Throwable ignored) {}
            pulseAnim = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!attached) return;
        float a = alphaScale;
        int alpha = (int) (255 * a);

        // Mouse-pointer arrow (agent-colored fill, dark outline) with tip at (cx, cy).
        Path arrow = new Path();
        float u = dp(1);
        arrow.moveTo(cx, cy);                                   // tip
        arrow.lineTo(cx + 14 * u, cy + 10 * u);                 // right edge
        arrow.lineTo(cx + 6 * u, cy + 9 * u);                   // notch
        arrow.lineTo(cx + 6 * u, cy + 22 * u);                  // tail down
        arrow.lineTo(cx + 3.5f * u, cy + 22 * u);               // tail left
        arrow.lineTo(cx + 3.5f * u, cy + 8 * u);                // tail up
        arrow.close();

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(agentColor);
        fillPaint.setAlpha(Math.min(255, (int) (240 * a)));
        canvas.drawPath(arrow, fillPaint);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(Color.BLACK);
        ringPaint.setAlpha(Math.min(255, (int) (210 * a)));
        ringPaint.setStrokeWidth(dp(2));
        canvas.drawPath(arrow, ringPaint);

        // Breathing ring around the tip marks the exact tap point.
        float r = dp(14) + dp(8) * pulse;
        ringPaint.setColor(agentColor);
        ringPaint.setAlpha(Math.min(255, (int) (210 * pulse * a)));
        ringPaint.setStrokeWidth(dp(3));
        canvas.drawCircle(cx, cy, r, ringPaint);

        // Agent name label beside the cursor.
        if (!agentName.isEmpty()) {
            float lx = cx + dp(22);
            float ly = cy + dp(4);
            textPaint.setColor(agentColor);
            textPaint.setAlpha(Math.min(255, (int) (255 * a)));
            // dark backing for readability
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(Color.argb((int) (160 * a), 0, 0, 0));
            float w = textPaint.measureText(agentName);
            float h = textPaint.getTextSize();
            canvas.drawRoundRect(lx - dp(4), ly - h - dp(2), lx + w + dp(4), ly + dp(4),
                    dp(6), dp(6), bg);
            canvas.drawText(agentName, lx, ly, textPaint);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
