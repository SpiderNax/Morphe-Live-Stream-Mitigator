package app.lsm.extension.youtube;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.Locale;

import app.lsm.extension.youtube.LiveStreamMitigatorSettings.HudVisibility;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.shared.PlayerType;
import app.morphe.extension.youtube.videoplayer.PlayerControlsVisibility;
import app.morphe.extension.youtube.videoplayer.PlayerControlsVisibility.ButtonVisibility;

/**
 * Lightweight, non-intrusive on-player HUD pill showing live latency, buffer health,
 * and effective playback speed, positioned directly next to YouTube's Live badge.
 */
@SuppressWarnings("unused")
public final class LiveStreamMitigatorHud {

    private static final int COLOR_TEXT_NORMAL = Color.parseColor("#EEEEEE");
    private static final int COLOR_TEXT_CATCHING_UP = Color.parseColor("#FF8983");
    private static final int COLOR_BG_PILL = Color.parseColor("#99000000");

    /**
     * Minimum interval between fallback view-tree searches when time_bar_live_label is absent.
     */
    private static final long BADGE_SEARCH_COOLDOWN_MS = 3000L;

    private static WeakReference<ViewGroup> overlayContainerRef = new WeakReference<>(null);
    private static WeakReference<TextView> hudViewRef = new WeakReference<>(null);
    private static WeakReference<View> liveBadgeRef = new WeakReference<>(null);
    private static volatile boolean activeLiveHud = false;
    private static int cachedLiveLabelId = 0;
    private static long lastBadgeSearchElapsedMs = 0L;

    private static final int[] overlayLoc = new int[2];
    private static final int[] badgeLoc = new int[2];

