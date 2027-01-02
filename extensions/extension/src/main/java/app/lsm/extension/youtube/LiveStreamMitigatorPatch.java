package app.lsm.extension.youtube;

import android.os.SystemClock;

import java.lang.ref.WeakReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.shared.PlayerType;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Smooth live stream catch-up engine for YouTube.
 * <p>
 * Runs only during active live streams (ignoring VODs and Shorts) on the ~1s playback tick
 * provided by Morphe's AddOnApi. Applies catch-up speed directly via ExoPlayer while keeping
 * VideoInformation's user playback speed untouched so manual speed overrides (!= 1.0x) are
 * respected cleanly.
 */
@SuppressWarnings("unused")
public final class LiveStreamMitigatorPatch {

    /**
     * Interface added to ExoPlayerImpl during patching.
     */
    public interface ExoPlayerSpeedBridge {
        void patch_lsm_setPlaybackParameters(float speed, float pitch);
    }

    private static final float NORMAL_SPEED = 1.0f;
    private static final float SPEED_EPSILON = 0.005f;

    /**
     * Maximum age of a buffer or duration sample before treating it as stale.
     */
    private static final long BUFFER_SAMPLE_MAX_AGE_MS = 4000L;

    /**
     * Prefer LoadControl buffer samples when ExoPlayer has reported within this window;
     * otherwise fall back to VideoTimeEvent readahead (Platypus/SABR & vertical live).
     */
    private static final long LOAD_CONTROL_PRIORITY_MS = 1500L;

    /**
     * Backoff durations after buffering/stall or manual user seek.
     */
    private static final long BUFFERING_BACKOFF_MS = 5000L;
    private static final long MANUAL_SEEK_BACKOFF_MS = 6000L;
    private static final long SKIP_TO_LIVE_COOLDOWN_MS = 10000L;

    /**
     * Low buffer safety floor (seconds) below which catch-up backs off.
     */
    private static final float CRITICAL_LOW_BUFFER_SEC = 0.5f;

    /**
     * Number of consecutive non-advancing ticks while PLAYING to treat as buffering/stall.
     */
    private static final int STALL_TICKS_THRESHOLD = 2;

    private static volatile WeakReference<ExoPlayerSpeedBridge> exoPlayerRef =
            new WeakReference<>(null);

    // Written from ExoPlayer LoadControl thread, read on main thread.
    private static volatile long lastBufferedDurationUs = -1L;
    private static volatile long lastBufferedUpdateElapsedMs = 0L;
    // Written from VideoTimeEvent.<init> (works on Platypus/SABR, ExoPlayer, and vertical live).
    private static volatile long lastEventBufferedDurationUs = -1L;
    private static volatile long lastEventBufferedUpdateElapsedMs = 0L;
    private static volatile long lastEventDurationMs = -1L;
    private static volatile long lastEventDurationUpdateElapsedMs = 0L;
    private static volatile float estimatedSegDurationSec = -1f;
    private static volatile long prevBufferedDurationUs = -1L;
    private static volatile float segJumpEmaSec = -1f;
    private static volatile int segJumpSamples = 0;

    // Written from FormatStreamChangeEvent.<init> when video format changes.
    private static volatile String currentVideoFormatLabel = "";
    private static volatile long lastFormatUpdateElapsedMs = 0L;

    // Main thread state.
    private static String currentVideoId = "";
    private static VideoState currentVideoState = null;
    private static boolean mitigating = false;
    private static float appliedSpeed = NORMAL_SPEED;
    private static boolean caughtUpAtLiveHead = true;
    private static long lastPlaybackTimeMs = -1L;
    private static int stallTickCount = 0;
    private static long backoffUntilElapsedMs = 0L;
    private static long lastSkipToLiveElapsedMs = 0L;
    private static boolean suppressNextSeekBackoff = false;

    /**
     * Injection point. Captures the active ExoPlayerImpl instance.
     */
    public static void setExoPlayer(ExoPlayerSpeedBridge exoPlayer) {
        if (exoPlayer != null) {
            exoPlayerRef = new WeakReference<>(exoPlayer);
        }
    }

