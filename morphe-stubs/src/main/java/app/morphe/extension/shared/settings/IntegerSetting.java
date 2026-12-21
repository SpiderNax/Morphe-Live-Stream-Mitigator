package app.morphe.extension.shared.settings;

public class IntegerSetting extends Setting<Integer> {
    public IntegerSetting(String key, Integer defaultValue) {
        super(key, defaultValue);
    }

    public IntegerSetting(String key, Integer defaultValue, Availability availability) {
        super(key, defaultValue, availability);
    }
}
