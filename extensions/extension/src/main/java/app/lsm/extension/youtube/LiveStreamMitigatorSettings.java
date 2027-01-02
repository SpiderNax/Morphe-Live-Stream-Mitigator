package app.lsm.extension.youtube;

import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;
import static app.morphe.extension.shared.settings.Setting.parent;
import static app.morphe.extension.shared.settings.Setting.parentsAll;

import java.util.Arrays;
import java.util.List;

import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.EnumSetting;
import app.morphe.extension.shared.settings.FloatSetting;
import app.morphe.extension.shared.settings.IntegerSetting;
import app.morphe.extension.shared.settings.Setting;

/**
 * Settings for Live Stream Latency Mitigator.
 * Defaults match https://github.com/yudai-tiny-developer/live-catch-up (common.js).
 */
@SuppressWarnings("unused")
public final class LiveStreamMitigatorSettings {

    public enum HudVisibility {
        OFF,
        WITH_PLAYER_CONTROLS,
        ALWAYS
    }

    public static final float DEFAULT_PLAYBACK_RATE = 1.25f;
    public static final float MIN_PLAYBACK_RATE = 1.05f;
    public static final float MAX_PLAYBACK_RATE = 16.0f;
    public static final float STEP_PLAYBACK_RATE = 0.05f;

    public static final float DEFAULT_BUFFER_THRESHOLD_SEC = 3.0f;
    public static final float MIN_BUFFER_THRESHOLD_SEC = 0.0f;
    public static final float MAX_BUFFER_THRESHOLD_SEC = 120.0f;
    public static final float STEP_BUFFER_THRESHOLD_SEC = 0.05f;

    public static final int DEFAULT_SKIP_MAX_DELAY_SEC = 300;
    public static final int MIN_SKIP_MAX_DELAY_SEC = 1;
    public static final int MAX_SKIP_MAX_DELAY_SEC = 999999;

    public static final BooleanSetting ENABLED =
            new BooleanSetting("lsm_enabled", TRUE);

    public static final FloatSetting PLAYBACK_RATE =
            new FloatSetting("lsm_playback_rate", DEFAULT_PLAYBACK_RATE, parent(ENABLED));

    public static final BooleanSetting AGGRESSIVE_MODE =
            new BooleanSetting("lsm_aggressive_mode", FALSE, parent(ENABLED));

    public static final BooleanSetting AUTO_BUFFER_THRESHOLD =
            new BooleanSetting("lsm_auto_buffer_threshold", TRUE, parent(ENABLED));

    public static final FloatSetting BUFFER_HEALTH_THRESHOLD =
            new FloatSetting(
                    "lsm_buffer_health_threshold",
                    DEFAULT_BUFFER_THRESHOLD_SEC,
                    new Setting.Availability() {
                        @Override
                        public boolean isAvailable() {
                            return ENABLED.get() && !AUTO_BUFFER_THRESHOLD.get();
                        }

                        @Override
                        public List<Setting<?>> getParentSettings() {
                            return Arrays.asList(ENABLED, AUTO_BUFFER_THRESHOLD);
                        }
                    }
            );

    public static final BooleanSetting SKIP_TO_LIVE_ENABLED =
            new BooleanSetting("lsm_skip_to_live_enabled", FALSE, parent(ENABLED));

    public static final IntegerSetting SKIP_TO_LIVE_MAX_DELAY =
            new IntegerSetting(
                    "lsm_skip_to_live_max_delay",
                    DEFAULT_SKIP_MAX_DELAY_SEC,
                    parentsAll(ENABLED, SKIP_TO_LIVE_ENABLED)
            );

    public static final EnumSetting<HudVisibility> HUD_VISIBILITY =
            new EnumSetting<>("lsm_hud_visibility", HudVisibility.WITH_PLAYER_CONTROLS);

    public static final BooleanSetting HUD_SHOW_VIDEO_FORMAT =
            new BooleanSetting(
                    "lsm_hud_show_video_format",
                    TRUE,
                    new Setting.Availability() {
                        @Override
                        public boolean isAvailable() {
                            return HUD_VISIBILITY.get() != HudVisibility.OFF;
                        }

                        @Override
                        public List<Setting<?>> getParentSettings() {
                            return Arrays.asList(HUD_VISIBILITY);
                        }
                    }
            );

    /**
     * Injection point / eager initializer so all Setting objects register with Morphe's
     * Setting registry before the settings screen is opened.
     */
    public static void initialize() {
        // Accessing this method triggers static field initialization.
    }

    public static float getCatchUpPlaybackRate() {
        return clampAndStep(
                PLAYBACK_RATE.get(),
                DEFAULT_PLAYBACK_RATE,
                MIN_PLAYBACK_RATE,
                MAX_PLAYBACK_RATE,
                STEP_PLAYBACK_RATE
        );
    }

    public static float getBufferHealthThresholdSec() {
        return clampAndStep(
                BUFFER_HEALTH_THRESHOLD.get(),
                DEFAULT_BUFFER_THRESHOLD_SEC,
                MIN_BUFFER_THRESHOLD_SEC,
                MAX_BUFFER_THRESHOLD_SEC,
                STEP_BUFFER_THRESHOLD_SEC
        );
    }

    public static int getSkipToLiveMaxDelaySec() {
        Integer raw = SKIP_TO_LIVE_MAX_DELAY.get();
        int value = raw != null ? raw : DEFAULT_SKIP_MAX_DELAY_SEC;
        if (value < MIN_SKIP_MAX_DELAY_SEC) return MIN_SKIP_MAX_DELAY_SEC;
        if (value > MAX_SKIP_MAX_DELAY_SEC) return MAX_SKIP_MAX_DELAY_SEC;
        return value;
    }

    private static float clampAndStep(
            Float rawValue,
            float defaultValue,
            float minValue,
            float maxValue,
            float stepValue
    ) {
        float value = (rawValue != null && Float.isFinite(rawValue)) ? rawValue : defaultValue;
        value = Math.min(Math.max(value, minValue), maxValue);
        float invStep = 1.0f / stepValue;
        return Math.round(value * invStep) / invStep;
    }

    private LiveStreamMitigatorSettings() {
    }
}