    /**
     * Injection point. Called from ExoPlayer LoadControl.shouldContinueLoading()
     * with the true unscaled bufferedDurationUs.
     */
    public static void onBufferedDurationUs(long bufferedDurationUs) {
        if (bufferedDurationUs < 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long prev = prevBufferedDurationUs;
        prevBufferedDurationUs = bufferedDurationUs;
        lastBufferedDurationUs = bufferedDurationUs;
        lastBufferedUpdateElapsedMs = now;

        // Estimate stream segment duration from positive buffer refill jumps
        // (e.g., ~1s ultra-low, ~2s low, ~5s normal latency classes).
        updateSegmentDurationEstimate(prev, bufferedDurationUs);
    }

    /**
     * Injection point. Called from VideoTimeEvent.<init> with currentPositionMs and
     * bufferedPositionMs (the same Readahead value displayed in Stats for Nerds).
     * Works on Platypus/SABR ([plat] / Local PoToken), ExoPlayer, and vertical live streams.
     */
    public static void onVideoTimeBuffered(long currentPositionMs, long bufferedPositionMs) {
        if (currentPositionMs < 0L || bufferedPositionMs < currentPositionMs) {
            return;
        }
        long readaheadMs = bufferedPositionMs - currentPositionMs;
        long readaheadUs = readaheadMs * 1000L;
        long now = SystemClock.elapsedRealtime();
        long prevEventUs = lastEventBufferedDurationUs;
        lastEventBufferedDurationUs = readaheadUs;
        lastEventBufferedUpdateElapsedMs = now;

        // If ExoPlayer LoadControl is not actively feeding samples (e.g. Platypus/SABR),
        // estimate segment duration from VideoTimeEvent buffer jumps as well.
        if (now - lastBufferedUpdateElapsedMs > LOAD_CONTROL_PRIORITY_MS) {
            updateSegmentDurationEstimate(prevEventUs, readaheadUs);
        }
    }

    /**
     * Injection point. Called from VideoTimeEvent.<init> with currentPositionMs and
     * durationMs (live edge / max seekable time), used as fallback when the regular
     * seekbar's VideoInformation.getVideoLength() is 0 (e.g. vertical / Shorts live streams).
     */
    public static void onVideoTimeDuration(long currentPositionMs, long durationMs) {
        if (durationMs <= 0L) {
            return;
        }
        lastEventDurationMs = durationMs;
        lastEventDurationUpdateElapsedMs = SystemClock.elapsedRealtime();
    }

    private static void updateSegmentDurationEstimate(long prevUs, long currentUs) {
        if (prevUs >= 0 && currentUs > prevUs) {
            float jumpSec = (currentUs - prevUs) / 1_000_000.0f;
            if (jumpSec >= 0.55f && jumpSec <= 8.0f) {
                if (segJumpEmaSec < 0f) {
                    segJumpEmaSec = jumpSec;
                } else {
                    segJumpEmaSec = segJumpEmaSec * 0.75f + jumpSec * 0.25f;
                }
                segJumpSamples++;
                if (segJumpSamples >= 3) {
                    estimatedSegDurationSec = classifySegmentDuration(segJumpEmaSec);
                }
            }
        }
    }

    /**
     * Injection point. Called when FormatStreamChangeEvent sets the active video FormatStreamModel.
     * Parses resolution, FPS, and codec (e.g. "720p60 VP9") for both live streams and normal videos.
     */
    public static void onCurrentVideoFormat(Object formatStream) {
        if (formatStream == null) {
            return;
        }
        try {
            String formatted = parseVideoFormatLabel(formatStream.toString());
            if (formatted.isEmpty()) {
                return;
            }
            currentVideoFormatLabel = formatted;
            lastFormatUpdateElapsedMs = SystemClock.elapsedRealtime();

            // Immediately refresh VOD HUD when format changes on normal videos.
            if (!VideoInformation.isLiveStream() && isActiveRegularWatchPlayer()) {
                if (LiveStreamMitigatorSettings.HUD_SHOW_VIDEO_FORMAT.get()) {
                    LiveStreamMitigatorHud.updateVodFormat(formatted);
                }
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "onCurrentVideoFormat failure", ex);
        }
    }

    /**
     * Injection point. Called when LocalDirector.seekTo(long, SeekSource) is invoked.
     */
    public static void onVideoSeek(long targetPositionMs) {
        if (suppressNextSeekBackoff) {
            suppressNextSeekBackoff = false;
            return;
        }
        backoffUntilElapsedMs = Math.max(
                backoffUntilElapsedMs,
                SystemClock.elapsedRealtime() + MANUAL_SEEK_BACKOFF_MS
        );
        resetCatchUpSpeedIfNeeded();
    }

    static void onNewVideoStarted() {
        resetCatchUpSpeedIfNeeded();
        currentVideoFormatLabel = "";
        lastFormatUpdateElapsedMs = 0L;
        resetTrackingState();
        LiveStreamMitigatorHud.hide();
    }

    static void onVideoIdChanged(String videoId) {
        if (videoId == null) {
            videoId = "";
        }
        if (!videoId.equals(currentVideoId)) {
            currentVideoId = videoId;
            resetCatchUpSpeedIfNeeded();
            resetTrackingState();
            LiveStreamMitigatorHud.hide();
        }
    }

    static void onVideoStateChanged(VideoState state) {
        currentVideoState = state;
        if (state != VideoState.PLAYING) {
            resetCatchUpSpeedIfNeeded();
        }
    }

    /**
     * Main ~1s loop driven by AddOnApi.addVideoTimeListener on the main thread.
     */
    static void onVideoTimeChanged(long playbackTimeMs) {
        try {
            if (!isActiveLiveStream()) {
                resetCatchUpSpeedIfNeeded();
                if (isActiveRegularWatchPlayer()
                        && LiveStreamMitigatorSettings.HUD_SHOW_VIDEO_FORMAT.get()
                        && !currentVideoFormatLabel.isEmpty()) {
                    LiveStreamMitigatorHud.updateVodFormat(currentVideoFormatLabel);
                } else {
                    LiveStreamMitigatorHud.hide();
                }
                return;
            }

            final String formatLabel = LiveStreamMitigatorSettings.HUD_SHOW_VIDEO_FORMAT.get()
                    ? currentVideoFormatLabel
                    : "";

            final long now = SystemClock.elapsedRealtime();
            long rawVideoLengthMs = VideoInformation.getVideoLength();
            if (rawVideoLengthMs <= 0L) {
                rawVideoLengthMs = getFreshEventDurationMs(now);
            }
            final long videoLengthMs = rawVideoLengthMs;
            final float liveLatencySec = videoLengthMs > 0 && playbackTimeMs >= 0
                    ? Math.max(0.0f, (videoLengthMs - playbackTimeMs) / 1000.0f)
                    : -1.0f;
            final float bufferHealthSec = getFreshBufferHealthSec(now);
            final float userSpeed = VideoInformation.getPlaybackSpeed();

            // Check paused / ended / error state.
            VideoState state = currentVideoState != null ? currentVideoState : VideoState.getCurrent();
            if (state != null && state != VideoState.PLAYING) {
                resetCatchUpSpeedIfNeeded();
                LiveStreamMitigatorHud.updateLive(formatLabel, liveLatencySec, bufferHealthSec, userSpeed, false);
                return;
            }

            // Respect manual user speed overrides (!= 1.0x).
            if (Math.abs(userSpeed - NORMAL_SPEED) > SPEED_EPSILON) {
                mitigating = false;
                appliedSpeed = userSpeed;
                LiveStreamMitigatorHud.updateLive(formatLabel, liveLatencySec, bufferHealthSec, userSpeed, false);
                return;
            }

            // Detect buffering / playback stall and back off.
            if (lastPlaybackTimeMs >= 0 && playbackTimeMs <= lastPlaybackTimeMs) {
                stallTickCount++;
            } else {
                stallTickCount = 0;
            }
            lastPlaybackTimeMs = playbackTimeMs;

            boolean lowBuffer = bufferHealthSec >= 0f && bufferHealthSec < CRITICAL_LOW_BUFFER_SEC;
            if (stallTickCount >= STALL_TICKS_THRESHOLD || lowBuffer) {
                backoffUntilElapsedMs = Math.max(backoffUntilElapsedMs, now + BUFFERING_BACKOFF_MS);
                resetCatchUpSpeedIfNeeded();
                LiveStreamMitigatorHud.updateLive(formatLabel, liveLatencySec, bufferHealthSec, NORMAL_SPEED, false);
                return;
            }

            // Master enable toggle.
            if (!LiveStreamMitigatorSettings.ENABLED.get()) {
                resetCatchUpSpeedIfNeeded();
                LiveStreamMitigatorHud.updateLive(formatLabel, liveLatencySec, bufferHealthSec, NORMAL_SPEED, false);
                return;
            }

            // Optional skip-to-live when delay exceeds configured maximum.
            if (LiveStreamMitigatorSettings.SKIP_TO_LIVE_ENABLED.get()
                    && liveLatencySec >= LiveStreamMitigatorSettings.getSkipToLiveMaxDelaySec()
                    && videoLengthMs > 0
                    && now - lastSkipToLiveElapsedMs >= SKIP_TO_LIVE_COOLDOWN_MS) {
                lastSkipToLiveElapsedMs = now;
                suppressNextSeekBackoff = true;
                resetCatchUpSpeedIfNeeded();
                if (VideoInformation.seekTo(videoLengthMs)) {
                    Logger.printDebug(() -> "Skipped to live edge (delay=" + liveLatencySec + "s)");
                    LiveStreamMitigatorHud.updateLive(formatLabel, 0.0f, bufferHealthSec, NORMAL_SPEED, false);
                    return;
                }
                suppressNextSeekBackoff = false;
            }

            // Backoff cooldown (after manual seek or buffering).
            if (now < backoffUntilElapsedMs) {
                resetCatchUpSpeedIfNeeded();
                LiveStreamMitigatorHud.updateLive(formatLabel, liveLatencySec, bufferHealthSec, NORMAL_SPEED, false);
                return;
            }

            // Compute target catch-up speed.
            final float catchUpRate = LiveStreamMitigatorSettings.getCatchUpPlaybackRate();
            final boolean aggressive = LiveStreamMitigatorSettings.AGGRESSIVE_MODE.get();
            final float bufferThresholdSec = getEffectiveBufferThresholdSec();

            final float targetSpeed;
            if (aggressive) {
                // Aggressive mode: keep catching up while buffer health allows.
                if (bufferHealthSec >= 0f && bufferHealthSec >= bufferThresholdSec) {
                    targetSpeed = catchUpRate;
                } else {
                    targetSpeed = NORMAL_SPEED;
                }
            } else {
                // Normal mode: catch up when behind live head, return to 1.0x once caught up.
                updateLiveHeadState(liveLatencySec);
                boolean bufferSafe = bufferHealthSec < 0f
                        || bufferHealthSec >= Math.min(bufferThresholdSec, 1.5f);
                if (!caughtUpAtLiveHead && bufferSafe) {
                    targetSpeed = catchUpRate;
                } else {
                    targetSpeed = NORMAL_SPEED;
                }
            }

            applyPlaybackSpeed(targetSpeed);
            LiveStreamMitigatorHud.updateLive(
                    formatLabel,
                    liveLatencySec,
                    bufferHealthSec,
                    appliedSpeed,
                    mitigating
            );
        } catch (Throwable ex) {
            Logger.printException(() -> "onVideoTimeChanged failure", ex);
        }
    }

    private static boolean isActiveLiveStream() {
        if (!VideoInformation.isLiveStream()) {
            return false;
        }
        // Vertical live streams play inside the Shorts player (where PlayerType is NONE/HIDDEN).
        if (VideoInformation.isShortsPlayerInFront()) {
            return true;
        }
        PlayerType playerType = PlayerType.getCurrent();
        return playerType == null || !playerType.isNoneOrHidden();
    }

    private static boolean isActiveRegularWatchPlayer() {
        if (VideoInformation.isShortsPlayerInFront()) {
            return false;
        }
        PlayerType playerType = PlayerType.getCurrent();
        return playerType != null && playerType.isMaximizedOrFullscreen();
    }

    /**
     * Parses YouTube's FormatStreamModel.toString() into a compact badge such as "720p60 VP9".
     */
    private static String parseVideoFormatLabel(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int width = extractIntField(raw, "width=");
        int height = extractIntField(raw, "height=");
        int resolution = (width > 0 && height > 0) ? Math.min(width, height) : Math.max(width, height);
        int itag = extractIntField(raw, "itag=");
        int fps = extractIntField(raw, "fps=");
        if (fps <= 0 && isHighFrameRateItag(itag)) {
            fps = 60;
        }
        String codec = extractCodecName(raw);

        StringBuilder sb = new StringBuilder();
        if (resolution > 0) {
            sb.append(resolution).append('p');
            if (fps > 30) {
                sb.append(fps);
            }
        }
        if (!codec.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(codec);
        }
        return sb.toString();
    }

    private static int extractIntField(String text, String key) {
        int idx = text.indexOf(key);
        if (idx < 0) {
            return -1;
        }
        int start = idx + key.length();
        int end = start;
        int len = text.length();
        while (end < len) {
            char c = text.charAt(end);
            if (c >= '0' && c <= '9') {
                end++;
            } else {
                break;
            }
        }
        if (end == start) {
            return -1;
        }
        try {
            return Integer.parseInt(text.substring(start, end));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static String extractCodecName(String text) {
        int mimeIdx = text.indexOf("mimeType=");
        String search = mimeIdx >= 0 ? text.substring(mimeIdx) : text;
        String lower = search.toLowerCase(java.util.Locale.US);
        if (lower.contains("av01")) return "AV1";
        if (lower.contains("vp9") || lower.contains("vp09")) return "VP9";
        if (lower.contains("vp8")) return "VP8";
        if (lower.contains("avc1") || lower.contains("avc3") || lower.contains("h264")) return "H264";
        if (lower.contains("hev1") || lower.contains("hvc1") || lower.contains("hevc")) return "HEVC";
        return "";
    }

    private static boolean isHighFrameRateItag(int itag) {
        switch (itag) {
            // H.264 60fps
            case 298:
            case 299:
            // VP9 60fps & HDR 60fps
            case 302:
            case 303:
            case 308:
            case 315:
            case 334:
            case 335:
            case 336:
            case 337:
            // AV1 60fps & HDR 60fps
            case 398:
            case 399:
            case 400:
            case 401:
            case 571:
            case 698:
            case 699:
            case 700:
            case 701:
            case 702:
                return true;
            default:
                return false;
        }
    }

    private static float getFreshBufferHealthSec(long nowElapsedMs) {
        long loadControlUs = lastBufferedDurationUs;
        if (loadControlUs >= 0
                && nowElapsedMs - lastBufferedUpdateElapsedMs <= LOAD_CONTROL_PRIORITY_MS) {
            return loadControlUs / 1_000_000.0f;
        }
        long eventUs = lastEventBufferedDurationUs;
        if (eventUs >= 0
                && nowElapsedMs - lastEventBufferedUpdateElapsedMs <= BUFFER_SAMPLE_MAX_AGE_MS) {
            return eventUs / 1_000_000.0f;
        }
        if (loadControlUs >= 0
                && nowElapsedMs - lastBufferedUpdateElapsedMs <= BUFFER_SAMPLE_MAX_AGE_MS) {
            return loadControlUs / 1_000_000.0f;
        }
        return -1.0f;
    }

    private static long getFreshEventDurationMs(long nowElapsedMs) {
        long durationMs = lastEventDurationMs;
        if (durationMs <= 0L || nowElapsedMs - lastEventDurationUpdateElapsedMs > BUFFER_SAMPLE_MAX_AGE_MS) {
            return 0L;
        }
        return durationMs;
    }

    /**
     * Classifies observed segment jump duration into YouTube latency classes
     * (matching live-catch-up's calc_segduration: Ultra-Low 1s, Low 2s, Normal 5s).
     */
    private static float classifySegmentDuration(float observedJumpSec) {
        if (observedJumpSec <= 1.45f) {
            return 1.0f;
        }
        if (observedJumpSec <= 3.2f) {
            return 2.0f;
        }
        return 5.0f;
    }

    private static float getEffectiveBufferThresholdSec() {
        if (LiveStreamMitigatorSettings.AUTO_BUFFER_THRESHOLD.get()) {
            float segSec = estimatedSegDurationSec;
            if (segSec > 0f) {
                return segSec * 2.0f;
            }
        }
        return LiveStreamMitigatorSettings.getBufferHealthThresholdSec();
    }

    /**
     * Updates caught-up state with hysteresis to avoid speed oscillation near the live edge.
     */
    private static void updateLiveHeadState(float liveLatencySec) {
        if (liveLatencySec < 0f) {
            caughtUpAtLiveHead = true;
            return;
        }
        float segBase = estimatedSegDurationSec > 0f ? estimatedSegDurationSec : 2.0f;
        float caughtUpLimitSec = Math.max(1.5f, Math.min(segBase, 3.0f));
        float behindTriggerSec = caughtUpLimitSec + 1.5f;

        if (caughtUpAtLiveHead) {
            if (liveLatencySec > behindTriggerSec) {
                caughtUpAtLiveHead = false;
            }
        } else {
            if (liveLatencySec <= caughtUpLimitSec) {
                caughtUpAtLiveHead = true;
            }
        }
    }

    private static void applyPlaybackSpeed(float targetSpeed) {
        boolean shouldMitigate = Math.abs(targetSpeed - NORMAL_SPEED) > SPEED_EPSILON;
        if (Math.abs(appliedSpeed - targetSpeed) <= SPEED_EPSILON && mitigating == shouldMitigate) {
            return;
        }

        ExoPlayerSpeedBridge player = exoPlayerRef.get();
        if (player == null) {
            return;
        }

        float pitch = VideoInformation.getPlaybackAudioPitch();
        if (!(pitch > 0f) || !Float.isFinite(pitch)) {
            pitch = 1.0f;
        }

        player.patch_lsm_setPlaybackParameters(targetSpeed, pitch);
        appliedSpeed = targetSpeed;
        mitigating = shouldMitigate;
    }

    private static void resetCatchUpSpeedIfNeeded() {
        if (!mitigating) {
            return;
        }
        mitigating = false;
        appliedSpeed = NORMAL_SPEED;

        // Only reset ExoPlayer back to 1.0x if the user has not selected a custom speed.
        float userSpeed = VideoInformation.getPlaybackSpeed();
        if (Math.abs(userSpeed - NORMAL_SPEED) > SPEED_EPSILON) {
            return;
        }

        ExoPlayerSpeedBridge player = exoPlayerRef.get();
        if (player != null) {
            float pitch = VideoInformation.getPlaybackAudioPitch();
            if (!(pitch > 0f) || !Float.isFinite(pitch)) {
                pitch = 1.0f;
            }
            player.patch_lsm_setPlaybackParameters(NORMAL_SPEED, pitch);
        }
    }

    private static void resetTrackingState() {
        lastBufferedDurationUs = -1L;
        lastBufferedUpdateElapsedMs = 0L;
        lastEventBufferedDurationUs = -1L;
        lastEventBufferedUpdateElapsedMs = 0L;
        lastEventDurationMs = -1L;
        lastEventDurationUpdateElapsedMs = 0L;
        if (SystemClock.elapsedRealtime() - lastFormatUpdateElapsedMs > 3000L) {
            currentVideoFormatLabel = "";
        }
        prevBufferedDurationUs = -1L;
        segJumpEmaSec = -1f;
        segJumpSamples = 0;
        estimatedSegDurationSec = -1f;
        caughtUpAtLiveHead = true;
        lastPlaybackTimeMs = -1L;
        stallTickCount = 0;
        backoffUntilElapsedMs = 0L;
        suppressNextSeekBackoff = false;
    }

    private LiveStreamMitigatorPatch() {
    }
}
