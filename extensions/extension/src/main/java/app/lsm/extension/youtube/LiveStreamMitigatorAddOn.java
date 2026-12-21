package app.lsm.extension.youtube;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.youtube.addon.AddOnApi;

/**
 * Entry point registered into Morphe's AddOnManager.registerAddOns().
 */
@SuppressWarnings("unused")
public final class LiveStreamMitigatorAddOn {

    private static boolean registered;

    /**
     * Injection point.
     */
    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;

        try {
            LiveStreamMitigatorSettings.initialize();

            AddOnApi.addNewVideoStartedListener(LiveStreamMitigatorPatch::onNewVideoStarted);
            AddOnApi.addVideoIdListener(LiveStreamMitigatorPatch::onVideoIdChanged);
            AddOnApi.addVideoStateListener(LiveStreamMitigatorPatch::onVideoStateChanged);
            AddOnApi.addVideoTimeListener(LiveStreamMitigatorPatch::onVideoTimeChanged);

            Logger.printDebug(() -> "LiveStreamMitigatorAddOn registered");
        } catch (Throwable ex) {
            Logger.printException(() -> "LiveStreamMitigatorAddOn registration failed", ex);
        }
    }

    private LiveStreamMitigatorAddOn() {
    }
}
