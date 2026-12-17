package com.hermescoagent.phone;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * Full-screen transparent overlay that draws a minimal "dot + ring" agent cursor
 * at the exact tap point: a filled agent-colored dot with a crisp white outline,
 * a subtle ring, a soft glow, and a polished glass name pill showing which agent
 * is controlling the phone (echo=fox-orange, hermes=green, claude=blue,
 * human=amber). A ripple pulses on each tap, and the cursor glides smoothly
 * between touch points. {@link #hide()} tears it down when the session ends.
 * Touch passthrough via FLAG_NOT_TOUCHABLE; silent no-op without the overlay
 * permission.
 */
public final class PointerOverlay extends View {

    private static final Object LOCK = new Object();
    private static PointerOverlay instance;

    private static final long IDLE_FADE_MS = 8000L;

    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillShinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler main = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private float cx, cy;
    private String agentName = "";
    private int agentColor = Color.WHITE;
    private float ripple = 0f;      // 0..1, one-shot tap ripple
    private float alphaScale = 1f;
    private boolean attached;
    private ValueAnimator moveAnim;
    private ValueAnimator fadeAnim;
    private ValueAnimator rippleAnim;
    private final Runnable fadeRunnable = this::fadeOut;

    private PointerOverlay(Context ctx) {
        super(ctx);
        setWillNotDraw(false);
        outlinePaint.setStyle(Paint.Style.STROKE);
        outlinePaint.setStrokeCap(Paint.Cap.ROUND);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        ripplePaint.setStyle(Paint.Style.STROKE);
        ripplePaint.setStrokeCap(Paint.Cap.ROUND);
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setTextSize(dp(12));
        textPaint.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        textPaint.setTextAlign(Paint.Align.LEFT);
    }

    /** Resolve the per-agent cursor color. Unknown agents get white. */
    public static int colorForAgent(String agent) {
        String a = agent == null ? "" : agent.trim().toLowerCase();
        switch (a) {
            case "echo":   return Color.rgb(255, 140, 26);   // fox orange
            case "hermes": return Color.rgb(46, 204, 113);   // green
            case "claude": return Color.rgb(59, 130, 246);   // blue
            case "human":  return Color.rgb(255, 191, 0);    // amber
            case "glm":    return Color.rgb(139, 92, 246);   // violet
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
            case "glm":    return "GLM";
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
                startRipple();
            } catch (Throwable ignored) {}
        });
    }

    private void startRipple() {
        ripple = 0f;
        if (rippleAnim != null) { try { rippleAnim.cancel(); } catch (Throwable ignored) {} }
        rippleAnim = ValueAnimator.ofFloat(0f, 1f);
        rippleAnim.setDuration(360);
        rippleAnim.addUpdateListener(a -> { ripple = (float) a.getAnimatedValue(); invalidate(); });
        rippleAnim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) { ripple = 0f; invalidate(); }
        });
        rippleAnim.start();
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
            cancelFade();
            if (rippleAnim != null) { try { rippleAnim.cancel(); } catch (Throwable ignored) {} }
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

    @Override
    protected void onDraw(Canvas canvas) {
        if (!attached) return;
        final float a = alphaScale;

        // ---- Soft radial glow behind the dot ----
        float glowR = dp(34);
        glowPaint.setShader(new RadialGradient(cx, cy, glowR,
                new int[] { withAlpha(agentColor, (int) (70 * a)), withAlpha(agentColor, 0) },
                new float[] { 0f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, glowR, glowPaint);

        // ---- Subtle ring (not dominating) ----
        ringPaint.setColor(agentColor);
        ringPaint.setAlpha((int) (150 * a));
        ringPaint.setStrokeWidth(dp(1.6f));
        canvas.drawCircle(cx, cy, dp(22), ringPaint);

        // ---- Filled dot at the exact tap point: crisp white outline + soft shadow ----
        float dotR = dp(8.5f);
        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setShader(null);
        dotPaint.setColor(agentColor);
        dotPaint.setAlpha((int) (255 * a));
        dotPaint.setShadowLayer(dp(6), 0, dp(2.5f), withAlpha(Color.BLACK, (int) (130 * a)));
        canvas.drawCircle(cx, cy, dotR, dotPaint);
        dotPaint.clearShadowLayer();

        outlinePaint.setColor(Color.WHITE);
        outlinePaint.setAlpha((int) (250 * a));
        outlinePaint.setStrokeWidth(dp(2f));
        canvas.drawCircle(cx, cy, dotR, outlinePaint);

        // ---- One-shot tap ripple (expanding + fading) ----
        if (ripple > 0f) {
            float rr = dp(12) + ripple * dp(18);
            ripplePaint.setColor(agentColor);
            ripplePaint.setAlpha((int) (190 * (1f - ripple) * a));
            ripplePaint.setStrokeWidth(dp(2.2f));
            canvas.drawCircle(cx, cy, rr, ripplePaint);
        }

        // ---- Polished glass name pill, vertically centered on the dot ----
        if (!agentName.isEmpty()) {
            float ph = dp(22);                    // pill height
            float pad = dp(14);                   // balanced horizontal padding
            float tw = textPaint.measureText(agentName);
            float th = textPaint.getTextSize();
            float pw = tw + pad * 2;              // pill width (never clips the text)
            float left = cx + dp(40);             // to the right of the ring
            float top = cy - ph / 2f;             // vertically centered on the dot
            float right = left + pw;
            float bottom = top + ph;
            float corner = ph / 2f;               // fully rounded pill

            // drop shadow
            pillPaint.setStyle(Paint.Style.FILL);
            pillPaint.setShader(null);
            pillPaint.setColor(withAlpha(Color.BLACK, (int) (110 * a)));
            pillPaint.setShadowLayer(dp(5), 0, dp(2), withAlpha(Color.BLACK, (int) (110 * a)));
            canvas.drawRoundRect(left, top, right, bottom, corner, corner, pillPaint);
            pillPaint.clearShadowLayer();

            // glass body (agent color, translucent)
            pillPaint.setColor(withAlpha(agentColor, (int) (210 * a)));
            canvas.drawRoundRect(left, top, right, bottom, corner, corner, pillPaint);

            // glass sheen: subtle top-half highlight
            pillShinePaint.setStyle(Paint.Style.FILL);
            pillShinePaint.setShader(new LinearGradient(left, top, left, bottom,
                    new int[] { withAlpha(Color.WHITE, (int) (60 * a)), withAlpha(Color.WHITE, 0) },
                    null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(left, top, right, bottom, corner, corner, pillShinePaint);

            // white label, vertically centered
            textPaint.setColor(Color.WHITE);
            textPaint.setAlpha((int) (255 * a));
            float baseline = top + ph / 2f + (th - dp(4)) / 2f;
            canvas.drawText(agentName, left + pad, baseline, textPaint);
        }
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(Math.max(0, Math.min(255, alpha)),
                Color.red(color), Color.green(color), Color.blue(color));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
