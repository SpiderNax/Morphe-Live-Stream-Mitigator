package app.lsm.patches.youtube.livestream

import app.lsm.patches.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.util.addPatchInterface
import app.morphe.patcher.xml.XmlElement
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction

private const val EXTENSION_ADDON_CLASS =
    "Lapp/lsm/extension/youtube/LiveStreamMitigatorAddOn;"
private const val EXTENSION_SETTINGS_CLASS =
    "Lapp/lsm/extension/youtube/LiveStreamMitigatorSettings;"
private const val EXTENSION_PATCH_CLASS =
    "Lapp/lsm/extension/youtube/LiveStreamMitigatorPatch;"
private const val EXTENSION_EXOPLAYER_BRIDGE =
    "Lapp/lsm/extension/youtube/LiveStreamMitigatorPatch\$ExoPlayerSpeedBridge;"
private const val EXTENSION_HUD_CLASS =
    "Lapp/lsm/extension/youtube/LiveStreamMitigatorHud;"

private const val ADD_ON_PREFERENCES_FILE_PATH = "morphe_addon_prefs.xml"
private const val PREF_BOOLEAN_TAG =
    "app.morphe.extension.shared.settings.preference.BooleanSettingPreference"
private const val PREF_LIST_TAG =
    "app.morphe.extension.shared.settings.preference.CustomDialogListPreference"
private const val PREF_TEXT_TAG =
    "app.morphe.extension.shared.settings.preference.ResettableEditTextPreference"

@Suppress("unused")
val liveStreamLatencyMitigatorPatch = patch(
    name = "Live stream latency mitigator",
    description = "Smoothly catches up YouTube live streams by adjusting playback speed based on live latency and buffer health, with an optional on-player HUD overlay.",
    default = true
) {
    compatibleWith(COMPATIBILITY_YOUTUBE)

    extendWith("extensions/extension.mpe")

    execute {
        // 1. Register add-on lifecycle listeners with Morphe's AddOnManager.
        AddOnManagerRegisterFingerprint.method.addInstruction(
            0,
            "invoke-static {}, $EXTENSION_ADDON_CLASS->register()V"
        )

        // 2. Eagerly initialize settings so preferences work even before any video plays.
        YouTubePreferenceFragmentInitFingerprint.method.addInstruction(
            0,
            "invoke-static {}, $EXTENSION_SETTINGS_CLASS->initialize()V"
        )

        // 3. Observe true unscaled ExoPlayer buffer health (bufferedDurationUs) at method entry.
        ShouldContinueLoadingFingerprint.let { match ->
            val bufferedDurationField = match.instructionMatches.first().fieldReference
            match.method.addInstructions(
                0,
                """
                    iget-wide v0, p1, $bufferedDurationField
                    invoke-static { v0, v1 }, $EXTENSION_PATCH_CLASS->onBufferedDurationUs(J)V
                """
            )
        }

        // 3b. Observe VideoTimeEvent.<init>(currentPos, ..., durationMs, bufferedPos, ...)
        //     for universal buffer health (Readahead) and duration on Platypus/SABR and
        //     vertical (Shorts) live streams where ExoPlayer LoadControl is not used.
        PlayerControllerSetTimeReferenceFingerprint.instructionMatches.first().getMethodCalled().addInstructions(
            1,
            """
                invoke-static { p1, p2, p9, p10 }, $EXTENSION_PATCH_CLASS->onVideoTimeBuffered(JJ)V
                invoke-static { p1, p2, p7, p8 }, $EXTENSION_PATCH_CLASS->onVideoTimeDuration(JJ)V
            """
        )

        // 4. Bridge ExoPlayerImpl.setPlaybackParameters for smooth catch-up (1.05x-16.0x)
        //    without mutating VideoInformation.getPlaybackSpeed().
        val playbackParametersType = PlaybackParametersToStringFingerprint.classDef.type
        val playbackParametersConstructor = "$playbackParametersType-><init>(FF)V"
        val setPlaybackParametersMethod = PlaybackParametersSetterFingerprint.method
        val setPlaybackParametersRef =
            "${setPlaybackParametersMethod.definingClass}->${setPlaybackParametersMethod.name}($playbackParametersType)V"

        PlaybackParametersSetterFingerprint.classDef.addPatchInterface(
            EXTENSION_EXOPLAYER_BRIDGE,
            "patch_lsm_setPlaybackParameters",
            """
                new-instance v0, $playbackParametersType
                invoke-direct { v0, p1, p2 }, $playbackParametersConstructor
                invoke-virtual { p0, v0 }, $setPlaybackParametersRef
                return-void
            """
        )

        ExoPlayerImplConstructorFingerprint.matchAll().forEach { match ->
            val initMatch = match.instructionMatches.first()
            val thisRegister = initMatch.getInstruction<FiveRegisterInstruction>().registerC
            match.method.addInstruction(
                initMatch.index + 1,
                "invoke-static { v$thisRegister }, $EXTENSION_PATCH_CLASS->setExoPlayer($EXTENSION_EXOPLAYER_BRIDGE)V"
            )
        }

        // 5. Observe manual user seeks so catch-up backs off cleanly.
        SeekFingerprint.method.addInstruction(
            0,
            "invoke-static { p1, p2 }, $EXTENSION_PATCH_CLASS->onVideoSeek(J)V"
        )

        // 6. Attach non-intrusive HUD pill to the player overlay FrameLayout.
        ControlsOverlayFingerprint.let { match ->
            val checkCastIndex = match.instructionMatches.last().index
            val frameLayoutRegister =
                match.method.getInstruction<OneRegisterInstruction>(checkCastIndex).registerA
            match.method.addInstruction(
                checkCastIndex + 1,
                "invoke-static { v$frameLayoutRegister }, $EXTENSION_HUD_CLASS->initialize(Landroid/view/ViewGroup;)V"
            )
        }

        // 7. Observe active video FormatStreamModel (resolution, FPS, codec) for live & normal streams.
        CurrentAudioVideoFormatConstructorFingerprint.matchAll().forEach { match ->
            val videoFormatIndex = match.instructionMatches.first().index
            val videoFormatRegister =
                match.method.getInstruction<TwoRegisterInstruction>(videoFormatIndex).registerA
            match.method.addInstruction(
                videoFormatIndex + 1,
                "invoke-static { v$videoFormatRegister }, $EXTENSION_PATCH_CLASS->onCurrentVideoFormat(Ljava/lang/Object;)V"
            )
        }

        // 8. Add localized strings, arrays, and Morphe add-on preferences XML.
        addStringResources()
        addArrayResources()
        addMorpheAddOnPreferences()
    }
}