    /**
     * Only fires when the player overlay itself changes size (e.g., portrait <-> fullscreen),
     * not on unrelated window layouts such as live chat messages.
     */
    private static final View.OnLayoutChangeListener overlayResizeListener =
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                if (!activeLiveHud) {
                    return;
                }
                if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                    v.post(LiveStreamMitigatorHud::repositionNextToLiveBadge);
                }
            };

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
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pill.setTextColor(COLOR_TEXT_NORMAL);

            int padH = dp(context, 8);
            int padV = dp(context, 4);
            pill.setPadding(padH, padV, padH, padV);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_BG_PILL);
            bg.setCornerRadius(dp(context, 999));
            pill.setBackground(bg);

            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START
            );
            pill.setLayoutParams(params);
            // Initial fallback position before time_bar_live_label lays out.
            pill.setTranslationX(dp(context, 12));
            pill.setTranslationY(dp(context, 12));
            pill.setVisibility(View.GONE);

            overlayContainer.addView(pill);
            overlayContainerRef = new WeakReference<>(overlayContainer);
            hudViewRef = new WeakReference<>(pill);
            liveBadgeRef = new WeakReference<>(null);
            lastBadgeSearchElapsedMs = 0L;

            overlayContainer.removeOnLayoutChangeListener(overlayResizeListener);
            overlayContainer.addOnLayoutChangeListener(overlayResizeListener);

            PlayerControlsVisibility.follow(pill, LiveStreamMitigatorHud::resolveVisibility);
        } catch (Throwable ex) {
            Logger.printException(() -> "LiveStreamMitigatorHud.initialize failed", ex);
        }
    }

    static void update(float latencySec, float bufferSec, float speed, boolean catchingUp) {
        HudVisibility mode = LiveStreamMitigatorSettings.HUD_VISIBILITY.get();
        if (mode == HudVisibility.OFF || VideoInformation.isShortsPlayerInFront()) {
            activeLiveHud = false;
            return;
        }

        activeLiveHud = true;
        final String text = formatHudText(latencySec, bufferSec, speed);
        final int color = catchingUp ? COLOR_TEXT_CATCHING_UP : COLOR_TEXT_NORMAL;

        Utils.runOnMainThreadNowOrLater(() -> {
            TextView view = hudViewRef.get();
            if (view != null) {
                if (!text.equals(view.getText().toString())) {
                    view.setText(text);
                }
                if (view.getCurrentTextColor() != color) {
                    view.setTextColor(color);
                }
                repositionNextToLiveBadge();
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

    private static void repositionNextToLiveBadge() {
        try {
            if (!activeLiveHud) {
                return;
            }
            ViewGroup overlay = overlayContainerRef.get();
            TextView pill = hudViewRef.get();
            if (overlay == null || pill == null || !overlay.isAttachedToWindow()) {
                return;
            }

            View liveBadge = findLiveBadge(overlay);
            if (liveBadge == null || !liveBadge.isAttachedToWindow()
                    || liveBadge.getWidth() <= 0 || liveBadge.getHeight() <= 0) {
                return;
            }

            // Skip updating while the live badge is hidden/off-screen (e.g. controls hidden
            // in ALWAYS mode) so the pill stays anchored at the last valid badge coordinates.
            if (liveBadge.getVisibility() != View.VISIBLE) {
                return;
            }

            overlay.getLocationInWindow(overlayLoc);
            liveBadge.getLocationInWindow(badgeLoc);

            int badgeLeft = badgeLoc[0] - overlayLoc[0];
            int badgeTop = badgeLoc[1] - overlayLoc[1];
            int badgeWidth = liveBadge.getWidth();
            int badgeHeight = liveBadge.getHeight();

            // Ignore bogus zeroed coordinates when the badge has not been positioned yet.
            if (badgeLeft == 0 && badgeTop == 0) {
                return;
            }

            int pillWidth = pill.getWidth();
            int pillHeight = pill.getHeight() > 0 ? pill.getHeight() : badgeHeight;
            int gap = dp(overlay.getContext(), 6);

            boolean isRtl = overlay.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            float targetX = isRtl
                    ? (badgeLeft - pillWidth - gap)
                    : (badgeLeft + badgeWidth + gap);
            float targetY = badgeTop + (badgeHeight - pillHeight) / 2.0f;

            // Clamp inside overlay bounds so the pill never clips off-screen.
            int overlayWidth = overlay.getWidth();
            int overlayHeight = overlay.getHeight();
            int edgeMargin = dp(overlay.getContext(), 4);
            if (overlayWidth > 0 && pillWidth > 0) {
                float maxX = Math.max(edgeMargin, overlayWidth - pillWidth - edgeMargin);
                targetX = Math.min(Math.max(edgeMargin, targetX), maxX);
            }
            if (overlayHeight > 0 && pillHeight > 0) {
                float maxY = Math.max(edgeMargin, overlayHeight - pillHeight - edgeMargin);
                targetY = Math.min(Math.max(edgeMargin, targetY), maxY);
            }

            if (Math.abs(pill.getTranslationX() - targetX) > 0.5f) {
                pill.setTranslationX(targetX);
            }
            if (Math.abs(pill.getTranslationY() - targetY) > 0.5f) {
                pill.setTranslationY(targetY);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "repositionNextToLiveBadge failed", ex);
        }
    }

    private static View findLiveBadge(ViewGroup overlay) {
        View cached = liveBadgeRef.get();
        if (cached != null && cached.isAttachedToWindow()) {
            return cached;
        }

        long now = SystemClock.elapsedRealtime();
        if (now - lastBadgeSearchElapsedMs < BADGE_SEARCH_COOLDOWN_MS) {
            return null;
        }
        lastBadgeSearchElapsedMs = now;

        Context context = overlay.getContext();
        if (cachedLiveLabelId == 0) {
            cachedLiveLabelId = context.getResources().getIdentifier(
                    "time_bar_live_label", "id", context.getPackageName());
        }
        if (cachedLiveLabelId == 0) {
            return null;
        }

        // Search inside overlay first, then walk up parent player containers.
        View found = overlay.findViewById(cachedLiveLabelId);
        if (found == null) {
            ViewParent parent = overlay.getParent();
            int depth = 0;
            while (parent instanceof View && depth < 6) {
                found = ((View) parent).findViewById(cachedLiveLabelId);
                if (found != null) {
                    break;
                }
                parent = parent.getParent();
                depth++;
            }
        }
        if (found == null) {
            View root = overlay.getRootView();
            if (root != null) {
                found = root.findViewById(cachedLiveLabelId);
            }
        }

        if (found != null) {
            liveBadgeRef = new WeakReference<>(found);
        }
        return found;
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
        return latStr + " · BUF " + bufStr + " · " + spdStr;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private LiveStreamMitigatorHud() {
    }
}
