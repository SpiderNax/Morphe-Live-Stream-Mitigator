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
 * Lightweight, non-intrusive on-player HUD pill showing:
 * - On live streams: optional resolution/codec + live latency, buffer health, and playback speed,
 *   positioned directly next to YouTube's Live badge.
 * - On normal videos: optional resolution/codec (e.g. "720p60 VP9"),
 *   positioned directly next to YouTube's time indicator.
 * <p>
 * Stays hidden until a valid anchor position is computed so it never flashes at top-left.
 */
@SuppressWarnings("unused")
public final class LiveStreamMitigatorHud {

    private static final int COLOR_TEXT_NORMAL = Color.parseColor("#EEEEEE");
    private static final int COLOR_TEXT_CATCHING_UP = Color.parseColor("#FF8983");
    private static final int COLOR_BG_PILL = Color.parseColor("#99000000");

    /**
     * Minimum interval between fallback view-tree searches when anchor view is absent.
     */
    private static final long ANCHOR_SEARCH_COOLDOWN_MS = 2000L;

    private static final String[] LIVE_ANCHOR_IDS = {
            "time_bar_live_label",
            "time_bar_total_time",
            "time_bar_current_time"
    };

    private static final String[] VOD_ANCHOR_IDS = {
            "time_bar_total_time",
            "time_bar_current_time",
            "time_bar_time_view"
    };

    private static WeakReference<ViewGroup> overlayContainerRef = new WeakReference<>(null);
    private static WeakReference<TextView> hudViewRef = new WeakReference<>(null);
    private static WeakReference<View> anchorViewRef = new WeakReference<>(null);
    private static volatile boolean activeHud = false;
    private static volatile boolean currentHudIsLive = false;
    private static volatile boolean hasValidAnchor = false;
    private static long lastAnchorSearchElapsedMs = 0L;

    private static final int[] overlayLoc = new int[2];
    private static final int[] anchorLoc = new int[2];

