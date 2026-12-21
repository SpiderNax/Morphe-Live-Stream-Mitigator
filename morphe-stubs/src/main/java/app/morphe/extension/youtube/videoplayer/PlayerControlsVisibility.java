package app.morphe.extension.youtube.videoplayer;

import android.view.View;

import java.util.function.Supplier;

public final class PlayerControlsVisibility {
    public enum ButtonVisibility {
        ENABLED,
        DISABLED,
        FORCE_SHOW
    }

    public static void follow(View view, Supplier<ButtonVisibility> visibility) {}
}
