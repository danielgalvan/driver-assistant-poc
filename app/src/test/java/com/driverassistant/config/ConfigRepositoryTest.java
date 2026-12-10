package com.driverassistant.config;

import android.content.SharedPreferences;

import com.driverassistant.domain.ClassificationStrategy;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class ConfigRepositoryTest {
    @Test public void missingPickupPreferencesUseDefaultsWithoutChangingOtherSettings() {
        MemoryPreferences preferences = new MemoryPreferences();
        preferences.values.put("monitoring_enabled", true);
        ConfigRepository repository = new ConfigRepository(preferences);

        ThresholdConfig thresholds = repository.loadThresholds();
        assertEquals(3.0, thresholds.pickupDistanceGreenUpTo(), 0.0);
        assertEquals(5.0, thresholds.pickupDistanceRedAbove(), 0.0);
        assertTrue(thresholds.pickupDistanceEnabled());
        assertTrue(repository.showPickupDistanceIndicator());
        assertFalse(repository.showPickupDistance());
        assertTrue(preferences.getBoolean("monitoring_enabled", false));
    }

    @Test public void savesPickupThresholdsAndVisualPreferenceSeparately() {
        MemoryPreferences preferences = new MemoryPreferences();
        preferences.values.put("monitoring_enabled", true);
        ConfigRepository repository = new ConfigRepository(preferences);
        ThresholdConfig saved = new ThresholdConfig(1.4, 1.8, 30, 40, 4.3, 4.9,
                true, true, true, ClassificationStrategy.FINANCIAL_GREEN,
                2.5, 6.0, false);

        assertTrue(repository.saveThresholds(saved));
        assertTrue(repository.saveOverlaySettings(true, 12, "TOP_RIGHT", true, false,
                true, true, false, false, true, true,
                true, true, true, 2_200));

        ThresholdConfig loaded = repository.loadThresholds();
        assertEquals(2.5, loaded.pickupDistanceGreenUpTo(), 0.0);
        assertEquals(6.0, loaded.pickupDistanceRedAbove(), 0.0);
        assertFalse(loaded.pickupDistanceEnabled());
        assertEquals(ClassificationStrategy.FINANCIAL_GREEN, loaded.strategy());
        assertFalse(repository.showPickupDistanceIndicator());
        assertTrue(repository.showPickupDistance());
        assertTrue(preferences.getBoolean("monitoring_enabled", false));
    }

    @Test public void rejectsInvalidPickupThresholdsWithoutPersistingThem() {
        MemoryPreferences preferences = new MemoryPreferences();
        ConfigRepository repository = new ConfigRepository(preferences);
        ThresholdConfig invalid = new ThresholdConfig(1.4, 1.8, 30, 40, 4.3, 4.9,
                true, true, true, ClassificationStrategy.WORST_ENABLED,
                5.0, 4.0, true);

        assertFalse(repository.saveThresholds(invalid));
        assertEquals(3.0, repository.loadThresholds().pickupDistanceGreenUpTo(), 0.0);
        assertEquals(5.0, repository.loadThresholds().pickupDistanceRedAbove(), 0.0);
    }

    private static final class MemoryPreferences implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(values); }
        @Override public String getString(String key, String defValue) {
            Object value = values.get(key);
            return value instanceof String ? (String) value : defValue;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> defValues) {
            Object value = values.get(key);
            return value instanceof Set<?> ? (Set<String>) value : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object value = values.get(key);
            return value instanceof Integer ? (Integer) value : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object value = values.get(key);
            return value instanceof Long ? (Long) value : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object value = values.get(key);
            return value instanceof Float ? (Float) value : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object value = values.get(key);
            return value instanceof Boolean ? (Boolean) value : defValue;
        }
        @Override public boolean contains(String key) { return values.containsKey(key); }
        @Override public Editor edit() { return new MemoryEditor(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }

        private final class MemoryEditor implements Editor {
            private final Map<String, Object> updates = new HashMap<>();
            private boolean clear;

            @Override public Editor putString(String key, String value) { updates.put(key, value); return this; }
            @Override public Editor putStringSet(String key, Set<String> values) { updates.put(key, values); return this; }
            @Override public Editor putInt(String key, int value) { updates.put(key, value); return this; }
            @Override public Editor putLong(String key, long value) { updates.put(key, value); return this; }
            @Override public Editor putFloat(String key, float value) { updates.put(key, value); return this; }
            @Override public Editor putBoolean(String key, boolean value) { updates.put(key, value); return this; }
            @Override public Editor remove(String key) { updates.put(key, this); return this; }
            @Override public Editor clear() { clear = true; return this; }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clear) values.clear();
                for (Map.Entry<String, Object> entry : updates.entrySet()) {
                    if (entry.getValue() == this) values.remove(entry.getKey());
                    else values.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }
}