    /**
     * Fires when the player overlay changes size (e.g., portrait <-> fullscreen) or while
     * waiting for the first valid anchor position so the pill appears directly in place.
     */
    private static final View.OnLayoutChangeListener overlayLayoutListener =
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                if (!activeHud) {
                    return;
                }
                boolean resized = (right - left) != (oldRight - oldLeft)
                        || (bottom - top) != (oldBottom - oldTop);
                if (resized || !hasValidAnchor) {
                    v.post(LiveStreamMitigatorHud::repositionNextToAnchor);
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
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pill.setTextColor(COLOR_TEXT_NORMAL);

            int padH = dp(context, 7);
            int padV = dp(context, 3);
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
            pill.setVisibility(View.GONE);

            overlayContainer.addView(pill);
            overlayContainerRef = new WeakReference<>(overlayContainer);
            hudViewRef = new WeakReference<>(pill);
            anchorViewRef = new WeakReference<>(null);
            hasValidAnchor = false;
            lastAnchorSearchElapsedMs = 0L;

            overlayContainer.removeOnLayoutChangeListener(overlayLayoutListener);
            overlayContainer.addOnLayoutChangeListener(overlayLayoutListener);

            PlayerControlsVisibility.follow(pill, LiveStreamMitigatorHud::resolveVisibility);
        } catch (Throwable ex) {
            Logger.printException(() -> "LiveStreamMitigatorHud.initialize failed", ex);
        }
    }

    static void updateLive(
            String formatLabel,
            float latencySec,
            float bufferSec,
            float speed,
            boolean catchingUp
    ) {
        HudVisibility mode = LiveStreamMitigatorSettings.HUD_VISIBILITY.get();
        if (mode == HudVisibility.OFF || VideoInformation.isShortsPlayerInFront()) {
            hide();
            return;
        }

        if (!currentHudIsLive) {
            currentHudIsLive = true;
            anchorViewRef = new WeakReference<>(null);
            hasValidAnchor = false;
            lastAnchorSearchElapsedMs = 0L;
        }

        activeHud = true;
        final String text = formatLiveHudText(formatLabel, latencySec, bufferSec, speed);
        final int color = catchingUp ? COLOR_TEXT_CATCHING_UP : COLOR_TEXT_NORMAL;
        applyHudUpdate(text, color);
    }

    static void updateVodFormat(String formatLabel) {
        HudVisibility mode = LiveStreamMitigatorSettings.HUD_VISIBILITY.get();
        if (mode == HudVisibility.OFF
                || formatLabel == null
                || formatLabel.isEmpty()
                || VideoInformation.isShortsPlayerInFront()) {
            hide();
            return;
        }

        if (currentHudIsLive) {
            currentHudIsLive = false;
            anchorViewRef = new WeakReference<>(null);
            hasValidAnchor = false;
            lastAnchorSearchElapsedMs = 0L;
        }

        activeHud = true;
        applyHudUpdate(formatLabel, COLOR_TEXT_NORMAL);
    }

    private static void applyHudUpdate(String text, int color) {
        Utils.runOnMainThreadNowOrLater(() -> {
            TextView view = hudViewRef.get();
            if (view != null) {
                if (!text.equals(view.getText().toString())) {
                    view.setText(text);
                }
                if (view.getCurrentTextColor() != color) {
                    view.setTextColor(color);
                }
                repositionNextToAnchor();
            }
        });
    }

    static void hide() {
        activeHud = false;
        hasValidAnchor = false;
        anchorViewRef = new WeakReference<>(null);
        lastAnchorSearchElapsedMs = 0L;
        Utils.runOnMainThreadNowOrLater(() -> {
            TextView view = hudViewRef.get();
            if (view != null && view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
        });
    }

    private static void repositionNextToAnchor() {
        try {
            if (!activeHud) {
                return;
            }
            ViewGroup overlay = overlayContainerRef.get();
            TextView pill = hudViewRef.get();
            if (overlay == null || pill == null || !overlay.isAttachedToWindow()) {
                return;
            }

            View anchor = findAnchorView(overlay, currentHudIsLive);
            if (anchor == null || !anchor.isAttachedToWindow()
                    || anchor.getWidth() <= 0 || anchor.getHeight() <= 0) {
                return;
            }

            // Skip updating while the anchor is hidden/off-screen (e.g. controls hidden
            // in ALWAYS mode) so the pill stays anchored at the last valid coordinates.
            if (anchor.getVisibility() != View.VISIBLE) {
                return;
            }

            // YouTube wraps time_bar_live_label / time_bar_total_time inside a rounded pill
            // container whose visual edge extends past the inner TextView bounds. Expand to that
            // compact wrapper when present so our pill never overlaps the rounded edge.
            View visualAnchor = resolveVisualPillBounds(anchor, overlay.getContext());

            overlay.getLocationInWindow(overlayLoc);
            visualAnchor.getLocationInWindow(anchorLoc);

            int anchorLeft = anchorLoc[0] - overlayLoc[0];
            int anchorTop = anchorLoc[1] - overlayLoc[1];
            int anchorWidth = visualAnchor.getWidth();
            int anchorHeight = visualAnchor.getHeight();

            // Ignore bogus zeroed coordinates when the anchor has not been positioned yet.
            if (anchorLeft == 0 && anchorTop == 0) {
                return;
            }

            int pillWidth = pill.getWidth();
            int pillHeight = pill.getHeight();
            if (pillWidth <= 0 || pillHeight <= 0) {
                int spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
                pill.measure(spec, spec);
                pillWidth = pill.getMeasuredWidth();
                pillHeight = pill.getMeasuredHeight() > 0 ? pill.getMeasuredHeight() : anchorHeight;
            }

            // Use a larger gap when falling back to inner TextView bounds so it clears the pill edge.
            int gap = (visualAnchor != anchor)
                    ? dp(overlay.getContext(), 10)
                    : dp(overlay.getContext(), 16);
            boolean isRtl = overlay.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            float targetX = isRtl
                    ? (anchorLeft - pillWidth - gap)
                    : (anchorLeft + anchorWidth + gap);
            float targetY = anchorTop + (anchorHeight - pillHeight) / 2.0f;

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

            if (!hasValidAnchor) {
                hasValidAnchor = true;
                ButtonVisibility visibility = resolveVisibility();
                if (visibility != ButtonVisibility.DISABLED && pill.getVisibility() != View.VISIBLE) {
                    pill.setVisibility(View.VISIBLE);
                }
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "repositionNextToAnchor failed", ex);
        }
    }

    private static View findAnchorView(ViewGroup overlay, boolean isLive) {
        View cached = anchorViewRef.get();
        if (cached != null && cached.isAttachedToWindow() && cached.getVisibility() == View.VISIBLE) {
            return cached;
        }

        long now = SystemClock.elapsedRealtime();
        if (now - lastAnchorSearchElapsedMs < ANCHOR_SEARCH_COOLDOWN_MS) {
            return cached != null && cached.isAttachedToWindow() ? cached : null;
        }
        lastAnchorSearchElapsedMs = now;

        Context context = overlay.getContext();
        String[] candidateNames = isLive ? LIVE_ANCHOR_IDS : VOD_ANCHOR_IDS;
        View firstAttached = null;

        for (String name : candidateNames) {
            int resId = context.getResources().getIdentifier(name, "id", context.getPackageName());
            if (resId == 0) {
                continue;
            }
            View found = findViewInHierarchy(overlay, resId);
            if (found != null && found.isAttachedToWindow()) {
                if (found.getVisibility() == View.VISIBLE && found.getWidth() > 0) {
                    anchorViewRef = new WeakReference<>(found);
                    return found;
                }
                if (firstAttached == null) {
                    firstAttached = found;
                }
            }
        }

        if (firstAttached != null) {
            anchorViewRef = new WeakReference<>(firstAttached);
        }
        return firstAttached;
    }

    private static View findViewInHierarchy(ViewGroup overlay, int resId) {
        View found = overlay.findViewById(resId);
        if (found != null) {
            return found;
        }
        ViewParent parent = overlay.getParent();
        int depth = 0;
        while (parent instanceof View && depth < 6) {
            found = ((View) parent).findViewById(resId);
            if (found != null) {
                return found;
            }
            parent = parent.getParent();
            depth++;
        }
        View root = overlay.getRootView();
        return root != null ? root.findViewById(resId) : null;
    }

    /**
     * Walks up at most 2 levels from the anchor TextView to find YouTube's compact rounded pill
     * container (if present) so we position after its visible background edge rather than inside it.
     */
    private static View resolveVisualPillBounds(View anchor, Context context) {
        int maxExtraWidth = dp(context, 48);
        int maxExtraHeight = dp(context, 24);
        View best = anchor;
        ViewParent parent = anchor.getParent();
        int depth = 0;
        while (parent instanceof View && depth < 2) {
            View parentView = (View) parent;
            int pw = parentView.getWidth();
            int ph = parentView.getHeight();
            if (pw > best.getWidth()
                    && pw <= anchor.getWidth() + maxExtraWidth
                    && ph > 0
                    && ph <= anchor.getHeight() + maxExtraHeight) {
                best = parentView;
            } else if (pw > anchor.getWidth() + maxExtraWidth) {
                break;
            }
            parent = parent.getParent();
            depth++;
        }
        return best;
    }

    private static ButtonVisibility resolveVisibility() {
        if (!activeHud || !hasValidAnchor) {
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

    private static String formatLiveHudText(
            String formatLabel,
            float latencySec,
            float bufferSec,
            float speed
    ) {
        String latStr = latencySec >= 0f
                ? String.format(Locale.US, "%.1fs", latencySec)
                : "--";
        String bufStr = bufferSec >= 0f
                ? String.format(Locale.US, "%.1fs", bufferSec)
                : "--";
        String spdStr = String.format(Locale.US, "%.2fx", speed);
        String metrics = latStr + " · BUF " + bufStr + " · " + spdStr;
        if (formatLabel != null && !formatLabel.isEmpty()) {
            return formatLabel + " · " + metrics;
        }
        return metrics;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private LiveStreamMitigatorHud() {
    }
}
