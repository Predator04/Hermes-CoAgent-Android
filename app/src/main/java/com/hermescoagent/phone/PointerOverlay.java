package com.hermescoagent.phone;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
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
 * Full-screen transparent overlay that draws a polished "glass" agent cursor at
 * the exact coordinates of the last tap/swipe so the owner can SEE where the
 * agent is. Per-agent color (echo=fox-orange, hermes=green, claude=blue,
 * human=amber) drives the fill, glow ring, and a matching name pill; a crisp
 * white-outlined vector arrow with a soft shadow sits on a colored glow, and a
 * ripple pulses on each tap. Touch passthrough via FLAG_NOT_TOUCHABLE.
 * {@link #hide()} tears it down when the control session ends. Silent no-op
 * without the overlay permission.
 */
public final class PointerOverlay extends View {

    private static final Object LOCK = new Object();
    private static PointerOverlay instance;

    private static final long IDLE_FADE_MS = 8000L;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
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
        outlinePaint.setStrokeJoin(Paint.Join.ROUND);
        outlinePaint.setStrokeCap(Paint.Cap.ROUND);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        ripplePaint.setStyle(Paint.Style.STROKE);
        ripplePaint.setStrokeCap(Paint.Cap.ROUND);
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setTextSize(dp(11));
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
                startRipple();
            } catch (Throwable ignored) {}
        });
    }

    private void startRipple() {
        // One-shot tap ripple: an expanding ring that fades out.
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
        final float u = dp(1);

        // ---- Colored glow behind the tip (soft radial halo) ----
        float glowR = dp(30);
        glowPaint.setShader(new RadialGradient(cx, cy, glowR,
                new int[] { withAlpha(agentColor, (int) (95 * a)), withAlpha(agentColor, 0) },
                new float[] { 0f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, glowR, glowPaint);

        // ---- Crisp vector arrow: glass fill, white outline, soft shadow ----
        Path arrow = arrowPath(cx, cy, u);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setShader(new LinearGradient(cx, cy - 4 * u, cx + 14 * u, cy + 20 * u,
                new int[] { lighten(agentColor, 0.25f), agentColor },
                null, Shader.TileMode.CLAMP));
        fillPaint.setAlpha((int) (230 * a));
        // soft drop shadow under the arrow
        fillPaint.setShadowLayer(dp(7), 0, dp(3), withAlpha(Color.BLACK, (int) (120 * a)));
        canvas.drawPath(arrow, fillPaint);
        fillPaint.clearShadowLayer();

        outlinePaint.setColor(Color.WHITE);
        outlinePaint.setAlpha((int) (245 * a));
        outlinePaint.setStrokeWidth(dp(1.6f));
        canvas.drawPath(arrow, outlinePaint);

        // ---- Thin persistent ring marking the exact tap point ----
        ringPaint.setColor(agentColor);
        ringPaint.setAlpha((int) (230 * a));
        ringPaint.setStrokeWidth(dp(2));
        canvas.drawCircle(cx, cy, dp(10), ringPaint);

        // ---- One-shot tap ripple (expanding + fading) ----
        if (ripple > 0f) {
            float rr = dp(8) + ripple * dp(16);
            ripplePaint.setColor(agentColor);
            ripplePaint.setAlpha((int) (200 * (1f - ripple) * a));
            ripplePaint.setStrokeWidth(dp(2.4f));
            canvas.drawCircle(cx, cy, rr, ripplePaint);
        }

        // ---- Name pill (agent-colored glass pill + white label) ----
        if (!agentName.isEmpty()) {
            float lx = cx + dp(20);
            float ly = cy + dp(6);
            float tw = textPaint.measureText(agentName);
            float ph = dp(18);
            float pw = tw + dp(16);
            float left = lx, top = ly - ph, right = lx + pw, bottom = ly + dp(4);

            pillPaint.setStyle(Paint.Style.FILL);
            pillPaint.setShader(new LinearGradient(left, top, left, bottom,
                    new int[] { lighten(agentColor, 0.18f), agentColor },
                    null, Shader.TileMode.CLAMP));
            pillPaint.setAlpha((int) (205 * a));
            pillPaint.setShadowLayer(dp(4), 0, dp(1.5f), withAlpha(Color.BLACK, (int) (90 * a)));
            canvas.drawRoundRect(left, top, right, bottom, dp(9), dp(9), pillPaint);
            pillPaint.clearShadowLayer();

            textPaint.setColor(Color.WHITE);
            textPaint.setAlpha((int) (255 * a));
            canvas.drawText(agentName, left + dp(8), ly - dp(5.5f), textPaint);
        }
    }

    /** Crisp mouse-pointer arrow with the tip at (tx, ty), rounded joins for a clean vector look. */
    private Path arrowPath(float tx, float ty, float u) {
        Path p = new Path();
        p.moveTo(tx, ty);                                  // tip
        p.lineTo(tx + 13.5f * u, ty + 10.5f * u);          // right outer edge
        p.lineTo(tx + 6.0f * u, ty + 9.0f * u);            // notch
        p.lineTo(tx + 6.0f * u, ty + 22f * u);             // tail down
        p.lineTo(tx + 3.4f * u, ty + 22f * u);             // tail left
        p.lineTo(tx + 3.4f * u, ty + 8.0f * u);            // tail up
        p.close();
        return p;
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(Math.max(0, Math.min(255, alpha)),
                Color.red(color), Color.green(color), Color.blue(color));
    }

    private static int lighten(int color, float factor) {
        int r = (int) (Color.red(color) + (255 - Color.red(color)) * factor);
        int g = (int) (Color.green(color) + (255 - Color.green(color)) * factor);
        int b = (int) (Color.blue(color) + (255 - Color.blue(color)) * factor);
        return Color.rgb(r, g, b);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
