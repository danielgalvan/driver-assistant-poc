package com.driverassistant.ui;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import androidx.appcompat.app.AppCompatActivity;

import com.driverassistant.R;
import com.driverassistant.BuildConfig;
import com.driverassistant.service.UberAccessibilityService;
import com.driverassistant.calculator.ClassificationService;
import com.driverassistant.calculator.ProfitabilityCalculator;
import com.driverassistant.config.ConfigRepository;
import com.driverassistant.domain.ClassificationResult;
import com.driverassistant.domain.Indicator;
import com.driverassistant.domain.IndicatorResult;
import com.driverassistant.domain.RideMetrics;
import com.driverassistant.domain.Signal;
import com.driverassistant.domain.TripOffer;
import com.driverassistant.lifecycle.MonitoringReadiness;
import com.driverassistant.lifecycle.MonitoringActivationPolicy;
import com.driverassistant.lifecycle.AccessibilityServiceWatchdog;
import com.driverassistant.lifecycle.PreparationContinuation;
import com.driverassistant.util.DiagnosticLogStore;
import com.driverassistant.util.DiagnosticCaptureStore;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.button.MaterialButton;

import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.util.List;
import java.util.Locale;
import java.util.Date;
import java.text.SimpleDateFormat;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends AppCompatActivity {
    private static final ExecutorService CAPTURE_EXPORT_EXECUTOR = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ConfigRepository config;
    private DiagnosticCaptureStore captureStore;
    private TextView accessibilityStatus;
    private TextView permissionStatus;
    private TextView monitoringStatus;
    private MaterialButton toggleMonitoringButton;
    private TextView preparationStatus;
    private MaterialButton prepareForTestButton;
    private TextView uberStatus;
    private TextView uberSeenStatus;
    private TextView lastUberEventStatus;
    private TextView activeOfferStatus;
    private TextView overlayStatus;
    private TextView offerCount;
    private TextView incompleteOfferCount;
    private TextView lastOffer;
    private TextView recentEvents;
    private TextView captureStatus;
    private TextView captureModesStatus;
    private TextView captureModeWarning;
    private TextView captureDisclosure;
    private MaterialButton captureStartButton;
    private MaterialButton captureStopButton;
    private MaterialButton captureExportButton;
    private MaterialButton captureLimitButton;
    private boolean captureExportInProgress;
    private PreparationContinuation preparationContinuation = new PreparationContinuation();
    private MaterialCardView simulationCard;
    private LinearLayout simulationContent;
    private TextView healthStatus;
    private TextView batteryOptimizationStatus;

    private final Runnable accessibilityReconnectCheck = new Runnable() {
        @Override public void run() {
            if (!preparationContinuation.pending()) return;
            if (isAccessibilityServiceEnabled() && UberAccessibilityService.isBound()
                    && UberAccessibilityService.healthState() == AccessibilityServiceWatchdog.State.OPERATIONAL) {
                preparationContinuation.complete();
                completePreparation();
                return;
            }
            int attempts = preparationContinuation.recordReconnectCheck();
            if (attempts < 60) {
                handler.postDelayed(this, 500);
                return;
            }
            preparationContinuation.cancel();
            refreshScreen();
            Toast.makeText(MainActivity.this, R.string.prepare_service_still_disconnected,
                    Toast.LENGTH_LONG).show();
        }
    };

    private final Runnable refreshTask = new Runnable() {
        @Override public void run() {
            refreshScreen();
            handler.postDelayed(this, 1_500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            preparationContinuation = new PreparationContinuation(new PreparationContinuation.Snapshot(
                    savedInstanceState.getBoolean("prepare_after_accessibility_settings", false),
                    savedInstanceState.getInt("accessibility_reconnect_attempts", 0),
                    savedInstanceState.getBoolean("preparation_awaiting_health", false)));
        }
        setContentView(R.layout.activity_main);
        config = new ConfigRepository(this);
        captureStore = DiagnosticCaptureStore.get(this);

        accessibilityStatus = findViewById(R.id.accessibility_status);
        permissionStatus = findViewById(R.id.permission_status);
        healthStatus = findViewById(R.id.service_health_status);
        batteryOptimizationStatus = findViewById(R.id.battery_optimization_status);
        monitoringStatus = findViewById(R.id.monitoring_status);
        toggleMonitoringButton = findViewById(R.id.toggle_monitoring_button);
        preparationStatus = findViewById(R.id.preparation_status);
        prepareForTestButton = findViewById(R.id.prepare_for_test_button);
        uberStatus = findViewById(R.id.uber_status);
        uberSeenStatus = findViewById(R.id.uber_seen_status);
        lastUberEventStatus = findViewById(R.id.last_uber_event_status);
        activeOfferStatus = findViewById(R.id.active_offer_status);
        overlayStatus = findViewById(R.id.overlay_status);
        offerCount = findViewById(R.id.offer_count);
        incompleteOfferCount = findViewById(R.id.incomplete_offer_count);
        lastOffer = findViewById(R.id.last_offer);
        recentEvents = findViewById(R.id.recent_events);
        captureStatus = findViewById(R.id.capture_status);
        captureModesStatus = findViewById(R.id.capture_modes_status);
        captureModeWarning = findViewById(R.id.capture_mode_warning);
        captureDisclosure = findViewById(R.id.capture_disclosure);
        captureStartButton = findViewById(R.id.capture_start_button);
        captureStopButton = findViewById(R.id.capture_stop_button);
        captureExportButton = findViewById(R.id.capture_export_button);
        captureLimitButton = findViewById(R.id.capture_limit_button);
        simulationCard = findViewById(R.id.simulation_card);
        simulationContent = findViewById(R.id.simulation_content);

        findViewById(R.id.open_accessibility_button).setOnClickListener(view ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        toggleMonitoringButton.setOnClickListener(view -> toggleMonitoring());
        prepareForTestButton.setOnClickListener(view -> prepareForTest());
        findViewById(R.id.settings_button).setOnClickListener(view ->
                startActivity(new Intent(this, SettingsActivity.class)));
        findViewById(R.id.simulate_button).setOnClickListener(view -> runSimulation());
        findViewById(R.id.test_overlay_button).setOnClickListener(view -> chooseOverlayScenario());
        findViewById(R.id.export_button).setOnClickListener(view -> exportLogs());
        findViewById(R.id.clear_diagnostics_button).setOnClickListener(view -> clearDiagnostics());
        captureStartButton.setOnClickListener(view -> startCapture());
        captureStopButton.setOnClickListener(view -> stopCapture());
        captureExportButton.setOnClickListener(view -> exportCapture());
        captureLimitButton.setOnClickListener(view -> chooseCaptureLimit());
        refreshCaptureStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refreshTask);
        handler.post(refreshTask);
        if (preparationContinuation.pending()) {
            handler.removeCallbacks(accessibilityReconnectCheck);
            handler.postDelayed(accessibilityReconnectCheck, 400);
        }
    }

    @Override protected void onPause() {
        handler.removeCallbacks(refreshTask);
        handler.removeCallbacks(accessibilityReconnectCheck);
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        PreparationContinuation.Snapshot snapshot = preparationContinuation.snapshot();
        outState.putBoolean("prepare_after_accessibility_settings", snapshot.pending());
        outState.putInt("accessibility_reconnect_attempts", snapshot.reconnectAttempts());
        outState.putBoolean("preparation_awaiting_health", snapshot.awaitingHealth());
        super.onSaveInstanceState(outState);
    }

    private void refreshScreen() {
        boolean enabledInSettings = isAccessibilityServiceEnabled();
        boolean serviceConnected = UberAccessibilityService.isBound();
        AccessibilityServiceWatchdog.State health = enabledInSettings
                ? UberAccessibilityService.healthState() : AccessibilityServiceWatchdog.State.DISABLED;
        boolean monitoring = config.monitoringEnabled();

        accessibilityStatus.setText(getString(R.string.status_accessibility,
                serviceConnected ? getString(R.string.yes) : getString(R.string.no)));
        permissionStatus.setText(getString(R.string.permission_status,
                enabledInSettings ? getString(R.string.enabled) : getString(R.string.disabled)));
        boolean internallyOperational = health == AccessibilityServiceWatchdog.State.OPERATIONAL;
        String monitoringLabel = monitoring
                ? serviceConnected && internallyOperational ? getString(R.string.enabled)
                : getString(R.string.monitoring_not_operational)
                : getString(R.string.disabled);
        monitoringStatus.setText(getString(R.string.status_monitoring, monitoringLabel));
        monitoringStatus.setTextColor(getColor(monitoring
                ? serviceConnected && internallyOperational ? R.color.signal_green : R.color.signal_red
                : R.color.brand_primary_dark));
        monitoringStatus.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        int monitoringButtonLabel = monitoring
                ? serviceConnected ? R.string.monitoring_stop_button : R.string.monitoring_stop_button_disconnected
                : R.string.monitoring_start_button;
        toggleMonitoringButton.setText(monitoringButtonLabel);
        toggleMonitoringButton.setContentDescription(getString(monitoring
                ? monitoringButtonLabel : R.string.monitoring_start_button));
        toggleMonitoringButton.setBackgroundTintList(ColorStateList.valueOf(getColor(
                monitoring ? R.color.signal_red : R.color.action_green)));
        toggleMonitoringButton.setTextColor(getColor(android.R.color.white));
        MonitoringReadiness.Blocker readiness = currentReadiness(enabledInSettings, serviceConnected, health);
        preparationStatus.setText(readinessMessage(readiness));
        preparationStatus.setTextColor(getColor(readiness == MonitoringReadiness.Blocker.READY
                ? R.color.signal_green : R.color.signal_red));
        prepareForTestButton.setText(readiness == MonitoringReadiness.Blocker.READY
                ? R.string.prepare_for_test_ready : R.string.prepare_for_test);
        healthStatus.setText(getString(R.string.service_health_status, getString(healthMessage(health))));
        healthStatus.setTextColor(getColor(internallyOperational ? R.color.signal_green : R.color.signal_red));
        Boolean ignoringBatteryOptimizations = null;
        try {
            PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
            if (powerManager != null) {
                ignoringBatteryOptimizations = powerManager.isIgnoringBatteryOptimizations(getPackageName());
            }
        } catch (RuntimeException ignored) { }
        batteryOptimizationStatus.setText(getString(R.string.battery_optimization_status,
                getString(ignoringBatteryOptimizations == null ? R.string.battery_optimization_unavailable
                        : ignoringBatteryOptimizations ? R.string.battery_optimization_exempt
                        : R.string.battery_optimization_standard)));
        uberSeenStatus.setText(getString(R.string.uber_seen_before,
                DiagnosticLogStore.uberDetected(this) ? getString(R.string.yes) : getString(R.string.no)));
        uberStatus.setText(getString(R.string.uber_foreground,
                UberAccessibilityService.isUberForeground() ? getString(R.string.yes) : getString(R.string.no)));
        String lastUberEventValue = DiagnosticLogStore.lastUberEvent(this);
        lastUberEventStatus.setText(getString(R.string.last_uber_event,
                lastUberEventValue == null ? getString(R.string.none_yet) : lastUberEventValue));
        activeOfferStatus.setText(getString(R.string.active_offer_status,
                UberAccessibilityService.hasActiveOffer() ? getString(R.string.yes) : getString(R.string.no)));
        overlayStatus.setText(getString(R.string.status_overlay,
                UberAccessibilityService.isOverlayVisible() ? getString(R.string.enabled) : getString(R.string.disabled),
                config.overlayEnabled() ? getString(R.string.enabled) : getString(R.string.disabled)));
        offerCount.setText(getString(R.string.detected_offers, DiagnosticLogStore.offerCount(this)));
        incompleteOfferCount.setText(getString(R.string.incomplete_offers, DiagnosticLogStore.incompleteOfferCount(this)));
        String summary = DiagnosticLogStore.lastOffer(this);
        lastOffer.setText(getString(R.string.last_offer, summary == null ? getString(R.string.none_yet) : summary));

        List<String> events = DiagnosticLogStore.events(this);
        StringBuilder visibleEvents = new StringBuilder(getString(R.string.recent_events));
        int count = Math.min(5, events.size());
        for (int index = 0; index < count; index++) visibleEvents.append("\n").append(events.get(index));
        if (count == 0) visibleEvents.append("\n—");
        recentEvents.setText(visibleEvents.toString());
        if (preparationContinuation.awaitingHealth()) {
            if (readiness == MonitoringReadiness.Blocker.READY) {
                preparationContinuation.clearAwaitingHealth();
                recordPreparationCompleted();
                Toast.makeText(this, R.string.prepare_completed, Toast.LENGTH_LONG).show();
            } else if (readiness == MonitoringReadiness.Blocker.ACCESSIBILITY_NOT_ENABLED
                    || readiness == MonitoringReadiness.Blocker.ACCESSIBILITY_NOT_CONNECTED
                    || readiness == MonitoringReadiness.Blocker.PROCESSING_INTERRUPTED
                    || readiness == MonitoringReadiness.Blocker.MANUAL_RECOVERY_REQUIRED) {
                preparationContinuation.clearAwaitingHealth();
                DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_BLOCKED",
                        "reason=health_did_not_recover; blocker=" + readiness.name());
            }
        }
        refreshCaptureStatus();
    }

    private void refreshCaptureStatus() {
        DiagnosticCaptureStore.Status status = captureStore.status();
        String reason = status.stopReason() == null ? "—" : status.stopReason();
        String eventCount = getResources().getQuantityString(R.plurals.capture_event_count,
                (int) status.eventCount(), status.eventCount());
        captureStatus.setText(getString(status.active() ? R.string.capture_status_active : R.string.capture_status_inactive,
                eventCount, status.usedMegabytes(), status.limitMegabytes(),
                status.active() ? getString(R.string.capture_running) : reason));
        boolean monitoring = config.monitoringEnabled();
        captureModesStatus.setText(getString(R.string.capture_modes_status,
                status.active() ? getString(R.string.enabled) : getString(R.string.disabled),
                monitoring ? getString(R.string.enabled) : getString(R.string.disabled),
                config.overlayEnabled() ? getString(R.string.enabled) : getString(R.string.disabled)));
        captureModesStatus.setTextColor(getColor(monitoring ? R.color.signal_green : R.color.signal_red));
        captureModeWarning.setVisibility(status.active() && !monitoring ? View.VISIBLE : View.GONE);
        captureDisclosure.setText(getString(R.string.capture_disclosure, status.configuredLimitMb()));
        captureLimitButton.setText(getString(R.string.capture_limit, status.configuredLimitMb()));
        captureStartButton.setEnabled(!status.active());
        captureStopButton.setEnabled(status.active());
        captureExportButton.setEnabled(!status.active() && status.bytes() > 0 && !captureExportInProgress);
    }

    private void startCapture() {
        if (!ensureAccessibilityServiceReady()) return;
        if (!config.monitoringEnabled()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.capture_title)
                    .setMessage(R.string.capture_monitoring_off_dialog)
                    .setPositiveButton(R.string.capture_start_anyway, (dialog, which) -> startCaptureNow())
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        startCaptureNow();
    }

    private void startCaptureNow() {
        if (captureStore.startCapture()) {
            captureStore.record("MODE_STATE", DiagnosticCaptureStore.object(
                    "reason", "capture_started",
                    "accessibility_service_connected", UberAccessibilityService.isBound(),
                    "monitoring_enabled", config.monitoringEnabled(),
                    "overlay_configured", config.overlayEnabled()));
            recordCaptureSessionContext();
            Toast.makeText(this, R.string.capture_started, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, R.string.capture_start_failed, Toast.LENGTH_LONG).show();
        }
        refreshCaptureStatus();
    }

    private void stopCapture() {
        captureStore.stopCapture("manual_from_ui");
        Toast.makeText(this, R.string.capture_stopped, Toast.LENGTH_SHORT).show();
        refreshCaptureStatus();
    }

    private void chooseCaptureLimit() {
        String[] choices = {"10 MB", "25 MB", "50 MB", "100 MB"};
        int current = switch (captureStore.storageLimitMb()) {
            case 10 -> 0;
            case 25 -> 1;
            case 100 -> 3;
            default -> 2;
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.capture_limit_title)
                .setSingleChoiceItems(choices, current, (dialog, which) -> {
                    int[] limits = {10, 25, 50, 100};
                    captureStore.setStorageLimitMb(limits[which]);
                    refreshCaptureStatus();
                    dialog.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void exportCapture() {
        if (captureStore.isActive()) {
            Toast.makeText(this, R.string.capture_export_stop_first, Toast.LENGTH_LONG).show();
            return;
        }
        if (captureExportInProgress) return;
        captureExportInProgress = true;
        refreshCaptureStatus();
        CAPTURE_EXPORT_EXECUTOR.execute(() -> {
            Uri uri = null;
            try {
                String name = "driver-assistant-diagnostic-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
                        .format(new Date()) + ".zip";
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Driver Assistant");
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IllegalStateException("Destino de download indisponível");
                try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                    if (output == null) throw new IllegalStateException("Arquivo de exportação indisponível");
                    captureStore.exportZip(output);
                }
                ContentValues published = new ContentValues();
                published.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(uri, published, null, null);
                runOnUiThread(() -> {
                    captureExportInProgress = false;
                    refreshCaptureStatus();
                    Toast.makeText(this, R.string.capture_export_saved, Toast.LENGTH_LONG).show();
                });
            } catch (Exception failure) {
                if (uri != null) getContentResolver().delete(uri, null, null);
                runOnUiThread(() -> {
                    captureExportInProgress = false;
                    refreshCaptureStatus();
                    Toast.makeText(this, R.string.capture_export_failed, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private boolean isAccessibilityServiceEnabled() {
        int accessibilityEnabled = Settings.Secure.getInt(getContentResolver(),
                Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        if (accessibilityEnabled != 1) return false;
        String enabledServices = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabledServices)) return false;

        ComponentName target = new ComponentName(this, UberAccessibilityService.class);
        String expected = target.flattenToString();
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(enabledServices);
        while (splitter.hasNext()) {
            String component = splitter.next();
            if (expected.equalsIgnoreCase(component)
                    || component.toLowerCase(Locale.ROOT).contains(UberAccessibilityService.class.getName().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private void toggleMonitoring() {
        boolean enabled = !config.monitoringEnabled();
        if (enabled && !ensureAccessibilityServiceReady()) return;
        config.setMonitoringEnabled(enabled);
        UberAccessibilityService.updateMonitoring(enabled);
        refreshScreen();
    }

    private void prepareForTest() {
        MonitoringReadiness.Blocker readiness = currentReadiness(
                isAccessibilityServiceEnabled(), UberAccessibilityService.isBound(),
                currentServiceHealth());
        if (readiness == MonitoringReadiness.Blocker.ACCESSIBILITY_NOT_ENABLED
                || readiness == MonitoringReadiness.Blocker.ACCESSIBILITY_NOT_CONNECTED
                || readiness == MonitoringReadiness.Blocker.PROCESSING_INTERRUPTED
                || readiness == MonitoringReadiness.Blocker.MANUAL_RECOVERY_REQUIRED) {
            var blockedDetails = DiagnosticCaptureStore.object(
                    "blocker", readiness.name(),
                    "accessibility_enabled", isAccessibilityServiceEnabled(),
                    "accessibility_service_connected", UberAccessibilityService.isBound(),
                    "service_health", currentServiceHealth().name());
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_BLOCKED",
                    blockedDetails.toString());
            captureStore.record("PREPARATION_BLOCKED", blockedDetails);
            showAccessibilityRecovery(readiness);
            return;
        }
        if (readiness == MonitoringReadiness.Blocker.SERVICE_INITIALIZING
                || readiness == MonitoringReadiness.Blocker.SERVICE_DEGRADED
                || readiness == MonitoringReadiness.Blocker.SERVICE_RECOVERING) {
            String health = currentServiceHealth().name();
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_BLOCKED",
                    "service_health=" + health + "; reason=internal_health_not_ready");
            captureStore.record("PREPARATION_BLOCKED", DiagnosticCaptureStore.object(
                    "blocker", readiness.name(), "service_health", health));
            refreshScreen();
            Toast.makeText(this, R.string.prepare_wait_health, Toast.LENGTH_LONG).show();
            return;
        }
        completePreparation();
    }

    private void showAccessibilityRecovery(MonitoringReadiness.Blocker blocker) {
        int message = switch (blocker) {
            case ACCESSIBILITY_NOT_ENABLED -> R.string.prepare_accessibility_disabled_message;
            case PROCESSING_INTERRUPTED, MANUAL_RECOVERY_REQUIRED -> R.string.prepare_processing_interrupted_message;
            default -> R.string.prepare_service_disconnected_message;
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.prepare_accessibility_title)
                .setMessage(message)
                .setPositiveButton(R.string.open_accessibility, (dialog, which) -> {
                    preparationContinuation.begin();
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                })
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> {
                    preparationContinuation.cancel();
                    handler.removeCallbacks(accessibilityReconnectCheck);
                })
                .setOnCancelListener(dialog -> {
                    preparationContinuation.cancel();
                    handler.removeCallbacks(accessibilityReconnectCheck);
                })
                .show();
    }

    private void completePreparation() {
        if (!isAccessibilityServiceEnabled() || !UberAccessibilityService.isBound()
                || currentServiceHealth() != AccessibilityServiceWatchdog.State.OPERATIONAL) {
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_BLOCKED",
                    "reason=service_not_operational; service_health=" + currentServiceHealth().name());
            refreshScreen();
            return;
        }
        boolean captureWasActive = captureStore.status().active();
        if (!captureWasActive && !captureStore.startCapture()) {
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_BLOCKED",
                    "reason=diagnostic_session_could_not_start");
            Toast.makeText(this, R.string.capture_start_failed, Toast.LENGTH_LONG).show();
            refreshScreen();
            return;
        }

        boolean monitoringChanged = !config.monitoringEnabled();
        boolean overlayChanged = !config.overlayEnabled();
        config.setMonitoringEnabled(true);
        config.setOverlayEnabled(true);
        config.setDetailedDiagnosticsEnabled(true);
        if (overlayChanged) UberAccessibilityService.refreshOverlayConfiguration();
        if (monitoringChanged) UberAccessibilityService.updateMonitoring(true);

        if (!captureWasActive) recordCaptureSessionContext();

        preparationContinuation.awaitHealth();
        var preparationStartedDetails = DiagnosticCaptureStore.object(
                "monitoring_enabled", config.monitoringEnabled(),
                "overlay_enabled", config.overlayEnabled(),
                "diagnostic_capture_active", captureStore.status().active(),
                "service_health", currentServiceHealth().name(),
                "capture_strategy", config.offerCaptureStrategy().name());
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_STARTED",
                preparationStartedDetails.toString());
        captureStore.record("PREPARATION_STARTED", preparationStartedDetails);
        refreshScreen();
    }

    private void recordPreparationCompleted() {
        var details = DiagnosticCaptureStore.object(
                "accessibility_enabled", true,
                "accessibility_service_connected", UberAccessibilityService.isBound(),
                "service_health", currentServiceHealth().name(),
                "monitoring_enabled", config.monitoringEnabled(),
                "overlay_enabled", config.overlayEnabled(),
                "diagnostic_capture_active", captureStore.status().active(),
                "detailed_diagnostics_enabled", config.detailedDiagnosticsEnabled(),
                "capture_strategy", config.offerCaptureStrategy().name(),
                "overlay_duration_seconds", config.overlayDurationSeconds());
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "PREPARATION_COMPLETED", details.toString());
        captureStore.record("PREPARATION_COMPLETED", details);
    }

    private MonitoringReadiness.Blocker currentReadiness(boolean accessibilityEnabled,
                                                          boolean serviceConnected,
                                                          AccessibilityServiceWatchdog.State health) {
        return MonitoringReadiness.evaluate(accessibilityEnabled, serviceConnected, health,
                config.monitoringEnabled(), config.overlayEnabled(), captureStore.status().active(),
                config.detailedDiagnosticsEnabled());
    }

    private AccessibilityServiceWatchdog.State currentServiceHealth() {
        return isAccessibilityServiceEnabled() ? UberAccessibilityService.healthState()
                : AccessibilityServiceWatchdog.State.DISABLED;
    }

    private int readinessMessage(MonitoringReadiness.Blocker blocker) {
        return switch (blocker) {
            case READY -> R.string.prepare_status_ready;
            case ACCESSIBILITY_NOT_ENABLED -> R.string.prepare_status_accessibility_disabled;
            case ACCESSIBILITY_NOT_CONNECTED -> R.string.prepare_status_service_disconnected;
            case SERVICE_INITIALIZING -> R.string.prepare_status_service_initializing;
            case PROCESSING_INTERRUPTED -> R.string.prepare_status_processing_interrupted;
            case SERVICE_DEGRADED -> R.string.prepare_status_service_degraded;
            case SERVICE_RECOVERING -> R.string.prepare_status_service_recovering;
            case MANUAL_RECOVERY_REQUIRED -> R.string.prepare_status_manual_recovery_required;
            case MONITORING_DISABLED -> R.string.prepare_status_monitoring_disabled;
            case OVERLAY_DISABLED -> R.string.prepare_status_overlay_disabled;
            case DIAGNOSTICS_INACTIVE -> R.string.prepare_status_diagnostics_inactive;
            case DETAILED_DIAGNOSTICS_DISABLED -> R.string.prepare_status_detailed_diagnostics_disabled;
        };
    }

    private int healthMessage(AccessibilityServiceWatchdog.State state) {
        return switch (state) {
            case DISABLED -> R.string.health_disabled;
            case DISCONNECTED -> R.string.health_disconnected;
            case INITIALIZING -> R.string.health_initializing;
            case OPERATIONAL -> R.string.health_operational;
            case DEGRADED -> R.string.health_degraded;
            case STALLED -> R.string.health_stalled;
            case RECOVERING -> R.string.health_recovering;
            case MANUAL_RECOVERY_REQUIRED -> R.string.health_manual_recovery_required;
        };
    }

    private void recordCaptureSessionContext() {
        var thresholds = config.loadThresholds();
        captureStore.record("SESSION_CONTEXT", DiagnosticCaptureStore.object(
                "app_version", BuildConfig.VERSION_NAME, "version_code", BuildConfig.VERSION_CODE,
                "android_api", Build.VERSION.SDK_INT,
                "capture_strategy", config.offerCaptureStrategy().name(),
                "monitoring_enabled", config.monitoringEnabled(),
                "overlay_enabled", config.overlayEnabled(),
                "detailed_diagnostics_enabled", config.detailedDiagnosticsEnabled(),
                "overlay_duration_seconds", config.overlayDurationSeconds(),
                "overlay_position", config.overlayPosition(),
                "offer_disappearance_tolerance_ms", config.offerDisappearanceToleranceMillis(),
                "classification_strategy", thresholds.strategy().name(),
                "per_km_enabled", thresholds.perKmEnabled(), "per_km_red_below", thresholds.perKmRedBelow(),
                "per_km_green_from", thresholds.perKmGreenFrom(),
                "per_hour_enabled", thresholds.perHourEnabled(), "per_hour_red_below", thresholds.perHourRedBelow(),
                "per_hour_green_from", thresholds.perHourGreenFrom(),
                "rating_enabled", thresholds.ratingEnabled(), "rating_red_below", thresholds.ratingRedBelow(),
                "rating_green_from", thresholds.ratingGreenFrom()));
    }

    private boolean ensureAccessibilityServiceReady() {
        AccessibilityServiceWatchdog.State health = currentServiceHealth();
        MonitoringActivationPolicy.BlockReason reason = MonitoringActivationPolicy.evaluate(
                isAccessibilityServiceEnabled(), UberAccessibilityService.isConnected());
        if (reason == MonitoringActivationPolicy.BlockReason.NONE
                && health == AccessibilityServiceWatchdog.State.OPERATIONAL) return true;

        int message = !isAccessibilityServiceEnabled()
                ? R.string.accessibility_disabled_message
                : switch (health) {
                    case STALLED, MANUAL_RECOVERY_REQUIRED -> R.string.prepare_processing_interrupted_message;
                    case INITIALIZING, RECOVERING, DEGRADED -> R.string.prepare_wait_health;
                    default -> R.string.accessibility_service_not_connected_message;
                };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.accessibility_required_title)
                .setMessage(message)
                .setPositiveButton(R.string.open_accessibility,
                        (dialog, which) -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        return false;
    }

    private void runSimulation() {
        var thresholds = config.loadThresholds();
        double amount = Math.max(thresholds.perKmGreenFrom() * 6.0,
                thresholds.perHourGreenFrom() * 0.5);
        TripOffer sample = new TripOffer(amount, "Exemplo simulado", 4.70,
                1.50, 8.0, 4.50, 22.0);
        RideMetrics metrics = new ProfitabilityCalculator().calculate(sample);
        ClassificationResult classification = new ClassificationService().classify(
                metrics, sample.passengerRating(), sample.pickupDistanceKm(), thresholds);

        simulationContent.removeAllViews();
        addOfferAmount(money(sample.offeredAmount()));
        addIndicatorRow(getString(R.string.offer_per_km), classification.indicators().get(Indicator.EARNINGS_PER_KM));
        addIndicatorRow(getString(R.string.offer_per_hour), classification.indicators().get(Indicator.EARNINGS_PER_HOUR));
        addIndicatorRow(getString(R.string.offer_rating), classification.indicators().get(Indicator.PASSENGER_RATING));
        addIndicatorRow(getString(R.string.offer_pickup_distance),
                classification.indicators().get(Indicator.PICKUP_DISTANCE));
        addMetricRow(getString(R.string.offer_total_distance), distance(metrics.totalDistanceKm()));
        addMetricRow(getString(R.string.offer_total_time), duration(metrics.totalDurationMinutes()));
        if (classification.individualOnly()) {
            String label = getString(R.string.individual_only);
            if (classification.incomplete()) label += " · " + getString(R.string.incomplete);
            addOverallRow(label, getString(R.string.unknown), Signal.UNKNOWN);
        } else {
            String overall = classification.incomplete() ? getString(R.string.incomplete)
                    : signalName(classification.overallSignal());
            addOverallRow(getString(R.string.offer_general), overall,
                    classification.incomplete() ? Signal.UNKNOWN : classification.overallSignal());
        }
        simulationCard.setVisibility(View.VISIBLE);
        DiagnosticLogStore.record(this, "DA_CALCULATOR", "SIMULATION_RUN", "source=button");
    }

    private void addOfferAmount(String amount) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(13), dp(11), dp(13), dp(11));
        card.setBackground(roundedBackground(getColor(R.color.brand_secondary), getColor(R.color.brand_secondary), 12));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.bottomMargin = dp(8);
        simulationContent.addView(card, cardParams);

        TextView label = new TextView(this);
        label.setText(getString(R.string.offer_amount));
        label.setTextColor(getColor(R.color.brand_primary_dark));
        label.setTextSize(12);
        card.addView(label);

        TextView value = new TextView(this);
        value.setText(amount);
        value.setTextColor(getColor(R.color.brand_primary_dark));
        value.setTextSize(22);
        value.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(value);
    }

    private void addIndicatorRow(String label, IndicatorResult item) {
        boolean enabled = item != null && item.enabled();
        String value = !enabled ? getString(R.string.disabled)
                : item.value() == null ? getString(R.string.unknown)
                : item.indicator() == Indicator.PASSENGER_RATING ? decimal(item.value()) : money(item.value());
        Signal signal = enabled ? item.signal() : Signal.UNKNOWN;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(roundedBackground(getColor(R.color.surface_soft), getColor(R.color.surface_border), 12));
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = dp(7);
        simulationContent.addView(row, rowParams);

        LinearLayout valueLine = new LinearLayout(this);
        valueLine.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(valueLine, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText(label);
        title.setTextColor(getColor(R.color.ink_secondary));
        title.setTextSize(13);
        valueLine.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView amount = new TextView(this);
        amount.setText(value);
        amount.setTextColor(getColor(R.color.ink));
        amount.setTextSize(15);
        amount.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        valueLine.addView(amount);

        TextView status = statusChip(enabled ? signalName(signal) : getString(R.string.disabled), signal);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statusParams.topMargin = dp(7);
        statusParams.gravity = Gravity.END;
        row.addView(status, statusParams);
    }

    private void addMetricRow(String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(9), dp(2), dp(9));
        simulationContent.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText(label);
        title.setTextColor(getColor(R.color.ink_secondary));
        title.setTextSize(13);
        row.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        TextView amount = new TextView(this);
        amount.setText(value);
        amount.setTextColor(getColor(R.color.ink));
        amount.setTextSize(13);
        amount.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        row.addView(amount);
    }

    private void addOverallRow(String title, String result, Signal signal) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        row.setBackground(roundedBackground(signalSoftColor(signal), signalSoftColor(signal), 12));
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(7);
        simulationContent.addView(row, rowParams);

        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(getColor(R.color.ink));
        label.setTextSize(13);
        label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        row.addView(label, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row.addView(statusChip(result, signal));
    }

    private TextView statusChip(String text, Signal signal) {
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextColor(signalColor(signal));
        chip.setTextSize(12);
        chip.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(10), dp(6), dp(10), dp(6));
        chip.setBackground(roundedBackground(signalSoftColor(signal), signalSoftColor(signal), 24));
        return chip;
    }

    private GradientDrawable roundedBackground(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fillColor);
        background.setCornerRadius(dp(radiusDp));
        if (fillColor != strokeColor) background.setStroke(dp(1), strokeColor);
        return background;
    }

    private int signalColor(Signal signal) {
        return getColor(switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED -> R.color.signal_red;
            case YELLOW -> R.color.signal_yellow;
            case GREEN -> R.color.signal_green;
            case UNKNOWN -> R.color.signal_unknown;
        });
    }

    private int signalSoftColor(Signal signal) {
        return getColor(switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED -> R.color.signal_red_soft;
            case YELLOW -> R.color.signal_yellow_soft;
            case GREEN -> R.color.signal_green_soft;
            case UNKNOWN -> R.color.signal_unknown_soft;
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private String signalName(Signal signal) {
        return switch (signal) {
            case RED -> "Vermelho";
            case YELLOW -> "Amarelo";
            case GREEN -> "Verde";
            case UNKNOWN -> getString(R.string.unknown);
        };
    }

    private void exportLogs() {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Driver Assistant — diagnóstico");
        send.putExtra(Intent.EXTRA_TEXT, DiagnosticLogStore.exportText(this));
        startActivity(Intent.createChooser(send, getString(R.string.logs_shared)));
    }

    private void chooseOverlayScenario() {
        String[] labels = getResources().getStringArray(R.array.overlay_simulation_labels);
        String[] values = getResources().getStringArray(R.array.overlay_simulation_values);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.overlay_simulation_title)
                .setItems(labels, (dialog, which) -> {
                    if (!UberAccessibilityService.previewOverlayScenario(values[which])) {
                        Toast.makeText(this, R.string.simulation_requires_service, Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void clearDiagnostics() {
        if (captureStore.isActive()) {
            Toast.makeText(this, R.string.capture_clear_active, Toast.LENGTH_LONG).show();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.clear_diagnostics)
                .setMessage(R.string.confirm_clear_diagnostics)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    captureStore.clearCapture(() -> {
                        DiagnosticLogStore.clear(this);
                        refreshScreen();
                        Toast.makeText(this, R.string.diagnostics_cleared, Toast.LENGTH_SHORT).show();
                    });
                })
                .show();
    }

    private String money(Double value) {
        return value == null ? getString(R.string.unknown)
                : String.format(Locale.forLanguageTag("pt-BR"), "R$ %.2f", value);
    }

    private String decimal(Double value) {
        return value == null ? getString(R.string.unknown)
                : String.format(Locale.forLanguageTag("pt-BR"), "%.2f", value);
    }

    private String distance(Double value) {
        return value == null ? getString(R.string.unknown)
                : String.format(Locale.forLanguageTag("pt-BR"), "%.1f km", value);
    }

    private String duration(Double value) {
        return value == null ? getString(R.string.unknown)
                : String.format(Locale.forLanguageTag("pt-BR"), "%.0f min", value);
    }
}
