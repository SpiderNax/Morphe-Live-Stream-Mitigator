package app.morphe.extension.youtube.patches;

public final class VideoInformation {
    public static boolean isLiveStream() { return false; }
    public static boolean isShortsPlayerInFront() { return false; }
    public static boolean lastVideoIdIsShort() { return false; }
    public static String getVideoId() { return ""; }
    public static long getVideoLength() { return 0L; }
    public static long getVideoTime() { return -1L; }
    public static float getPlaybackSpeed() { return 1.0f; }
    public static float getPlaybackAudioPitch() { return 1.0f; }
    public static boolean seekTo(long seekTime) { return false; }
    public static void changePlaybackSpeed(float playbackSpeed) {}
}
