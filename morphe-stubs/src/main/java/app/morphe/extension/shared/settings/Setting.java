package app.morphe.extension.shared.settings;

import java.util.Collections;
import java.util.List;

public abstract class Setting<T> {
    public interface Availability {
        boolean isAvailable();
        default List<Setting<?>> getParentSettings() {
            return Collections.emptyList();
        }
    }

    public static Availability parent(BooleanSetting parent) {
        throw new UnsupportedOperationException("Stub");
    }

    public static Availability parentNot(BooleanSetting parent) {
        throw new UnsupportedOperationException("Stub");
    }

    public static Availability parentsAll(BooleanSetting... parents) {
        throw new UnsupportedOperationException("Stub");
    }

    protected Setting(String key, T defaultValue) {}
    protected Setting(String key, T defaultValue, Availability availability) {}

    public T get() {
        throw new UnsupportedOperationException("Stub");
    }

    public void save(T newValue) {}
    public void resetToDefault() {}
}
