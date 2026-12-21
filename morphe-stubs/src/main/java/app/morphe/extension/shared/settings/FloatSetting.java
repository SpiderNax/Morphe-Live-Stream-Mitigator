package app.morphe.extension.shared.settings;

public class FloatSetting extends Setting<Float> {
    public FloatSetting(String key, Float defaultValue) {
        super(key, defaultValue);
    }

    public FloatSetting(String key, Float defaultValue, Availability availability) {
        super(key, defaultValue, availability);
    }
}