private fun addStringResources() {
    val strings = linkedMapOf(
        "lsm_screen_title" to "Live stream latency mitigator",
        "lsm_screen_summary" to "Smoothly catch up live streams using playback speed.",
        "lsm_enabled_title" to "Enable live stream catch-up",
        "lsm_enabled_summary" to "Automatically speed up active live streams to reduce latency, returning to 1.0x once caught up.",
        "lsm_playback_rate_title" to "Catch-up playback speed",
        "lsm_playback_rate_summary" to "Playback rate used while catching up (1.05x–16.0x, step 0.05x, default 1.25x).",
        "lsm_aggressive_mode_title" to "Aggressive catch-up mode",
        "lsm_aggressive_mode_summary" to "Keep catching up whenever buffer health exceeds the threshold, even near the live edge.",
        "lsm_buffer_health_threshold_title" to "Buffer health threshold (seconds)",
        "lsm_buffer_health_threshold_summary" to "Minimum buffer health required to catch up when auto-adjust is off (default 3.0s).",
        "lsm_auto_buffer_threshold_title" to "Auto-adjust buffer health threshold",
        "lsm_auto_buffer_threshold_summary" to "Automatically adapt the buffer threshold to the stream segment duration and latency class.",
        "lsm_skip_to_live_enabled_title" to "Skip to live on excessive delay",
        "lsm_skip_to_live_enabled_summary" to "Jump directly to the live edge if stream delay exceeds the maximum delay.",
        "lsm_skip_to_live_max_delay_title" to "Maximum delay before skip (seconds)",
        "lsm_skip_to_live_max_delay_summary" to "Seek to live when delay exceeds this value (default 300s).",
        "lsm_hud_visibility_title" to "On-player HUD overlay",
        "lsm_hud_visibility_off" to "Off",
        "lsm_hud_visibility_with_controls" to "With player controls",
        "lsm_hud_visibility_always" to "Always",
        "lsm_hud_show_video_format_title" to "Show resolution & codec in HUD",
        "lsm_hud_show_video_format_summary" to "Display active resolution, FPS, and codec (e.g. 720p60 VP9) on both live streams and normal videos."
    )

    resourceXml("res/values/strings.xml").use { xml ->
        strings.forEach { (name, value) ->
            val existing = xml.resourceOrNull(name)
            if (existing != null) {
                existing.text = value
            } else {
                xml.root.appendChild("string") {
                    setAttribute("name", name)
                    text = value
                }
            }
        }
    }
}

