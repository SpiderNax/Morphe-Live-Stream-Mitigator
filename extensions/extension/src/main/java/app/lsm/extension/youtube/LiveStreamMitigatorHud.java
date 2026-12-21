package app.lsm.extension.youtube;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.Locale;

import app.lsm.extension.youtube.LiveStreamMitigatorSettings.HudVisibility;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.shared.PlayerType;
import app.morphe.extension.youtube.videoplayer.PlayerControlsVisibility;
import app.morphe.extension.youtube.videoplayer.PlayerControlsVisibility.ButtonVisibility;

/**
 * Lightweight, non-intrusive on-player HUD pill showing live latency, buffer health,
 * and effective playback speed.
 */
@SuppressWarnings("unused")
public final class LiveStreamMitigatorHud {

    private static final int COLOR_TEXT_NORMAL = Color.parseColor("#EEEEEE");
    private static final int COLOR_TEXT_CATCHING_UP = Color.parseColor("#FF8983");
    private static final int COLOR_BG_PILL = Color.parseColor("#A6000000");

    private static WeakReference<TextView> hudViewRef = new WeakReference<>(null);
    private static volatile boolean activeLiveHud = false;

    /**
     * Injection point. Attached to YouTube's inset_overlay_view_layout FrameLayout.
     */
    public static void initialize(ViewGroup overlayContainer) {
        try {
            if (overlayContainer == null) {
                return;
            }

            Context context = overlayContainer.getContext();
            TextView pill = new TextView(context);
            pill.setClickable(false);
            pill.setFocusable(false);
            pill.setSingleLine(true);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pill.setTextColor(COLOR_TEXT_NORMAL);

            int padH = dp(context, 8);
            int padV = dp(context, 3);
            pill.setPadding(padH, padV, padH, padV);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_BG_PILL);
            bg.setCornerRadius(dp(context, 10));
            pill.setBackground(bg);

            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START
            );
            params.setMargins(dp(context, 12), dp(context, 12), dp(context, 12), 0);
            pill.setLayoutParams(params);
            pill.setVisibility(View.GONE);

            overlayContainer.addView(pill);
            hudViewRef = new WeakReference<>(pill);

            PlayerControlsVisibility.follow(pill, LiveStreamMitigatorHud::resolveVisibility);
        } catch (Throwable ex) {
            Logger.printException(() -> "LiveStreamMitigatorHud.initialize failed", ex);
        }
    }

    static void update(float latencySec, float bufferSec, float speed, boolean catchingUp) {
        HudVisibility mode = LiveStreamMitigatorSettings.HUD_VISIBILITY.get();
        if (mode == HudVisibility.OFF) {
            activeLiveHud = false;
            return;
        }

        activeLiveHud = true;
        final String text = formatHudText(latencySec, bufferSec, speed);
        final int color = catchingUp ? COLOR_TEXT_CATCHING_UP : COLOR_TEXT_NORMAL;

        Utils.runOnMainThreadNowOrLater(() -> {
            TextView view = hudViewRef.get();
            if (view != null) {
                view.setText(text);
                view.setTextColor(color);
            }
        });
    }

    static void hide() {
        activeLiveHud = false;
        Utils.runOnMainThreadNowOrLater(() -> {
            TextView view = hudViewRef.get();
            if (view != null && view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
        });
    }

    private static ButtonVisibility resolveVisibility() {
        if (!activeLiveHud) {
            return ButtonVisibility.DISABLED;
        }
        PlayerType playerType = PlayerType.getCurrent();
        if (playerType == null || !playerType.isMaximizedOrFullscreen()) {
            return ButtonVisibility.DISABLED;
        }
        HudVisibility mode = LiveStreamMitigatorSettings.HUD_VISIBILITY.get();
        if (mode == HudVisibility.ALWAYS) {
            return ButtonVisibility.FORCE_SHOW;
        }
        if (mode == HudVisibility.WITH_PLAYER_CONTROLS) {
            return ButtonVisibility.ENABLED;
        }
        return ButtonVisibility.DISABLED;
    }

    private static String formatHudText(float latencySec, float bufferSec, float speed) {
        String latStr = latencySec >= 0f
                ? String.format(Locale.US, "%.1fs", latencySec)
                : "--";
        String bufStr = bufferSec >= 0f
                ? String.format(Locale.US, "%.1fs", bufferSec)
                : "--";
        String spdStr = String.format(Locale.US, "%.2fx", speed);
        return "LIVE " + latStr + " · BUF " + bufStr + " · " + spdStr;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private LiveStreamMitigatorHud() {
    }
}
