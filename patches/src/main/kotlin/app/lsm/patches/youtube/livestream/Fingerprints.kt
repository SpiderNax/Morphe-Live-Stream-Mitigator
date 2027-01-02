package app.lsm.patches.youtube.livestream

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.anyInstruction
import app.morphe.patcher.checkCast
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.resource.ResourceType
import app.morphe.patcher.resourceLiteral
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

/**
 * Official Morphe Add-on registration entry point.
 */
internal object AddOnManagerRegisterFingerprint : Fingerprint(
    definingClass = "Lapp/morphe/extension/youtube/addon/AddOnManager;",
    name = "registerAddOns",
    returnType = "V",
    parameters = listOf()
)

/**
 * Official Morphe YouTube settings fragment initialization, used to eagerly register
 * our add-on Setting instances before the user opens Morphe Settings.
 */
internal object YouTubePreferenceFragmentInitFingerprint : Fingerprint(
    definingClass = "Lapp/morphe/extension/youtube/settings/preference/YouTubePreferenceFragment;",
    name = "initialize",
    returnType = "V",
    parameters = listOf()
)

/**
 * ExoPlayer LoadControl.shouldContinueLoading(Parameters) — reads bufferedDurationUs.
 */
internal object ShouldContinueLoadingFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "Z",
    parameters = listOf("L"),
    filters = listOf(
        fieldAccess(opcode = Opcode.IGET_WIDE, type = "J"),
        opcode(Opcode.CMP_LONG, location = MatchAfterWithin(3)),
        literal(120000),
        literal(15000L)
    )
)

/**
 * YouTube LocalDirector.broadcastCurrentProgress — constructs VideoTimeEvent(
 * currentPositionMs, ..., durationMs, bufferedPositionMs, ..., boolean, String).
 * Fires for all player engines (ExoPlayer, Platypus/SABR, and Shorts vertical live).
 */
internal object PlayerControllerSetTimeReferenceFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_DIRECT_RANGE,
            name = "<init>",
            parameters = listOf("J", "J", "J", "J", "J", "J", "J", "Z", "Ljava/lang/String;")
        ),
        anyInstruction(
            string("Media progress reported outside media playback: "),
            string("Media progress reported outside media playback: %s") // 21.20+
        )
    )
)

/**
 * Media3 PlaybackParameters.toString() — exposes PlaybackParameters class and fields.
 */
internal object PlaybackParametersToStringFingerprint : Fingerprint(
    name = "toString",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
    filters = listOf(
        fieldAccess(definingClass = "this", opcode = Opcode.IGET, type = "F"),
        fieldAccess(opcode = Opcode.IGET, type = "F")
    ),
    strings = listOf(
        "PlaybackParameters(speed=%.2f, pitch=%.2f)"
    )
)

/**
 * Media3 ExoPlayerImpl.setPlaybackParameters(PlaybackParameters).
 */
internal object PlaybackParametersSetterFingerprint : Fingerprint(
    interfaces = listOf("Landroidx/media3/exoplayer/ExoPlayer;"),
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "V",
    parameters = { listOf(PlaybackParametersToStringFingerprint.originalClassDef.type) }
)

/**
 * Media3 ExoPlayerImpl constructor(s), used to capture the active ExoPlayer instance.
 */
internal object ExoPlayerImplConstructorFingerprint : Fingerprint(
    classFingerprint = PlaybackParametersSetterFingerprint,
    name = "<init>",
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_DIRECT,
            name = "<init>"
        )
    )
)

/**
 * YouTube LocalDirector class containing seekTo.
 */
internal object PlayerInitFingerprint : Fingerprint(
    filters = listOf(
        string("playVideo called on player response with no videoStreamingData.")
    )
)

/**
 * YouTube LocalDirector.seekTo(long, SeekSource) — detects manual user seeks.
 */
internal object SeekFingerprint : Fingerprint(
    classFingerprint = PlayerInitFingerprint,
    filters = listOf(
        anyInstruction(
            string("Attempting to seek during an ad"),
            string("currentPositionMs.")
        )
    )
)

/**
 * YouTube player controls layout constructor.
 */
internal object LayoutConstructorFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "V",
    filters = listOf(
        literal(159962),
        resourceLiteral(ResourceType.ID, "player_control_previous_button_touch_area"),
        resourceLiteral(ResourceType.ID, "player_control_next_button_touch_area"),
        methodCall(parameters = listOf("Landroid/view/View;", "I"))
    )
)

/**
 * YouTube player overlay FrameLayout (inset_overlay_view_layout) for attaching the HUD pill.
 */
internal object ControlsOverlayFingerprint : Fingerprint(
    classFingerprint = LayoutConstructorFingerprint,
    returnType = "V",
    parameters = listOf(),
    filters = listOf(
        resourceLiteral(ResourceType.ID, "inset_overlay_view_layout"),
        checkCast("Landroid/widget/FrameLayout;", MatchAfterWithin(20))
    )
)

/**
 * YouTube FormatStreamModel.toString() — exposes FormatStreamModel class type.
 */
internal object FormatStreamModelToStringFingerprint : Fingerprint(
    name = "toString",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string(" isDefaultAudioTrack="),
        string(" audioTrackId="),
        string(" audioTrackDisplayName="),
        string(" width="),
        string(" height="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = "L"
        ),
        string("FormatStream(itag="),
        string(" mimeType=")
    )
)

/**
 * YouTube FormatStreamChangeEvent.toString() — exposes the active format change event class.
 */
internal object CurrentAudioVideoFormatToStringFingerprint : Fingerprint(
    name = "toString",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
    strings = listOf("currentVideoFormat=")
)

/**
 * Constructor of FormatStreamChangeEvent — the first FormatStreamModel field set is the
 * active video format (works for live streams and normal VODs on both Platypus and ExoPlayer).
 */
internal object CurrentAudioVideoFormatConstructorFingerprint : Fingerprint(
    classFingerprint = CurrentAudioVideoFormatToStringFingerprint,
    name = "<init>",
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = { FormatStreamModelToStringFingerprint.originalClassDef.type }
        )
    )
)