private fun addArrayResources() {
    resourceXml("res/values/arrays.xml").use { xml ->
        fun upsertStringArray(name: String, items: List<String>) {
            val existing = xml.resourceOrNull(name)
            if (existing != null) return
            xml.root.appendChild("string-array") {
                setAttribute("name", name)
                items.forEach { itemValue ->
                    appendChild("item") {
                        text = itemValue
                    }
                }
            }
        }

        upsertStringArray(
            "lsm_hud_visibility_entries",
            listOf(
                "@string/lsm_hud_visibility_off",
                "@string/lsm_hud_visibility_with_controls",
                "@string/lsm_hud_visibility_always"
            )
        )
        upsertStringArray(
            "lsm_hud_visibility_entry_values",
            listOf(
                "off",
                "with_player_controls",
                "always"
            )
        )
    }
}

private fun addMorpheAddOnPreferences() {
    val prefsFile = resourceFile(ADD_ON_PREFERENCES_FILE_PATH)
    if (!prefsFile.exists()) {
        prefsFile.writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<morphe-add-on-preferences xmlns:android="http://schemas.android.com/apk/res/android">
</morphe-add-on-preferences>
"""
        )
    }

    resourceXml(ADD_ON_PREFERENCES_FILE_PATH).use { xml ->
        xml.root.appendChild("screen") {
            setAttribute("key", "morphe_video_playback_category")

            appendChild("PreferenceScreen") {
                setAttribute("android:key", "lsm_live_stream_mitigator_screen_sort_by_unsorted")
                setAttribute("android:title", "@string/lsm_screen_title")
                setAttribute("android:summary", "@string/lsm_screen_summary")

                appendSwitchPref("lsm_enabled", "lsm_enabled_title", "lsm_enabled_summary")
                appendTextPref(
                    key = "lsm_playback_rate",
                    titleKey = "lsm_playback_rate_title",
                    summaryKey = "lsm_playback_rate_summary",
                    inputType = "numberDecimal"
                )
                appendSwitchPref(
                    "lsm_aggressive_mode",
                    "lsm_aggressive_mode_title",
                    "lsm_aggressive_mode_summary"
                )
                appendSwitchPref(
                    "lsm_auto_buffer_threshold",
                    "lsm_auto_buffer_threshold_title",
                    "lsm_auto_buffer_threshold_summary"
                )
                appendTextPref(
                    key = "lsm_buffer_health_threshold",
                    titleKey = "lsm_buffer_health_threshold_title",
                    summaryKey = "lsm_buffer_health_threshold_summary",
                    inputType = "numberDecimal"
                )
                appendSwitchPref(
                    "lsm_skip_to_live_enabled",
                    "lsm_skip_to_live_enabled_title",
                    "lsm_skip_to_live_enabled_summary"
                )
                appendTextPref(
                    key = "lsm_skip_to_live_max_delay",
                    titleKey = "lsm_skip_to_live_max_delay_title",
                    summaryKey = "lsm_skip_to_live_max_delay_summary",
                    inputType = "number"
                )
                appendListPref(
                    key = "lsm_hud_visibility",
                    titleKey = "lsm_hud_visibility_title",
                    entriesKey = "lsm_hud_visibility_entries",
                    entryValuesKey = "lsm_hud_visibility_entry_values"
                )
                appendSwitchPref(
                    "lsm_hud_show_video_format",
                    "lsm_hud_show_video_format_title",
                    "lsm_hud_show_video_format_summary"
                )
            }
        }
    }
}

private fun XmlElement.appendSwitchPref(key: String, titleKey: String, summaryKey: String) {
    appendChild(PREF_BOOLEAN_TAG) {
        setAttribute("android:key", key)
        setAttribute("android:title", "@string/$titleKey")
        setAttribute("android:summary", "@string/$summaryKey")
    }
}

private fun XmlElement.appendTextPref(
    key: String,
    titleKey: String,
    summaryKey: String,
    inputType: String
) {
    appendChild(PREF_TEXT_TAG) {
        setAttribute("android:key", key)
        setAttribute("android:title", "@string/$titleKey")
        setAttribute("android:summary", "@string/$summaryKey")
        setAttribute("android:inputType", inputType)
    }
}

private fun XmlElement.appendListPref(
    key: String,
    titleKey: String,
    entriesKey: String,
    entryValuesKey: String
) {
    appendChild(PREF_LIST_TAG) {
        setAttribute("android:key", key)
        setAttribute("android:title", "@string/$titleKey")
        setAttribute("android:entries", "@array/$entriesKey")
        setAttribute("android:entryValues", "@array/$entryValuesKey")
    }
}
