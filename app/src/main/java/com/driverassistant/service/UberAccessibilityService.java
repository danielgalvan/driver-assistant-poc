package com.driverassistant.service;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Debug;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.driverassistant.accessibility.AccessibilityTreeReader;
import com.driverassistant.capture.AccessibilityOfferCaptureSource;
import com.driverassistant.capture.CaptureResultPolicy;
import com.driverassistant.capture.OfferCaptureCoordinator;
import com.driverassistant.capture.OfferCaptureStrategy;
import com.driverassistant.capture.OcrTextRecognizer;
import com.driverassistant.capture.ScreenshotOfferCaptureSource;
import com.driverassistant.capture.VisualOfferDetector;
import com.driverassistant.capture.UberForegroundPolicy;
import com.driverassistant.calculator.ClassificationService;
import com.driverassistant.calculator.ProfitabilityCalculator;
import com.driverassistant.config.ConfigRepository;
import com.driverassistant.config.ThresholdConfig;
import com.driverassistant.domain.ClassificationResult;
import com.driverassistant.domain.Indicator;
import com.driverassistant.domain.RideMetrics;
import com.driverassistant.domain.TripOffer;
import com.driverassistant.lifecycle.OfferLifecycleEvent;
import com.driverassistant.lifecycle.OfferLifecycleMachine;
import com.driverassistant.lifecycle.OfferLifecycleState;
import com.driverassistant.lifecycle.OverlayDisplayAuthorizationPolicy;
import com.driverassistant.lifecycle.AccessibilityServiceWatchdog;
import com.driverassistant.lifecycle.UberPageContextDetector;
import com.driverassistant.lifecycle.UberPageContextTracker;
import com.driverassistant.diagnostics.BoundedEventQueue;
import com.driverassistant.diagnostics.ForegroundPollPolicy;
import com.driverassistant.diagnostics.MonitoringCaptureGate;
import com.driverassistant.overlay.OverlayController;
import com.driverassistant.parser.AccessibilityNode;
import com.driverassistant.parser.OfferParseResult;
import com.driverassistant.parser.OfferContextEvidence;
import com.driverassistant.parser.OfferParser;
import com.driverassistant.util.DiagnosticLogStore;
import com.driverassistant.util.DiagnosticCaptureStore;
import com.driverassistant.diagnostics.DiagnosticTextSanitizer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Reads accessible content only from Uber Driver; foreign events are reduced to metadata. */
public final class UberAccessibilityService extends AccessibilityService {
    public static final String UBER_PACKAGE = "com.ubercab.driver";
    private static final int MAX_PENDING_SNAPSHOTS = 8;
    private static final int MAX_EVENT_CONTEXT_NODES = 64;
    private static final int MAX_POLL_NODES = 220;
    private static final int MAX_POLL_WINDOWS = 3;
    private static final long ANALYSIS_HEARTBEAT_INTERVAL_MILLIS = 5_000;
    private static final long WATCHDOG_INTERVAL_MILLIS = 10_000;
    private static final long RECOVERY_VERIFY_DELAY_MILLIS = 4_000;
    private static volatile boolean connected;
    private static volatile UberAccessibilityService activeService;
    private static volatile boolean everConnected;
    private static long nextSimulationSession = -1;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AccessibilityServiceWatchdog serviceWatchdog = new AccessibilityServiceWatchdog();
    private final AtomicLong connectedAt = new AtomicLong();
    private final AtomicLong lastInterruptedAt = new AtomicLong();
    private final AtomicLong lastAccessibilityEventAt = new AtomicLong();
    private final AtomicLong lastUberEventAt = new AtomicLong();
    private final AtomicLong lastAnalysisHeartbeatAt = new AtomicLong();
    private final AtomicLong lastParserProcessedAt = new AtomicLong();
    private final AtomicLong lastPollCompletedAt = new AtomicLong();
    private final AtomicLong lastScreenshotRequestedAt = new AtomicLong();
    private final AtomicLong lastScreenshotCompletedAt = new AtomicLong();
    private final AtomicLong lastOcrCompletedAt = new AtomicLong();
    private final AtomicLong activeOcrRequestId = new AtomicLong();
    private final AtomicLong ocrStartedAt = new AtomicLong();
    private final AtomicBoolean snapshotDrainScheduled = new AtomicBoolean();
    private final MonitoringCaptureGate monitoringCaptureGate = new MonitoringCaptureGate();
    private final ForegroundPollPolicy foregroundPollPolicy = new ForegroundPollPolicy();
    private final BoundedEventQueue<EventRequest> pendingSnapshots = new BoundedEventQueue<>(MAX_PENDING_SNAPSHOTS);
    private final Map<Integer, String> lastSnapshotFingerprints = new HashMap<>();
    private final AtomicBoolean pollRequestedSoon = new AtomicBoolean();
    private final Runnable foregroundWatch = new Runnable() {
        @Override public void run() { runForegroundPoll(); }
    };
    private final Runnable interruptRecovery = () -> recoverFromInterrupt("scheduled_recovery");
    private final OfferParser parser = new OfferParser();
    private final UberPageContextDetector pageContextDetector = new UberPageContextDetector();
    private final UberPageContextTracker pageContextTracker = new UberPageContextTracker();
    private final AccessibilityTreeReader treeReader = new AccessibilityTreeReader();
    private final OfferCaptureCoordinator captureCoordinator = new OfferCaptureCoordinator();
    private final VisualOfferDetector visualOfferDetector = new VisualOfferDetector();
    private final AtomicLong visualCaptureGeneration = new AtomicLong();
    private final AtomicLong visualCaptureSequence = new AtomicLong();
    private final AtomicLong overlayAuthorizationSequence = new AtomicLong();
    private final ProfitabilityCalculator calculator = new ProfitabilityCalculator();
    private final ClassificationService classificationService = new ClassificationService();
    private ConfigRepository config;
    private DiagnosticCaptureStore captureStore;
    private OverlayController overlay;
    private OfferLifecycleMachine lifecycle;
    private AccessibilityOfferCaptureSource accessibilityCaptureSource;
    private ScreenshotOfferCaptureSource screenshotCaptureSource;
    private OcrTextRecognizer ocrTextRecognizer;
    private HandlerThread analysisThread;
    private Handler analysisHandler;
    private volatile TripOffer activeOfferSnapshot;
    private volatile OfferContextEvidence activeOfferEvidence = OfferContextEvidence.none();
    private volatile UberPageContextDetector.Page uberPageContext = UberPageContextDetector.Page.UNKNOWN;
    private volatile long simulationEpoch;
    private volatile boolean paused;
    private volatile boolean shuttingDown;
    private volatile boolean initializing;
    private volatile AccessibilityServiceWatchdog.Health lastHealth;
    private volatile String lastHealthSignature;
    private volatile long lastHealthTransitionAt;
    private volatile long recoveryStartedAt;
    private volatile AccessibilityServiceWatchdog.Component recoveryComponent = AccessibilityServiceWatchdog.Component.NONE;
    private volatile boolean recoveryFromInterrupt;
    private volatile boolean manualRecoveryLogged;
    private long simulationSessionId;
    private final ConcurrentHashMap<String, Integer> externalEventCounts = new ConcurrentHashMap<>();
    private volatile long lastExternalSummaryAt;
    private long lastQueueOverflowDiagnosticAt;
    private int suppressedQueueOverflowDiagnostics;
    private volatile long lastPollStatusAt;
    private volatile long lastPollTimingAt;
    private volatile long lastPollStartedAt;
    private volatile boolean uberForegroundAuthorizationKnown;
    private volatile boolean uberForegroundAuthorized;
    private volatile boolean externalApplicationActive;
    private volatile long uberForegroundAuthorizationObservedAt;
    private volatile AuthorizedOfferOverlay authorizedOfferOverlay;
    private long lastPageSuppressionDiagnosticAt;
    private long lastRuntimeHealthAt;
    private String lastCaptureSessionId;
    private String lastParserDiagnosticFingerprint;
    private long lastParserDiagnosticAt;
    private String lastLifecycleDiagnosticFingerprint;
    private String lastVisualSuppressionReason;
    private long lastVisualSuppressionAt;
    private int suppressedVisualRequests;

    private final Runnable analysisHeartbeat = new Runnable() {
        @Override public void run() {
            if (paused || shuttingDown || !connected || config == null || !config.monitoringEnabled()) return;
            lastAnalysisHeartbeatAt.set(SystemClock.elapsedRealtime());
            Handler handler = analysisHandler;
            if (handler != null) handler.postDelayed(this, ANALYSIS_HEARTBEAT_INTERVAL_MILLIS);
        }
    };

    private final Runnable healthCheck = new Runnable() {
        @Override public void run() {
            if (shuttingDown || !connected || config == null || !config.monitoringEnabled()) return;
            AccessibilityServiceWatchdog.Health health = evaluateHealth(SystemClock.elapsedRealtime());
            recordHealthTransition(health);
            if (health.state() == AccessibilityServiceWatchdog.State.STALLED
                    || health.state() == AccessibilityServiceWatchdog.State.DEGRADED) {
                beginInternalRecovery(health, "health_watchdog");
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MILLIS);
        }
    };

    private final Runnable recoveryVerification = this::verifyRecovery;

    private static final class EventRequest {
        final int eventType;
        final long startedAt;
        final long captureStartedAt;
        final long captureFinishedAt;
        final long eventTimeUptimeMillis;
        final long eventAgeAtReceiptMillis;
        final boolean foregroundPoll;
        final boolean authoritativeWindowSnapshot;
        final boolean snapshotTruncated;
        final String snapshotOrigin;
        final String sourcePackage;
        final String eventClass;
        final String sourceCaptureError;
        final int windowId;
        final int windowType;
        final int windowLayer;
        final boolean windowActive;
        final boolean windowFocused;
        final int contentChangeTypes;
        final long authorizationToken;
        final List<AccessibilityNode> snapshot;

        EventRequest(int eventType, long startedAt, long captureStartedAt, long captureFinishedAt,
                     long eventTimeUptimeMillis, long eventAgeAtReceiptMillis, boolean foregroundPoll,
                     boolean authoritativeWindowSnapshot, boolean snapshotTruncated,
                     String snapshotOrigin, String sourcePackage,
                     String eventClass, String sourceCaptureError, int windowId, int windowType,
                     int windowLayer, boolean windowActive, boolean windowFocused, int contentChangeTypes,
                     long authorizationToken, List<AccessibilityNode> snapshot) {
            this.eventType = eventType;
            this.startedAt = startedAt;
            this.captureStartedAt = captureStartedAt;
            this.captureFinishedAt = captureFinishedAt;
            this.eventTimeUptimeMillis = eventTimeUptimeMillis;
            this.eventAgeAtReceiptMillis = eventAgeAtReceiptMillis;
            this.foregroundPoll = foregroundPoll;
            this.authoritativeWindowSnapshot = authoritativeWindowSnapshot;
            this.snapshotTruncated = snapshotTruncated;
            this.snapshotOrigin = snapshotOrigin;
            this.sourcePackage = sourcePackage;
            this.eventClass = eventClass;
            this.sourceCaptureError = sourceCaptureError;
            this.windowId = windowId;
            this.windowType = windowType;
            this.windowLayer = windowLayer;
            this.windowActive = windowActive;
            this.windowFocused = windowFocused;
            this.contentChangeTypes = contentChangeTypes;
            this.authorizationToken = authorizationToken;
            this.snapshot = snapshot == null ? List.of() : List.copyOf(snapshot);
        }

        int priority() {
            int snapshotPriority = snapshotRelevance(snapshot);
            if (snapshotPriority >= 5) return snapshotPriority;
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) return 4;
            if (eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    && contentChangeTypes != 0) return 3;
            if (UBER_PACKAGE.equals(sourcePackage)) return 2;
            return 0;
        }

        boolean protectedSnapshot() { return snapshotRelevance(snapshot) >= 5; }

        boolean isWindowTransition() {
            return eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED;
        }

        boolean isTextOrContentChange() {
            return eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && contentChangeTypes != 0;
        }

        private static int snapshotRelevance(List<AccessibilityNode> nodes) {
            if (nodes == null) return 0;
            StringBuilder text = new StringBuilder();
            for (AccessibilityNode node : nodes) {
                if (node == null || !node.visibleToUser()) continue;
                if (node.resourceId() != null && (node.resourceId().endsWith("ub__driver_job_offers_pill_title")
                        || node.resourceId().endsWith("ub__driver_job_offers_pill_badge")
                        || node.resourceId().endsWith("ub_driver_offers_browse_offer_pill_view")
                        || node.resourceId().endsWith("ub_driver_offers_browse_pill_container"))) {
                    text.append(" __offer_structure__ ");
                }
                text.append(' ').append(node.accessibleText().toLowerCase(java.util.Locale.ROOT));
            }
            String value = text.toString();
            boolean acceptance = value.contains("aceitar") || value.contains("selecionar");
            boolean offerCue = acceptance
                    || value.contains("oferta") || value.contains("corrida")
                    || value.contains("uberx") || value.contains("comfort") || value.contains("priority");
            boolean money = value.contains("r$") || value.contains("brl");
            boolean route = (value.contains("km") || value.contains("metros"))
                    && (value.contains("min") || value.contains("hora"));
            if (acceptance || money && (offerCue || route)) return 6;
            return value.contains("__offer_structure__") ? 5 : 0;
        }
    }

    public static boolean isConnected() {
        UberAccessibilityService service = activeService;
        return connected && service != null && !service.paused && !service.shuttingDown;
    }

    /** True while Android has this service instance bound, including a temporary onInterrupt pause. */
    public static boolean isBound() {
        UberAccessibilityService service = activeService;
        return connected && service != null && !service.shuttingDown;
    }

    public static AccessibilityServiceWatchdog.State healthState() {
        UberAccessibilityService service = activeService;
        if (service == null || !connected || service.shuttingDown) {
            return AccessibilityServiceWatchdog.State.DISCONNECTED;
        }
        return service.evaluateHealth(SystemClock.elapsedRealtime()).state();
    }

    public static AccessibilityServiceWatchdog.Health healthDetails() {
        UberAccessibilityService service = activeService;
        if (service == null || !connected || service.shuttingDown) {
            return new AccessibilityServiceWatchdog.Health(AccessibilityServiceWatchdog.State.DISCONNECTED,
                    AccessibilityServiceWatchdog.Component.SERVICE, "service_not_bound", 0);
        }
        return service.evaluateHealth(SystemClock.elapsedRealtime());
    }

    public static boolean isOverlayVisible() {
        UberAccessibilityService service = activeService;
        return service != null && service.overlay != null && service.overlay.isVisible();
    }

    public static boolean hasActiveOffer() {
        UberAccessibilityService service = activeService;
        return service != null && service.activeOfferSnapshot != null;
    }

    public static boolean isUberForeground() {
        UberAccessibilityService service = activeService;
        return service != null && service.isUberWindowActive();
    }

    public static void updateMonitoring(boolean enabled) {
        UberAccessibilityService service = activeService;
        if (service == null) return;
        if (service.captureStore != null && service.captureStore.isActive()) {
            service.captureStore.record("MODE_STATE", DiagnosticCaptureStore.object(
                    "reason", "monitoring_changed", "monitoring_enabled", enabled,
                    "overlay_configured", service.config != null && service.config.overlayEnabled()));
        }
        if (!enabled) {
            service.monitoringCaptureGate.setEnabled(false);
            service.revokeOfferOverlayAuthorization("monitoring_disabled");
            service.uberForegroundAuthorizationKnown = false;
            service.uberForegroundAuthorized = false;
            service.externalApplicationActive = false;
            service.uberForegroundAuthorizationObservedAt = 0;
            service.stopForegroundWatch();
            service.stopHealthMonitoring();
            service.cancelRecoveryForMonitoringOff();
            service.pendingSnapshots.clear();
            service.invalidateVisualCaptureRequests();
            service.activeOcrRequestId.set(0);
            service.ocrStartedAt.set(0);
            if (service.ocrTextRecognizer != null) {
                try { service.ocrTextRecognizer.close(); }
                catch (RuntimeException ignored) { /* The old instance stays invalid and is never reused. */ }
                service.ocrTextRecognizer = null;
            }
            service.activeOfferSnapshot = null;
            service.disableLifecycle("monitoring_disabled");
            service.invalidatePageContext("monitoring_disabled");
            if (service.overlay != null) service.overlay.hide("monitoring_disabled");
        } else {
            service.monitoringCaptureGate.setEnabled(true);
            if (service.paused) service.recoverFromInterrupt("monitoring_enabled");
            else {
                service.startHealthMonitoring();
                service.startForegroundWatch();
            }
        }
        service.recordHealthTransition(service.evaluateHealth(SystemClock.elapsedRealtime()));
    }

    public static void refreshOverlayConfiguration() {
        UberAccessibilityService service = activeService;
        if (service == null || service.config == null) return;
        service.monitoringCaptureGate.setEnabled(service.config.monitoringEnabled());
        if (service.captureStore != null && service.captureStore.isActive()) {
            service.captureStore.record("MODE_STATE", DiagnosticCaptureStore.object(
                    "reason", "overlay_configuration_changed",
                    "monitoring_enabled", service.config.monitoringEnabled(),
                    "overlay_configured", service.config.overlayEnabled()));
        }
        service.invalidateVisualCaptureRequests();
        if (service.overlay != null) {
            service.overlay.hide("overlay_configuration_changed");
            if (service.config.overlayEnabled()) service.restoreRealOffer();
        }
        if (service.config.monitoringEnabled()) service.requestForegroundPollSoon();
        else {
            service.revokeOfferOverlayAuthorization("monitoring_disabled");
            service.uberForegroundAuthorizationKnown = false;
            service.uberForegroundAuthorized = false;
            service.externalApplicationActive = false;
            service.uberForegroundAuthorizationObservedAt = 0;
        }
    }

    /** Simulations use the same Android overlay but never touch real offer lifecycle counters. */
    public static boolean previewOverlayScenario(String scenario) {
        UberAccessibilityService service = activeService;
        if (service == null || service.overlay == null || scenario == null) return false;
        service.ensureInitialized();
        if (!service.isOverlayContextAuthorized() || service.activeOfferSnapshot != null) return false;
        service.runOverlayScenario(scenario);
        return true;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        revokeOfferOverlayAuthorization("service_connected");
        mainHandler.removeCallbacks(interruptRecovery);
        paused = false;
        shuttingDown = false;
        initializing = true;
        activeService = this;
        connected = true;
        boolean reconnected = everConnected;
        everConnected = true;
        long now = SystemClock.elapsedRealtime();
        connectedAt.set(now);
        lastInterruptedAt.set(0);
        lastAnalysisHeartbeatAt.set(0);
        lastPollStartedAt = 0;
        lastPollCompletedAt.set(0);
        lastScreenshotRequestedAt.set(0);
        lastScreenshotCompletedAt.set(0);
        lastOcrCompletedAt.set(0);
        ocrStartedAt.set(0);
        activeOcrRequestId.set(0);
        lastHealthSignature = null;
        lastHealthTransitionAt = now;
        serviceWatchdog.serviceReconnected();
        manualRecoveryLogged = false;
        uberPageContext = UberPageContextDetector.Page.UNKNOWN;
        pageContextTracker.reset("service_connected");
        activeOfferSnapshot = null;
        activeOfferEvidence = OfferContextEvidence.none();
        config = new ConfigRepository(this);
        monitoringCaptureGate.setEnabled(config.monitoringEnabled());
        uberForegroundAuthorizationKnown = false;
        uberForegroundAuthorized = false;
        externalApplicationActive = false;
        uberForegroundAuthorizationObservedAt = 0;
        captureStore = DiagnosticCaptureStore.get(this);
        overlay = createOverlayController();
        lifecycle = new OfferLifecycleMachine(config.offerDisappearanceToleranceMillis());
        startAnalysisThread();
        ensureCaptureSources();
        initializing = false;
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_CONNECTED", "target=uber_driver");
        if (reconnected) {
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_RECONNECTED",
                    "connected_elapsed_ms=" + now + "; recovery_attempts=" + serviceWatchdog.attempts());
        }
        if (captureStore.isActive()) {
            captureStore.record("SERVICE_CONNECTED", DiagnosticCaptureStore.object(
                    "monitoring_enabled", config.monitoringEnabled(),
                    "capture_strategy", config.offerCaptureStrategy().name()));
            if (reconnected) captureStore.record("SERVICE_RECONNECTED", DiagnosticCaptureStore.object(
                    "connected_elapsed_ms", now, "monitoring_enabled", config.monitoringEnabled()));
        }
        recordHealthTransition(evaluateHealth(SystemClock.elapsedRealtime()));
        if (config.monitoringEnabled()) {
            startHealthMonitoring();
            startForegroundWatch();
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (shuttingDown || event == null) return;
        if (paused) recoverFromInterrupt("event_received");
        if (paused) return;
        ensureInitialized();
        long receivedAt = SystemClock.elapsedRealtime();
        lastAccessibilityEventAt.set(receivedAt);
        int eventType = event.getEventType();
        int windowId = event.getWindowId();
        int contentChangeTypes = event.getContentChangeTypes();
        long eventTimeUptimeMillis = event.getEventTime();
        long eventAgeAtReceipt = eventTimeUptimeMillis <= 0 ? -1
                : Math.max(0, SystemClock.uptimeMillis() - eventTimeUptimeMillis);
        String eventPackage = event.getPackageName() == null ? "unknown" : event.getPackageName().toString();
        boolean uberEvent = UBER_PACKAGE.equals(eventPackage);
        if (uberEvent) lastUberEventAt.set(receivedAt);
        if (!uberEvent) {
            if (captureStore.isActive()) recordExternalEvent(eventType, windowId);
            if (config != null && config.monitoringEnabled()) requestForegroundPollSoon();
            return;
        }

        boolean monitoringEnabled = config.monitoringEnabled();
        long authorizationToken = monitoringCaptureGate.tokenIfEnabled();
        if (!monitoringEnabled || authorizationToken < 0) {
            DiagnosticLogStore.markUberEvent(this, Integer.toString(eventType));
            DiagnosticLogStore.record(this, "DA_ACCESSIBILITY", "UBER_EVENT_CONTENT_NOT_READ",
                    "reason=monitoring_disabled; type=" + eventType);
            if (captureStore != null && captureStore.isActive()) {
                captureStore.record("ACCESSIBILITY_EVENT_METADATA", DiagnosticCaptureStore.object(
                        "package", UBER_PACKAGE, "event_type", eventType, "window_id", windowId,
                        "content_change_types", contentChangeTypes, "content_read", false,
                        "reason", "monitoring_disabled"));
                captureStore.recordSnapshotSkipped(eventTimeUptimeMillis, "monitoring_disabled_content_not_read");
            }
            if (overlay != null) overlay.hide("monitoring_disabled");
            return;
        }

        if (config.offerCaptureStrategy() == OfferCaptureStrategy.OCR_ONLY) {
            EventRequest metadataOnly = new EventRequest(eventType, receivedAt, receivedAt, receivedAt,
                    eventTimeUptimeMillis, eventAgeAtReceipt, false, false, false,
                    "ocr_only_event_trigger", UBER_PACKAGE, safeClass(event.getClassName()),
                    "accessibility_content_not_read_in_ocr_only_mode", windowId, -1, -1,
                    false, false, contentChangeTypes, authorizationToken, List.of());
            if (captureStore.isActive()) recordEventCapture(metadataOnly, "visual_trigger_only");
            if (monitoringEnabled) {
                foregroundPollPolicy.signalActivity();
                requestVisualCapture(windowId, "accessibility_event", null, false, receivedAt, authorizationToken);
                requestForegroundPollSoon();
            }
            return;
        }

        long captureStartedAt = SystemClock.elapsedRealtime();
        List<AccessibilityNode> snapshot = new java.util.ArrayList<>();
        String sourceCaptureError = null;
        AccessibilityNodeInfo source = null;
        try {
            source = event.getSource();
            if (source != null) {
                CharSequence sourcePackage = source.getPackageName();
                if (sourcePackage != null && UBER_PACKAGE.contentEquals(sourcePackage)) {
                    snapshot.addAll(treeReader.readEventContext(source, MAX_EVENT_CONTEXT_NODES));
                } else {
                    sourceCaptureError = sourcePackage == null ? "source_package_unavailable" : "source_package_not_uber";
                }
            }
            appendEventText(snapshot, event);
        } catch (RuntimeException exception) {
            sourceCaptureError = exception.getClass().getSimpleName();
        } finally {
            if (source != null) source.recycle();
        }
        long captureFinishedAt = SystemClock.elapsedRealtime();
        EventRequest request = new EventRequest(eventType, receivedAt, captureStartedAt, captureFinishedAt,
                eventTimeUptimeMillis, eventAgeAtReceipt, false, false,
                snapshot.size() >= MAX_EVENT_CONTEXT_NODES, "event_subtree",
                UBER_PACKAGE, safeClass(event.getClassName()), sourceCaptureError,
                windowId, -1, -1, false, false, contentChangeTypes, authorizationToken, snapshot);
        boolean hasSnapshot = !snapshot.isEmpty();
        if (captureStore.isActive()) recordEventCapture(request, hasSnapshot ? "pending_queue" : "no_snapshot");
        if (hasSnapshot) requestSnapshot(request);
        else if (captureStore.isActive()) captureStore.recordSnapshotSkipped(receivedAt,
                sourceCaptureError == null ? "event_source_unavailable_no_text" : "event_source_error_" + sourceCaptureError);
        if (monitoringEnabled) {
            foregroundPollPolicy.signalActivity();
            requestForegroundPollSoon();
        }
    }

    private void appendEventText(List<AccessibilityNode> snapshot, AccessibilityEvent event) {
        int order = snapshot.size();
        int added = 0;
        for (CharSequence text : event.getText()) {
            if (text != null && !text.toString().isBlank()) {
                snapshot.add(AccessibilityNode.textOnly(text.toString(), order++));
                added++;
            }
            if (added >= 12) break;
        }
        CharSequence description = event.getContentDescription();
        if (description != null && !description.toString().isBlank()) {
            snapshot.add(new AccessibilityNode(null, description.toString(), null, null,
                    -1, 0, order, true));
        }
    }

    private void requestSnapshot(EventRequest request) {
        String queueKey = Integer.toString(request.windowId);
        BoundedEventQueue.OfferResult<EventRequest> enqueue = pendingSnapshots.offer(
                request, request.priority(), queueKey, request.protectedSnapshot(),
                SystemClock.elapsedRealtime());
        EventRequest dropped = enqueue.dropped();
        if (dropped != null && enqueue.accepted() && captureStore != null && captureStore.isActive()) {
            boolean coalesced = "coalesced_same_window".equals(enqueue.reason());
            captureStore.recordSnapshotSkipped(dropped.startedAt, coalesced
                    ? "same_window_snapshot_coalesced" : "event_queue_snapshot_evicted_" + enqueue.reason());
            long now = SystemClock.elapsedRealtime();
            boolean trueOverflow = enqueue.reason().contains("evicted")
                    || enqueue.reason().contains("queue_contains") || enqueue.reason().contains("no_evictable");
            if (trueOverflow && (lastQueueOverflowDiagnosticAt == 0 || now - lastQueueOverflowDiagnosticAt >= 5_000)) {
                captureStore.record("EVENT_QUEUE_OVERFLOW", DiagnosticCaptureStore.object(
                        "incoming_event_type", request.eventType, "incoming_package", request.sourcePackage,
                        "incoming_window_id", request.windowId, "incoming_origin", request.snapshotOrigin,
                        "dropped_event_type", dropped.eventType,
                        "dropped_package", dropped.sourcePackage, "dropped_window_id", dropped.windowId,
                        "incoming_dropped", enqueue.incomingDropped(), "reason", enqueue.reason(),
                        "suppressed_overflows", suppressedQueueOverflowDiagnostics,
                        "queue_size", pendingSnapshots.size(), "capacity", MAX_PENDING_SNAPSHOTS));
                lastQueueOverflowDiagnosticAt = now;
                suppressedQueueOverflowDiagnostics = 0;
            } else if (trueOverflow) {
                suppressedQueueOverflowDiagnostics++;
            }
        }
        if (enqueue.accepted()) scheduleSnapshotDrain();
        else if (captureStore != null && captureStore.isActive()) {
            captureStore.recordSnapshotSkipped(request.startedAt, "event_snapshot_dropped_" + enqueue.reason());
            captureStore.record("SNAPSHOT_QUEUE_RESULT", DiagnosticCaptureStore.object(
                    "accepted", false, "reason", enqueue.reason(), "window_id", request.windowId,
                    "snapshot_origin", request.snapshotOrigin, "protected", request.protectedSnapshot(),
                    "queue_size", pendingSnapshots.size(), "capacity", MAX_PENDING_SNAPSHOTS));
        }
    }

    private void recordEventCapture(EventRequest request, String queueStatus) {
        if (captureStore == null || !captureStore.isActive()) return;
        captureStore.record("ACCESSIBILITY_EVENT", DiagnosticCaptureStore.object(
                "event_type", request.eventType, "event_type_name", AccessibilityEvent.eventTypeToString(request.eventType),
                "package", request.sourcePackage, "class", request.eventClass,
                "window_id", request.windowId, "content_change_types", request.contentChangeTypes,
                "event_time_uptime_ms", request.eventTimeUptimeMillis,
                "event_age_at_receipt_ms", request.eventAgeAtReceiptMillis,
                "receive_elapsed_ms", request.startedAt, "capture_started_elapsed_ms", request.captureStartedAt,
                "capture_finished_elapsed_ms", request.captureFinishedAt,
                "capture_ms", Math.max(0, request.captureFinishedAt - request.captureStartedAt),
                "snapshot_origin", request.snapshotOrigin, "node_count", request.snapshot.size(),
                "snapshot_truncated", request.snapshotTruncated,
                "source_capture_error", request.sourceCaptureError, "queue_status", queueStatus));
    }

    private void scheduleSnapshotDrain() {
        Handler handler = analysisHandler;
        if (handler == null || !snapshotDrainScheduled.compareAndSet(false, true)) return;
        handler.post(() -> {
            try {
                EventRequest request = pendingSnapshots.pollFirst();
                if (request != null) captureSnapshot(request);
            } finally {
                snapshotDrainScheduled.set(false);
                if (!pendingSnapshots.isEmpty()) scheduleSnapshotDrain();
            }
        });
    }

    /** Processes immutable event-time snapshots; the queue never retains Android accessibility objects. */
    private void captureSnapshot(EventRequest request) {
        captureSnapshot(request, true);
    }

    private OfferParseResult captureSnapshot(EventRequest request, boolean applyLifecycle) {
        if (paused || shuttingDown || !connected) return null;
        int eventType = request.eventType;
        long startedAt = request.startedAt;
        long workerStartedAt = SystemClock.elapsedRealtime();
        String source = request.snapshotOrigin;
        DiagnosticLogStore.markUberEvent(this, request.foregroundPoll ? source : Integer.toString(eventType));
        DiagnosticLogStore.record(this, "DA_ACCESSIBILITY",
                request.foregroundPoll ? "FOREGROUND_RECHECK" : "UBER_EVENT",
                request.foregroundPoll ? "source=" + source : "type=" + eventType);
        boolean captureActive = captureStore != null && captureStore.isActive();
        boolean monitoringEnabled = config.monitoringEnabled();
        if (!monitoringEnabled || !monitoringCaptureGate.isAuthorized(request.authorizationToken)) {
            if (captureActive) captureStore.record("LIFECYCLE_NOT_RUN", DiagnosticCaptureStore.object(
                    "reason", "monitoring_disabled_or_session_changed", "snapshot_origin", source,
                    "node_count", request.snapshot.size()));
            return null;
        }
        OfferCaptureStrategy strategy = config.offerCaptureStrategy();
        if (!request.snapshot.isEmpty()) {
            if (!monitoringCaptureGate.isAuthorized(request.authorizationToken)) return null;
            updateUberPageContext(request.snapshot, source,
                    request.foregroundPoll && (request.windowActive || request.windowFocused), request.windowId,
                    request.captureFinishedAt);
            if (!monitoringCaptureGate.isAuthorized(request.authorizationToken)) return null;
        }
        if (strategy == OfferCaptureStrategy.OCR_ONLY) {
            if (!request.foregroundPoll) {
                requestVisualCapture(request.windowId, "accessibility_event", null, false, startedAt,
                        request.authorizationToken);
            }
            return null;
        }
        long queueMillis = Math.max(0, workerStartedAt - request.captureFinishedAt);
        long treeReadMillis = Math.max(0, request.captureFinishedAt - request.captureStartedAt);
        if (request.snapshot.isEmpty()) {
            if (captureActive) captureStore.recordSnapshotSkipped(request.startedAt,
                    request.sourceCaptureError == null ? "event_source_unavailable_no_text" : "event_source_error");
            if (!request.foregroundPoll
                    && strategy.usesVisualCapture()) {
                requestVisualCapture(request.windowId, "empty_accessibility_snapshot", null, false, startedAt,
                        request.authorizationToken);
            }
            return null;
        }

        String fingerprint = AccessibilityTreeReader.contentFingerprint(request.snapshot);
        String previousFingerprint = lastSnapshotFingerprints.put(request.windowId, fingerprint);
        while (lastSnapshotFingerprints.size() > 32) {
            Integer oldest = lastSnapshotFingerprints.keySet().iterator().next();
            lastSnapshotFingerprints.remove(oldest);
        }
        if (fingerprint.equals(previousFingerprint)) {
            if (captureActive) captureStore.recordSnapshotSkipped(request.startedAt, "duplicate_immutable_snapshot");
            if (!request.foregroundPoll
                    && (strategy == OfferCaptureStrategy.COMPARATIVE
                    || strategy == OfferCaptureStrategy.HYBRID && request.isWindowTransition())) {
                requestVisualCapture(request.windowId, "relevant_window_event", null, false, startedAt,
                        request.authorizationToken);
            }
            return null;
        }

        JSONArray windows = new JSONArray();
        windows.put(DiagnosticCaptureStore.object("id", request.windowId, "type", request.windowType,
                "layer", request.windowLayer, "active", request.windowActive,
                "focused", request.windowFocused, "root_package", UBER_PACKAGE, "source", source));
        WindowRoot window = new WindowRoot(request.windowId, request.windowType, request.windowLayer,
                request.windowActive, request.windowFocused, null);
        try {
            long parseStartedAt = SystemClock.elapsedRealtime();
            OfferParseResult result = processSnapshot(request.snapshot, startedAt, request, UBER_PACKAGE,
                    windows, window, monitoringEnabled, queueMillis, treeReadMillis);
            if (!monitoringCaptureGate.isAuthorized(request.authorizationToken)
                    || config == null || !config.monitoringEnabled()) {
                if (captureActive) captureStore.record("LIFECYCLE_NOT_RUN", DiagnosticCaptureStore.object(
                        "reason", "monitoring_disabled_during_processing", "snapshot_origin", source,
                        "node_count", request.snapshot.size()));
                return null;
            }
            lastParserProcessedAt.set(SystemClock.elapsedRealtime());
            long parseMillis = SystemClock.elapsedRealtime() - parseStartedAt;
            DiagnosticLogStore.record(this, "DA_ACCESSIBILITY", "SNAPSHOT_TIMING",
                    "source=" + source + "; capture_ms=" + treeReadMillis + "; queue_ms=" + queueMillis
                            + "; parse_ms=" + parseMillis + "; event_age_at_receipt_ms="
                            + request.eventAgeAtReceiptMillis + "; nodes=" + request.snapshot.size()
                            + "; window_id=" + request.windowId);
            if (applyLifecycle && result != null && result.accepted()) {
                applyOfferResult(result, startedAt, source, request.windowId,
                        "event:" + request.windowId + ":" + request.startedAt,
                        request.authorizationToken);
            }
            else if (applyLifecycle && request.authoritativeWindowSnapshot && result != null) {
                if (monitoringCaptureGate.isAuthorized(request.authorizationToken)) {
                    processMissing(result.rejectionReason(), startedAt);
                }
            }
            boolean structuralEvidence = AccessibilityTreeReader.containsOfferStructureSignal(request.snapshot)
                    || AccessibilityTreeReader.containsRelevantDiagnosticText(request.snapshot);
            boolean relevantChange = !request.foregroundPoll
                    && (request.isWindowTransition() || request.isTextOrContentChange() || !request.snapshot.isEmpty());
            if (applyLifecycle
                    && captureCoordinator.shouldRequestVisual(strategy, result != null && result.accepted(),
                    relevantChange, structuralEvidence)) {
                requestVisualCapture(request.windowId, result != null && result.accepted()
                        ? "comparative_accessibility_result" : "accessibility_fallback",
                        result, request.authoritativeWindowSnapshot, startedAt, request.authorizationToken);
            }
            return result;
        } catch (RuntimeException exception) {
            DiagnosticLogStore.record(this, "DA_ACCESSIBILITY", "PROCESSING_ERROR",
                    "exception=" + exception.getClass().getSimpleName() + "; source=" + source);
            if (captureActive) captureStore.record("PROCESSING_EXCEPTION", DiagnosticCaptureStore.object(
                    "exception", exception.getClass().getSimpleName(), "source", source,
                    "window_id", request.windowId));
            return null;
        }
    }

    @Override
    public void onInterrupt() {
        paused = true;
        long interruptedAt = SystemClock.elapsedRealtime();
        lastInterruptedAt.set(interruptedAt);
        boolean monitoringEnabled = config != null && config.monitoringEnabled()
                && monitoringCaptureGate.isEnabled();
        invalidatePageContext("service_interrupted");
        invalidateVisualCaptureRequests();
        stopForegroundWatch();
        if (!monitoringEnabled) stopHealthMonitoring();
        pendingSnapshots.clear();
        disableLifecycle("service_interrupted");
        hideOverlay("service_interrupted");
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_INTERRUPTED",
                "elapsed_ms=" + interruptedAt);
        if (captureStore != null) captureStore.record("SERVICE_INTERRUPTED", DiagnosticCaptureStore.object());
        recordHealthTransition(evaluateHealth(interruptedAt));
        mainHandler.removeCallbacks(interruptRecovery);
        if (monitoringEnabled) mainHandler.postDelayed(interruptRecovery, 1_500);
    }

    @Override
    public void onDestroy() {
        shuttingDown = true;
        invalidatePageContext("service_disconnected");
        mainHandler.removeCallbacks(interruptRecovery);
        invalidateVisualCaptureRequests();
        if (screenshotCaptureSource != null) screenshotCaptureSource.close();
        if (ocrTextRecognizer != null) ocrTextRecognizer.close();
        ocrTextRecognizer = null;
        activeOcrRequestId.set(0);
        ocrStartedAt.set(0);
        stopForegroundWatch();
        stopHealthMonitoring();
        pendingSnapshots.clear();
        disableLifecycle("service_disconnected");
        hideOverlay("service_disconnected");
        connected = false;
        if (activeService == this) activeService = null;
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_DISCONNECTED",
                "elapsed_ms=" + SystemClock.elapsedRealtime()
                        + "; recovery_attempts=" + serviceWatchdog.attempts());
        if (captureStore != null) captureStore.record("SERVICE_DISCONNECTED", DiagnosticCaptureStore.object());
        if (analysisThread != null) analysisThread.quitSafely();
        super.onDestroy();
    }

    private void recoverFromInterrupt(String reason) {
        if (shuttingDown || !connected || !paused) return;
        long now = SystemClock.elapsedRealtime();
        beginInternalRecovery(new AccessibilityServiceWatchdog.Health(
                AccessibilityServiceWatchdog.State.STALLED, AccessibilityServiceWatchdog.Component.SERVICE,
                "service_interrupt", Math.max(0, now - lastInterruptedAt.get())), reason);
    }

    private void ensureInitialized() {
        if (config == null) config = new ConfigRepository(this);
        if (captureStore == null) captureStore = DiagnosticCaptureStore.get(this);
        if (lifecycle == null) lifecycle = new OfferLifecycleMachine(config.offerDisappearanceToleranceMillis());
        if (overlay == null) overlay = createOverlayController();
        ensureCaptureSources();
    }

    private OverlayController createOverlayController() {
        return new OverlayController(this, this::authorizeOverlayDisplay);
    }

    private boolean isOverlayContextAuthorized() {
        if (!isMonitoringServiceOperational() || !refreshCurrentForegroundAuthorization()) return false;
        return pageContextTracker.effective(SystemClock.elapsedRealtime())
                == UberPageContextDetector.Page.HOME;
    }

    private boolean isMonitoringServiceOperational() {
        return config != null && config.monitoringEnabled() && monitoringCaptureGate.isEnabled()
                && connected && activeService == this && !paused && !shuttingDown && !initializing
                && analysisThread != null && analysisThread.isAlive();
    }

    /** Refreshes only window ownership and focus metadata; it never traverses a foreign window tree. */
    private boolean refreshCurrentForegroundAuthorization() {
        WindowSnapshot snapshot = findUberWindowRoots(false);
        try {
            uberForegroundAuthorizationKnown = true;
            uberForegroundAuthorized = snapshot.foregroundAuthorized;
            externalApplicationActive = snapshot.foreignApplicationActive;
            uberForegroundAuthorizationObservedAt = SystemClock.elapsedRealtime();
            return snapshot.uberWindowVisible && snapshot.foregroundAuthorized;
        } finally {
            snapshot.recycle();
        }
    }

    private OverlayController.DisplayAuthorization authorizeOverlayDisplay(long sessionId, boolean simulated,
                                                                           TripOffer requestedOffer,
                                                                           long authorizationRevision) {
        long monitoringGeneration = monitoringCaptureGate.tokenIfEnabled();
        if (!isMonitoringServiceOperational()) {
            return OverlayController.DisplayAuthorization.denied("monitoring_or_service_not_operational",
                    monitoringGeneration);
        }
        if (!refreshCurrentForegroundAuthorization()) {
            return OverlayController.DisplayAuthorization.denied("uber_not_foreground", monitoringGeneration);
        }

        long now = SystemClock.elapsedRealtime();
        long foregroundAge = Math.max(0, now - uberForegroundAuthorizationObservedAt);
        if (simulated) {
            if (simulationSessionId != sessionId || simulationEpoch != authorizationRevision) {
                return OverlayController.DisplayAuthorization.denied("simulation_session_changed",
                        monitoringGeneration);
            }
            if (activeOfferSnapshot != null) {
                return OverlayController.DisplayAuthorization.denied("real_offer_active", monitoringGeneration);
            }
            if (pageContextTracker.effective(now) != UberPageContextDetector.Page.HOME) {
                return OverlayController.DisplayAuthorization.denied("page_context_not_confirmed_home",
                        monitoringGeneration);
            }
            return OverlayController.DisplayAuthorization.allow(monitoringGeneration);
        }

        AuthorizedOfferOverlay authorization = authorizedOfferOverlay;
        UberPageContextTracker.AuthorizationDecision pageDecision = authorization == null ? null
                : pageContextTracker.authorize(authorization.evidence(), now, authorization.windowId());
        boolean currentMonitoringToken = authorization != null
                && monitoringGeneration == authorization.monitoringGeneration()
                && monitoringCaptureGate.isAuthorized(authorization.monitoringGeneration());
        boolean offerMatchesCurrent = authorization != null && requestedOffer != null
                && activeOfferSnapshot != null
                && authorization.offer().hasSameDisplayData(requestedOffer)
                && authorization.offer().hasSameDisplayData(activeOfferSnapshot)
                && activeOfferSnapshot.hasSameDisplayData(requestedOffer);
        OverlayDisplayAuthorizationPolicy.State state = new OverlayDisplayAuthorizationPolicy.State(
                config.monitoringEnabled(), currentMonitoringToken,
                connected && activeService == this && !paused && !shuttingDown && !initializing
                        && analysisThread != null && analysisThread.isAlive(),
                uberForegroundAuthorizationKnown,
                foregroundAge <= ForegroundPollPolicy.STABLE_INTERVAL_MILLIS
                        + ForegroundPollPolicy.FAST_INTERVAL_MILLIS,
                uberForegroundAuthorized, externalApplicationActive,
                pageDecision != null && pageDecision.allowed(), activeOfferSnapshot != null,
                authorization != null && authorization.sessionId() == sessionId,
                offerMatchesCurrent,
                authorization != null && authorization.revision() == authorizationRevision
                        && overlayAuthorizationSequence.get() == authorizationRevision);
        String rejection = OverlayDisplayAuthorizationPolicy.rejectionReason(state);
        if (rejection != null && "page_context_not_authorized".equals(rejection)
                && pageDecision != null) {
            rejection += ":" + safeReason(pageDecision.reason());
        }
        return rejection == null ? OverlayController.DisplayAuthorization.allow(monitoringGeneration)
                : OverlayController.DisplayAuthorization.denied(rejection, monitoringGeneration);
    }

    private long authorizeActiveOfferForOverlay(long monitoringGeneration, long sessionId, TripOffer offer,
                                                OfferContextEvidence evidence, int windowId) {
        AuthorizedOfferOverlay prior = authorizedOfferOverlay;
        if (prior != null && prior.monitoringGeneration() == monitoringGeneration
                && prior.sessionId() == sessionId && prior.offer().hasSameDisplayData(offer)
                && monitoringCaptureGate.isAuthorized(monitoringGeneration)) {
            authorizedOfferOverlay = new AuthorizedOfferOverlay(prior.revision(), monitoringGeneration,
                    sessionId, offer, evidence, windowId);
            return prior.revision();
        }
        long revision = overlayAuthorizationSequence.incrementAndGet();
        authorizedOfferOverlay = new AuthorizedOfferOverlay(revision, monitoringGeneration,
                sessionId, offer, evidence, windowId);
        return revision;
    }

    private void revokeOfferOverlayAuthorization(String reason) {
        AuthorizedOfferOverlay previous = authorizedOfferOverlay;
        long invalidationRevision = overlayAuthorizationSequence.incrementAndGet();
        authorizedOfferOverlay = null;
        if (previous == null) return;
        if (captureStore != null && captureStore.isActive()) {
            captureStore.record("OVERLAY_AUTHORIZATION_REVOKED", DiagnosticCaptureStore.object(
                    "reason", safeReason(reason), "offer_session_id", previous.sessionId(),
                    "authorization_revision", previous.revision(),
                    "invalidation_revision", invalidationRevision,
                    "monitoring_generation", previous.monitoringGeneration(),
                    "window_id", previous.windowId()));
        }
    }

    /** Invalidates stale screenshots/OCR results without starting replacement work concurrently. */
    private void invalidateVisualCaptureRequests() {
        visualCaptureGeneration.incrementAndGet();
        if (screenshotCaptureSource != null) screenshotCaptureSource.cancelPending();
    }

    private AccessibilityServiceWatchdog.Health evaluateHealth(long now) {
        boolean bound = connected && activeService == this && !shuttingDown;
        boolean monitoring = config != null && config.monitoringEnabled();
        boolean screenshotInFlight = screenshotCaptureSource != null && screenshotCaptureSource.isInFlight();
        long screenshotStarted = screenshotCaptureSource == null ? 0 : screenshotCaptureSource.inFlightStartedAt();
        return AccessibilityServiceWatchdog.evaluate(new AccessibilityServiceWatchdog.Observation(
                bound, bound, initializing, paused, monitoring,
                analysisThread != null && analysisThread.isAlive(), connectedAt.get(), lastAnalysisHeartbeatAt.get(),
                foregroundPollPolicy.enabled(), foregroundPollPolicy.inFlight(), lastPollStartedAt,
                lastPollCompletedAt.get(), screenshotInFlight, screenshotStarted,
                activeOcrRequestId.get() != 0, ocrStartedAt.get(), pendingSnapshots.size(),
                pendingSnapshots.oldestAgeMillis(now), serviceWatchdog.recoveryInProgress(),
                serviceWatchdog.manualRecoveryRequired()), now);
    }

    private void startHealthMonitoring() {
        if (!connected || shuttingDown || paused || config == null || !config.monitoringEnabled()
                || !monitoringCaptureGate.isEnabled()) return;
        Handler handler = analysisHandler;
        if (handler != null) {
            handler.removeCallbacks(analysisHeartbeat);
            handler.post(analysisHeartbeat);
        }
        mainHandler.removeCallbacks(healthCheck);
        mainHandler.postDelayed(healthCheck, WATCHDOG_INTERVAL_MILLIS);
    }

    private void stopHealthMonitoring() {
        mainHandler.removeCallbacks(healthCheck);
        mainHandler.removeCallbacks(recoveryVerification);
        Handler handler = analysisHandler;
        if (handler != null) handler.removeCallbacks(analysisHeartbeat);
    }

    private void cancelRecoveryForMonitoringOff() {
        if (!serviceWatchdog.recoveryInProgress()) return;
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_RECOVERY_CANCELLED",
                "reason=monitoring_disabled; component=" + recoveryComponent.name()
                        + "; recovery_attempts=" + serviceWatchdog.attempts());
        if (captureStore != null && captureStore.isActive()) {
            captureStore.record("SERVICE_RECOVERY_CANCELLED", DiagnosticCaptureStore.object(
                    "reason", "monitoring_disabled", "component", recoveryComponent.name(),
                    "recovery_attempts", serviceWatchdog.attempts()));
        }
        serviceWatchdog.recoveryCancelled();
        recoveryFromInterrupt = false;
        recoveryComponent = AccessibilityServiceWatchdog.Component.NONE;
    }

    private void beginInternalRecovery(AccessibilityServiceWatchdog.Health health, String trigger) {
        if (shuttingDown || !connected || config == null || !config.monitoringEnabled()
                || !monitoringCaptureGate.isEnabled()) return;
        disableLifecycle("watchdog_recovery:" + safeReason(trigger));
        hideOverlay("watchdog_recovery");
        long now = SystemClock.elapsedRealtime();
        AccessibilityServiceWatchdog.Recovery decision = serviceWatchdog.beginRecovery(now);
        if (decision.action() == AccessibilityServiceWatchdog.RecoveryAction.ALREADY_RUNNING
                || decision.action() == AccessibilityServiceWatchdog.RecoveryAction.WAIT) return;
        if (decision.action() == AccessibilityServiceWatchdog.RecoveryAction.MANUAL_REQUIRED) {
            recordManualRecoveryRequired(health.component(), health.reason());
            recordHealthTransition(evaluateHealth(now));
            return;
        }

        recoveryStartedAt = now;
        recoveryComponent = health.component();
        recoveryFromInterrupt = paused;
        mainHandler.removeCallbacks(interruptRecovery);
        recordRecoveryEvent("SERVICE_RECOVERY_STARTED", health, trigger, decision.attempt(), "started");
        recordHealthTransition(evaluateHealth(now));

        boolean threadAlive = analysisThread != null && analysisThread.isAlive() && analysisHandler != null;
        long heartbeatAge = lastAnalysisHeartbeatAt.get() <= 0 ? Long.MAX_VALUE
                : Math.max(0, now - lastAnalysisHeartbeatAt.get());
        boolean workerResponsive = threadAlive
                && (recoveryFromInterrupt || heartbeatAge <= AccessibilityServiceWatchdog.ANALYSIS_HEARTBEAT_TIMEOUT_MILLIS);
        boolean recovered = false;
        switch (health.component()) {
            case SERVICE, INITIALIZATION -> {
                if (paused) paused = false;
                if (!threadAlive) {
                    startAnalysisThread();
                    recovered = analysisThread != null && analysisThread.isAlive() && analysisHandler != null;
                } else recovered = workerResponsive;
                if (recovered) {
                    ensureInitialized();
                    lastSnapshotFingerprints.clear();
                    if (recoveryFromInterrupt) {
                        activeOfferSnapshot = null;
                        activeOfferEvidence = OfferContextEvidence.none();
                        hideOverlay("service_recovery");
                    }
                }
            }
            case ANALYSIS_THREAD -> {
                if (!threadAlive) {
                    pendingSnapshots.clear();
                    snapshotDrainScheduled.set(false);
                    activeOfferSnapshot = null;
                    activeOfferEvidence = OfferContextEvidence.none();
                    hideOverlay("analysis_thread_recreated");
                    invalidateVisualCaptureRequests();
                    startAnalysisThread();
                    ensureInitialized();
                    recovered = analysisThread != null && analysisThread.isAlive() && analysisHandler != null;
                }
            }
            case ANALYSIS_HEARTBEAT -> {
                if (!threadAlive) {
                    startAnalysisThread();
                    ensureInitialized();
                    recovered = analysisThread != null && analysisThread.isAlive() && analysisHandler != null;
                } else recovered = workerResponsive;
            }
            case FOREGROUND_POLL -> {
                if (workerResponsive) {
                    if (foregroundPollPolicy.inFlight()) foregroundPollPolicy.recoverStalledFlight();
                    Handler handler = analysisHandler;
                    if (handler != null) handler.removeCallbacks(foregroundWatch);
                    requestForegroundPollSoon();
                    recovered = true;
                }
            }
            case SCREENSHOT, OCR -> {
                invalidateVisualCaptureRequests();
                if (screenshotCaptureSource != null) {
                    screenshotCaptureSource.expirePending(now,
                            AccessibilityServiceWatchdog.VISUAL_OPERATION_TIMEOUT_MILLIS);
                    screenshotCaptureSource.cancelPending();
                }
                if (health.component() == AccessibilityServiceWatchdog.Component.OCR) {
                    if (ocrTextRecognizer != null) ocrTextRecognizer.close();
                    ocrTextRecognizer = null;
                    activeOcrRequestId.set(0);
                    ocrStartedAt.set(0);
                }
                if (workerResponsive) {
                    requestForegroundPollSoon();
                    recovered = true;
                }
            }
            case SNAPSHOT_QUEUE -> {
                if (workerResponsive) {
                    int discarded = pendingSnapshots.size();
                    pendingSnapshots.clear();
                    snapshotDrainScheduled.set(false);
                    if (captureStore != null && captureStore.isActive()) {
                        captureStore.record("SERVICE_RECOVERY_QUEUE_CLEARED", DiagnosticCaptureStore.object(
                                "discarded_snapshots", discarded, "reason", "stale_queue"));
                    }
                    requestForegroundPollSoon();
                    recovered = true;
                }
            }
            case NONE -> recovered = workerResponsive;
        }

        if (!recovered) {
            AccessibilityServiceWatchdog.Recovery failed = serviceWatchdog.recoveryFailed(now);
            recordRecoveryEvent("SERVICE_RECOVERY_FAILED", health, trigger, decision.attempt(),
                    recoveryFailureReason(health.component(), threadAlive, workerResponsive));
            if (failed.action() == AccessibilityServiceWatchdog.RecoveryAction.MANUAL_REQUIRED) {
                recordManualRecoveryRequired(health.component(), "bounded_recovery_exhausted");
            }
            recoveryFromInterrupt = false;
            recordHealthTransition(evaluateHealth(now));
            return;
        }

        initializing = false;
        if (config.monitoringEnabled()) {
            startHealthMonitoring();
            startForegroundWatch();
            requestForegroundPollSoon();
        }
        if (recoveryFromInterrupt) {
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_RESUMED_AFTER_INTERRUPT",
                    "reason=" + safeReason(trigger));
            if (captureStore != null && captureStore.isActive()) {
                captureStore.record("SERVICE_RESUMED_AFTER_INTERRUPT", DiagnosticCaptureStore.object(
                        "reason", safeReason(trigger), "monitoring_enabled", config.monitoringEnabled()));
            }
        }
        mainHandler.removeCallbacks(recoveryVerification);
        mainHandler.postDelayed(recoveryVerification, RECOVERY_VERIFY_DELAY_MILLIS);
    }

    private void verifyRecovery() {
        if (!serviceWatchdog.recoveryInProgress() || shuttingDown || !connected || config == null
                || !config.monitoringEnabled() || !monitoringCaptureGate.isEnabled()) return;
        long now = SystemClock.elapsedRealtime();
        boolean heartbeatResponded = analysisThread != null && analysisThread.isAlive()
                && lastAnalysisHeartbeatAt.get() > recoveryStartedAt
                && now - lastAnalysisHeartbeatAt.get() <= AccessibilityServiceWatchdog.ANALYSIS_HEARTBEAT_TIMEOUT_MILLIS;
        boolean pollResponded = config == null || !config.monitoringEnabled()
                || lastPollCompletedAt.get() > recoveryStartedAt && !foregroundPollPolicy.inFlight();
        if (heartbeatResponded && pollResponded) {
            serviceWatchdog.recoverySucceeded();
            manualRecoveryLogged = false;
            recordRecoveryEvent("SERVICE_RECOVERY_COMPLETED", null, "watchdog_verification", 0,
                    "verified_heartbeat_and_poll");
            recoveryFromInterrupt = false;
            recoveryComponent = AccessibilityServiceWatchdog.Component.NONE;
            recordHealthTransition(evaluateHealth(now));
            return;
        }
        AccessibilityServiceWatchdog.Health health = evaluateHealth(now);
        AccessibilityServiceWatchdog.Recovery failed = serviceWatchdog.recoveryFailed(now);
        recordRecoveryEvent("SERVICE_RECOVERY_FAILED", health, "watchdog_verification",
                serviceWatchdog.attempts(), "verification_timeout");
        recoveryFromInterrupt = false;
        if (failed.action() == AccessibilityServiceWatchdog.RecoveryAction.MANUAL_REQUIRED) {
            recordManualRecoveryRequired(recoveryComponent, "verification_attempts_exhausted");
        }
        recordHealthTransition(evaluateHealth(now));
    }

    private void recordHealthTransition(AccessibilityServiceWatchdog.Health health) {
        if (health == null) return;
        long now = SystemClock.elapsedRealtime();
        String signature = health.state().name() + "|" + health.component().name() + "|" + health.reason();
        if (signature.equals(lastHealthSignature)) return;
        AccessibilityServiceWatchdog.Health previous = lastHealth;
        long previousStateDuration = lastHealthTransitionAt <= 0 ? 0 : Math.max(0, now - lastHealthTransitionAt);
        lastHealth = health;
        lastHealthSignature = signature;
        lastHealthTransitionAt = now;
        JSONObject details = DiagnosticCaptureStore.object(
                "previous_state", previous == null ? "UNKNOWN" : previous.state().name(),
                "new_state", health.state().name(), "component", health.component().name(),
                "reason", health.reason(), "inactive_ms", health.inactiveMillis(),
                "duration_since_previous_state_ms", previousStateDuration,
                "recovery_attempt", serviceWatchdog.attempts(),
                "manual_recovery_required", serviceWatchdog.manualRecoveryRequired(),
                "monitoring_enabled", config != null && config.monitoringEnabled(),
                "queue_depth", pendingSnapshots.size(),
                "queue_oldest_age_ms", pendingSnapshots.oldestAgeMillis(now),
                "connected_elapsed_ms", connectedAt.get(), "interrupted_elapsed_ms", lastInterruptedAt.get(),
                "last_accessibility_event_elapsed_ms", lastAccessibilityEventAt.get(),
                "last_uber_event_elapsed_ms", lastUberEventAt.get(),
                "last_parser_processed_elapsed_ms", lastParserProcessedAt.get(),
                "last_poll_started_elapsed_ms", lastPollStartedAt,
                "last_poll_completed_elapsed_ms", lastPollCompletedAt.get(),
                "last_screenshot_requested_elapsed_ms", lastScreenshotRequestedAt.get(),
                "last_screenshot_completed_elapsed_ms", lastScreenshotCompletedAt.get(),
                "last_ocr_completed_elapsed_ms", lastOcrCompletedAt.get(),
                "analysis_thread_alive", analysisThread != null && analysisThread.isAlive(),
                "poll_enabled", foregroundPollPolicy.enabled(), "poll_in_flight", foregroundPollPolicy.inFlight(),
                "screenshot_in_flight", screenshotCaptureSource != null && screenshotCaptureSource.isInFlight(),
                "ocr_in_flight", activeOcrRequestId.get() != 0);
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_HEALTH_CHANGED", details.toString());
        if (captureStore != null && captureStore.isActive()) captureStore.record("SERVICE_HEALTH_CHANGED", details);
        if (health.state() == AccessibilityServiceWatchdog.State.STALLED) {
            String event = switch (health.component()) {
                case ANALYSIS_HEARTBEAT, ANALYSIS_THREAD -> "PROCESSING_THREAD_STALLED";
                case FOREGROUND_POLL -> "FOREGROUND_POLL_STALLED";
                case SCREENSHOT -> "SCREENSHOT_OPERATION_TIMEOUT";
                case OCR -> "OCR_OPERATION_TIMEOUT";
                default -> "SERVICE_HEARTBEAT_TIMEOUT";
            };
            DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", event,
                    "component=" + health.component().name() + "; reason=" + safeReason(health.reason())
                            + "; inactive_ms=" + health.inactiveMillis());
            if (captureStore != null && captureStore.isActive()) captureStore.record(event, details);
        }
    }

    private void recordRecoveryEvent(String kind, AccessibilityServiceWatchdog.Health health,
                                     String trigger, int attempt, String result) {
        AccessibilityServiceWatchdog.Component component = health == null ? recoveryComponent : health.component();
        JSONObject details = DiagnosticCaptureStore.object("state", health == null ? "RECOVERING" : health.state().name(),
                "component", component.name(), "reason", health == null ? "recovery_verification" : health.reason(),
                "trigger", safeReason(trigger), "attempt", attempt, "result", safeReason(result),
                "elapsed_since_start_ms", recoveryStartedAt <= 0 ? 0
                        : Math.max(0, SystemClock.elapsedRealtime() - recoveryStartedAt));
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", kind,
                details.toString());
        if (captureStore != null && captureStore.isActive()) captureStore.record(kind, details);
    }

    private void recordManualRecoveryRequired(AccessibilityServiceWatchdog.Component component, String reason) {
        if (manualRecoveryLogged) return;
        manualRecoveryLogged = true;
        JSONObject details = DiagnosticCaptureStore.object("component", component.name(),
                "reason", safeReason(reason), "recovery_attempts", serviceWatchdog.attempts(),
                "manual_action", "toggle_accessibility_service_in_android_settings");
        DiagnosticLogStore.recordCritical(this, "DA_ACCESSIBILITY", "SERVICE_MANUAL_RECOVERY_REQUIRED",
                details.toString());
        if (captureStore != null && captureStore.isActive()) {
            captureStore.record("SERVICE_MANUAL_RECOVERY_REQUIRED", details);
        }
    }

    private static String recoveryFailureReason(AccessibilityServiceWatchdog.Component component,
                                                boolean threadAlive, boolean workerResponsive) {
        if (!threadAlive) return "analysis_thread_could_not_be_started";
        if (!workerResponsive) return "live_analysis_thread_not_responsive_safe_restart_denied";
        return "component_recovery_not_confirmed_" + component.name().toLowerCase(java.util.Locale.ROOT);
    }

    private synchronized void startAnalysisThread() {
        if (analysisThread != null && analysisThread.isAlive() && analysisHandler != null) return;
        analysisThread = new HandlerThread("driver-offer-analysis");
        analysisThread.start();
        analysisHandler = new Handler(analysisThread.getLooper());
    }

    private void ensureCaptureSources() {
        if (accessibilityCaptureSource == null) accessibilityCaptureSource = new AccessibilityOfferCaptureSource(parser);
        if (screenshotCaptureSource == null) {
            screenshotCaptureSource = new ScreenshotOfferCaptureSource(this, UBER_PACKAGE, command -> {
                Handler handler = analysisHandler;
                if (handler == null || !handler.post(command)) mainHandler.post(command);
            }, () -> config != null && config.monitoringEnabled() && monitoringCaptureGate.isEnabled());
        }
    }

    private void requestVisualCapture(int windowId, String trigger, OfferParseResult accessibilityResult,
                                      boolean authoritative, long sourceStartedAt, long authorizationToken) {
        Handler handler = analysisHandler;
        if (handler == null) return;
        Runnable request = () -> requestVisualCaptureOnAnalysis(windowId, trigger, accessibilityResult,
                authoritative, sourceStartedAt, authorizationToken);
        if (Looper.myLooper() == handler.getLooper()) request.run();
        else handler.post(request);
    }

    private void requestVisualCaptureOnAnalysis(int windowId, String trigger, OfferParseResult accessibilityResult,
                                                boolean authoritative, long sourceStartedAt,
                                                long authorizationToken) {
        if (paused || shuttingDown || !connected || config == null || !config.monitoringEnabled()
                || !monitoringCaptureGate.isAuthorized(authorizationToken)) return;
        if (activeOcrRequestId.get() != 0) {
            recordVisualEvent("OCR_CAPTURE_SKIPPED", DiagnosticCaptureStore.object(
                    "trigger", trigger, "window_id", windowId,
                    "reason", "previous_ocr_still_in_flight",
                    "active_capture_id", activeOcrRequestId.get()));
            return;
        }
        OfferCaptureStrategy strategy = config.offerCaptureStrategy();
        boolean accessibilityAccepted = accessibilityResult != null && accessibilityResult.accepted();
        if (!captureCoordinator.shouldRequestVisual(strategy, accessibilityAccepted, true, true)) return;
        ensureCaptureSources();
        if (ocrTextRecognizer == null) {
            try {
                ocrTextRecognizer = new OcrTextRecognizer();
            } catch (RuntimeException exception) {
                recordVisualCaptureFailure("recognizer_init_" + exception.getClass().getSimpleName(),
                        windowId, trigger, strategy);
                return;
            }
        }
        long requestId = visualCaptureSequence.incrementAndGet();
        long generation = visualCaptureGeneration.get();
        long requestedAt = SystemClock.elapsedRealtime();
        recordVisualEvent("OCR_CAPTURE_REQUESTED", DiagnosticCaptureStore.object(
                "capture_id", requestId, "trigger", trigger, "strategy", strategy.name(),
                "window_id", windowId, "requested_elapsed_ms", requestedAt,
                "accessibility_accepted", accessibilityAccepted,
                "accessibility_rejection", accessibilityResult == null ? null : accessibilityResult.rejectionReason(),
                "overlay_configured", config.overlayEnabled()));
        lastScreenshotRequestedAt.set(requestedAt);
        screenshotCaptureSource.capture(windowId, trigger, capture -> {
            lastScreenshotCompletedAt.set(SystemClock.elapsedRealtime());
            if (!capture.succeeded()) {
                recordVisualCaptureFailure(capture.failureReason, windowId, trigger, strategy);
                return;
            }
            long capturedAt = SystemClock.elapsedRealtime();
            recordVisualEvent("OCR_SCREENSHOT_CAPTURED", DiagnosticCaptureStore.object(
                    "capture_id", requestId, "trigger", trigger, "window_id", windowId,
                    "capture_api", "takeScreenshotOfWindow",
                    "capture_ms", capture.captureMillis, "image_width", capture.bitmap.getWidth(),
                    "image_height", capture.bitmap.getHeight(),
                    "foreign_window_metadata_count", capture.foreignWindowCount,
                    "captured_elapsed_ms", capturedAt));
            if (!isCurrentVisualRequest(generation, requestedAt, windowId, authorizationToken)) {
                capture.bitmap.recycle();
                recordVisualEvent("OCR_RESULT_DISCARDED", DiagnosticCaptureStore.object(
                        "capture_id", requestId, "reason", "capture_invalidated_before_ocr"));
                return;
            }
            Bitmap bitmap = capture.bitmap;
            long imageCapturedAt = capturedAt;
            if (!activeOcrRequestId.compareAndSet(0, requestId)) {
                bitmap.recycle();
                recordVisualEvent("OCR_CAPTURE_SKIPPED", DiagnosticCaptureStore.object(
                        "capture_id", requestId, "trigger", trigger, "window_id", windowId,
                        "reason", "previous_ocr_still_in_flight",
                        "active_capture_id", activeOcrRequestId.get()));
                return;
            }
            ocrStartedAt.set(capturedAt);
            ocrTextRecognizer.process(bitmap, command -> {
                Handler callbackHandler = analysisHandler;
                if (callbackHandler == null || !callbackHandler.post(command)) mainHandler.post(command);
            }, new OcrTextRecognizer.Callback() {
                @Override public void onSuccess(OcrTextRecognizer.Recognition recognition) {
                    try {
                        if (activeOcrRequestId.compareAndSet(requestId, 0)) {
                            ocrStartedAt.set(0);
                            lastOcrCompletedAt.set(SystemClock.elapsedRealtime());
                            processVisualRecognition(requestId, trigger, strategy, capture, recognition,
                                    accessibilityResult, authoritative, sourceStartedAt, requestedAt,
                                    imageCapturedAt, generation, authorizationToken);
                        } else {
                            recordVisualEvent("OCR_RESULT_DISCARDED", DiagnosticCaptureStore.object(
                                    "capture_id", requestId, "reason", "ocr_result_from_expired_operation"));
                        }
                    } finally {
                        if (!bitmap.isRecycled()) bitmap.recycle();
                    }
                }

                @Override public void onFailure(String reason, long processingMillis) {
                    try {
                        if (activeOcrRequestId.compareAndSet(requestId, 0)) {
                            ocrStartedAt.set(0);
                            lastOcrCompletedAt.set(SystemClock.elapsedRealtime());
                            recordVisualEvent("OCR_RECOGNITION_FAILED", DiagnosticCaptureStore.object(
                                    "capture_id", requestId, "reason", safeReason(reason),
                                    "capture_ms", capture.captureMillis, "processing_ms", processingMillis,
                                    "total_ms", Math.max(0, SystemClock.elapsedRealtime() - requestedAt)));
                            DiagnosticLogStore.record(UberAccessibilityService.this, "DA_ACCESSIBILITY", "OCR_FAILED",
                                    "reason=" + safeReason(reason) + "; processing_ms=" + processingMillis);
                        } else {
                            recordVisualEvent("OCR_RESULT_DISCARDED", DiagnosticCaptureStore.object(
                                    "capture_id", requestId, "reason", "ocr_failure_from_expired_operation"));
                        }
                    } finally {
                        if (!bitmap.isRecycled()) bitmap.recycle();
                    }
                }
            });
        });
    }

    private boolean isCurrentVisualRequest(long generation, long requestedAt, int windowId,
                                           long authorizationToken) {
        return CaptureResultPolicy.mayApply(generation, visualCaptureGeneration.get(), requestedAt,
                SystemClock.elapsedRealtime(), config != null && config.monitoringEnabled())
                && monitoringCaptureGate.isAuthorized(authorizationToken)
                && !paused && !shuttingDown && connected
                && screenshotCaptureSource != null && screenshotCaptureSource.stillValid(windowId);
    }

    private void processVisualRecognition(long requestId, String trigger, OfferCaptureStrategy strategy,
                                          ScreenshotOfferCaptureSource.Capture capture,
                                          OcrTextRecognizer.Recognition recognition,
                                          OfferParseResult accessibilityResult, boolean authoritative,
                                          long sourceStartedAt, long requestedAt, long capturedAt,
                                          long generation, long authorizationToken) {
        long now = SystemClock.elapsedRealtime();
        if (!isCurrentVisualRequest(generation, requestedAt, capture.windowId, authorizationToken)) {
            recordVisualEvent("OCR_RESULT_DISCARDED", DiagnosticCaptureStore.object(
                    "capture_id", requestId, "correlation_id", "capture:" + requestId,
                    "reason", "stale_or_uber_window_changed",
                    "capture_to_result_ms", Math.max(0, now - capturedAt),
                    "ocr_processing_ms", recognition.processingMillis()));
            return;
        }

        recordVisualEvent("OCR_RECOGNITION", DiagnosticCaptureStore.object(
                "capture_id", requestId, "correlation_id", "capture:" + requestId,
                "window_id", capture.windowId,
                "image_width", recognition.imageWidth(), "image_height", recognition.imageHeight(),
                "block_count", recognition.blocks().size(), "line_count", recognition.lines().size(),
                "capture_ms", capture.captureMillis, "processing_ms", recognition.processingMillis(),
                "recognized_text", recognition.toSanitizedJson()));

        VisualOfferDetector.Detection detection = visualOfferDetector.detect(
                recognition.lines(), recognition.imageWidth(), recognition.imageHeight());
        JSONArray regions = new JSONArray();
        OfferParseResult ocrResult = null;
        VisualOfferDetector.Region parsedRegion = null;
        String ocrRejection = detection.rejectionReason();
        for (VisualOfferDetector.Region region : detection.regions()) {
            regions.put(visualRegionDiagnostic(region));
            if (!region.offerLike()) continue;
            OfferParseResult candidate = accessibilityCaptureSource.parse(region.toParserNodes(),
                    captureStore != null && captureStore.isActive());
            if (candidate.accepted()) {
                ocrResult = candidate;
                parsedRegion = region;
                ocrRejection = null;
                break;
            }
            ocrResult = candidate;
            parsedRegion = region;
            ocrRejection = candidate.rejectionReason();
        }
        recordVisualEvent("OCR_OFFER_DETECTION", DiagnosticCaptureStore.object(
                "capture_id", requestId, "correlation_id", "capture:" + requestId,
                "candidate_found", ocrResult != null && ocrResult.accepted(),
                "candidate_region_count", detection.regions().stream().filter(VisualOfferDetector.Region::offerLike).count(),
                "regions", regions, "rejection_reason", ocrRejection,
                "parser_validation_trace", ocrResult == null ? new JSONArray()
                        : DiagnosticCaptureStore.array(ocrResult.diagnosticTrace()),
                "found_fields", ocrResult == null ? new JSONArray() : DiagnosticCaptureStore.array(ocrResult.foundFields()),
                "unavailable_fields", ocrResult == null ? new JSONArray() : DiagnosticCaptureStore.array(ocrResult.unavailableFields()),
                "selected_region_bounds", parsedRegion == null ? null : DiagnosticCaptureStore.array(
                        List.of(parsedRegion.bounds().left(), parsedRegion.bounds().top(),
                                parsedRegion.bounds().right(), parsedRegion.bounds().bottom()))));

        TripOffer accessibilityOffer = accessibilityResult != null && accessibilityResult.accepted()
                ? accessibilityResult.offer() : null;
        TripOffer ocrOffer = ocrResult != null && ocrResult.accepted() ? ocrResult.offer() : null;
        OfferCaptureCoordinator.Reconciliation reconciliation = strategy == OfferCaptureStrategy.COMPARATIVE
                ? captureCoordinator.reconcile(accessibilityOffer, ocrOffer)
                : captureCoordinator.reconcile(null, ocrOffer);
        JSONArray fieldOrigins = new JSONArray();
        for (Map.Entry<TripOffer.Field, String> entry : reconciliation.fieldOrigins().entrySet()) {
            fieldOrigins.put(DiagnosticCaptureStore.object("field", entry.getKey().name(), "source", entry.getValue()));
        }
        JSONArray fieldConflicts = new JSONArray();
        for (OfferCaptureCoordinator.FieldConflict conflict : reconciliation.fieldConflicts()) {
            fieldConflicts.put(DiagnosticCaptureStore.object("field", conflict.field().name(),
                    "accessibility_value", safeFieldValue(conflict.field(), conflict.accessibilityValue()),
                    "ocr_value", safeFieldValue(conflict.field(), conflict.ocrValue()),
                    "selected_source", conflict.selectedSource(),
                    "decision", "keep_accessibility_until_ocr_confirmation"));
        }
        boolean divergent = reconciliation.status() == OfferCaptureCoordinator.Status.DIVERGENT;
        recordVisualEvent(divergent ? "OFFER_SOURCE_DIVERGENCE" : "OFFER_CAPTURE_COMPARISON",
                DiagnosticCaptureStore.object("capture_id", requestId, "strategy", strategy.name(),
                        "correlation_id", "capture:" + requestId,
                        "accessibility_accepted", accessibilityOffer != null,
                        "accessibility_rejection", accessibilityResult == null ? null : accessibilityResult.rejectionReason(),
                        "ocr_accepted", ocrOffer != null, "ocr_rejection", ocrRejection,
                        "reconciliation", reconciliation.status().name(), "field_origins", fieldOrigins,
                        "field_conflicts", fieldConflicts,
                        "capture_ms", capture.captureMillis, "ocr_ms", recognition.processingMillis(),
                        "total_ms", Math.max(0, now - requestedAt),
                        "offer_to_result_ms", Math.max(0, now - sourceStartedAt)));
        if (fieldConflicts.length() > 0) {
            recordVisualEvent("OFFER_FIELD_DIVERGENCE", DiagnosticCaptureStore.object(
                    "capture_id", requestId, "correlation_id", "capture:" + requestId,
                    "field_conflicts", fieldConflicts,
                    "decision", "keep_accessibility_value_until_repeated_ocr_value"));
        }

        DiagnosticLogStore.record(this, "DA_OCR", "CAPTURE_COMPARED",
                "strategy=" + strategy.name() + "; candidate=" + (ocrOffer != null)
                        + "; status=" + reconciliation.status().name()
                        + "; capture_ms=" + capture.captureMillis
                        + "; ocr_ms=" + recognition.processingMillis());

        TripOffer selected = reconciliation.offer();
        if (selected != null && !divergent) {
            OfferContextEvidence contextEvidence = OfferContextEvidence.none();
            if (accessibilityResult != null && accessibilityResult.accepted()) {
                contextEvidence = contextEvidence.merge(accessibilityResult.contextEvidence());
            }
            if (ocrResult != null && ocrResult.accepted()) {
                contextEvidence = contextEvidence.merge(ocrResult.contextEvidence());
            }
            String origin = strategy == OfferCaptureStrategy.COMPARATIVE && accessibilityOffer != null
                    ? "screenshot_ocr_merged" : "screenshot_ocr";
            OfferApplicationResult application = applyOffer(selected, contextEvidence, sourceStartedAt,
                    origin, capture.windowId, "capture:" + requestId, authorizationToken);
            recordVisualEvent("OFFER_APPLICATION_DECISION", DiagnosticCaptureStore.object(
                    "capture_id", requestId, "correlation_id", "capture:" + requestId,
                    "monitoring_generation", authorizationToken,
                    "context_authorized", application.contextAuthorized,
                    "lifecycle_transitioned", application.lifecycleTransitioned,
                    "overlay_requested", application.overlayRequested,
                    "reason", application.reason));
            boolean overlayRequested = application.overlayRequested;
            recordVisualEvent("OCR_PROCESSING_COMPLETE", DiagnosticCaptureStore.object(
                    "capture_id", requestId, "capture_ms", capture.captureMillis,
                    "ocr_ms", recognition.processingMillis(), "total_ms", Math.max(0, now - requestedAt),
                    "candidate_selected", true, "overlay_visible", overlay != null && overlay.isVisible(),
                    "overlay_requested", overlayRequested));
            return;
        } else if (authoritative && accessibilityOffer == null) {
            processMissing("ocr_" + (ocrRejection == null ? "offer_unconfirmed" : safeReason(ocrRejection)), sourceStartedAt);
        }
        recordVisualEvent("OCR_PROCESSING_COMPLETE", DiagnosticCaptureStore.object(
                "capture_id", requestId, "capture_ms", capture.captureMillis,
                "ocr_ms", recognition.processingMillis(), "total_ms", Math.max(0, now - requestedAt),
                "candidate_selected", selected != null, "context_authorized", false,
                "overlay_visible", overlay != null && overlay.isVisible(), "overlay_requested", false));
    }

    private static JSONObject visualRegionDiagnostic(VisualOfferDetector.Region region) {
        VisualOfferDetector.Evidence evidence = region.evidence();
        return DiagnosticCaptureStore.object("bounds", DiagnosticCaptureStore.array(List.of(
                        region.bounds().left(), region.bounds().top(), region.bounds().right(), region.bounds().bottom())),
                "line_count", region.lines().size(), "offer_like", region.offerLike(), "score", evidence.score(),
                "money_candidates", evidence.moneyCandidates(), "acceptance_actions", evidence.acceptanceActions(),
                "labeled_offers", evidence.labeledOffers(), "categories", evidence.categories(),
                "rating_cues", evidence.ratingCues(), "distances", evidence.distances(), "durations", evidence.durations());
    }

    private void recordVisualCaptureFailure(String reason, int windowId, String trigger,
                                            OfferCaptureStrategy strategy) {
        long now = SystemClock.elapsedRealtime();
        boolean rateLimited = "rate_limited".equals(reason) || "capture_already_in_flight".equals(reason);
        if (rateLimited) {
            suppressedVisualRequests++;
            if (reason.equals(lastVisualSuppressionReason) && now - lastVisualSuppressionAt < 5_000) return;
            int suppressed = suppressedVisualRequests;
            suppressedVisualRequests = 0;
            lastVisualSuppressionReason = reason;
            lastVisualSuppressionAt = now;
            recordVisualEvent("OCR_CAPTURE_SUPPRESSED", DiagnosticCaptureStore.object(
                    "reason", reason, "suppressed_requests", suppressed, "window_id", windowId,
                    "trigger", trigger, "strategy", strategy.name()));
            return;
        }
        recordVisualEvent("OCR_CAPTURE_FAILED", DiagnosticCaptureStore.object(
                "reason", safeReason(reason), "window_id", windowId,
                "trigger", trigger, "strategy", strategy.name()));
        DiagnosticLogStore.record(this, "DA_OCR", "CAPTURE_FAILED",
                "reason=" + safeReason(reason) + "; strategy=" + strategy.name());
    }

    private void recordVisualEvent(String kind, JSONObject details) {
        if (captureStore != null && captureStore.isActive()) captureStore.record(kind, details);
    }

    private OfferParseResult processSnapshot(List<AccessibilityNode> snapshot, long startedAt,
                                             EventRequest request, String activePackage,
                                             JSONArray windowMetadata, WindowRoot window,
                                             boolean monitoringEnabled, long queueMillis,
                                             long treeReadMillis) {
        if (paused || shuttingDown || !connected) return null;
        boolean captureActive = captureStore != null && captureStore.isActive();
        if (!monitoringEnabled || !monitoringCaptureGate.isAuthorized(request.authorizationToken)) {
            return null;
        }
        if (config.detailedDiagnosticsEnabled()) {
            DiagnosticLogStore.recordStructure(this, AccessibilityTreeReader.structureSummary(snapshot));
        }

        try {
            long parserStartedAt = SystemClock.elapsedRealtime();
            OfferParseResult result = accessibilityCaptureSource.parse(snapshot, captureActive);
            long parserDurationMillis = SystemClock.elapsedRealtime() - parserStartedAt;
            if (!monitoringCaptureGate.isAuthorized(request.authorizationToken)
                    || config == null || !config.monitoringEnabled()) {
                return null;
            }
            DiagnosticLogStore.recordParserResult(this, result);
            if (captureActive) recordParserDiagnostics(snapshot, result, request, activePackage, windowMetadata,
                    parserDurationMillis, monitoringEnabled, window,
                    queueMillis, treeReadMillis);
            return result;
        } catch (RuntimeException exception) {
            if (!monitoringCaptureGate.isAuthorized(request.authorizationToken)
                    || config == null || !config.monitoringEnabled()) return null;
            DiagnosticLogStore.record(this, "DA_ACCESSIBILITY", "PROCESSING_ERROR",
                    "exception=" + exception.getClass().getSimpleName());
            if (captureStore != null) captureStore.record("PROCESSING_EXCEPTION", DiagnosticCaptureStore.object(
                    "exception", exception.getClass().getSimpleName(), "stage", "parser", "window_id", window.id));
            if (captureStore != null && captureStore.isActive()) {
                String fingerprint = window.id + "|" + AccessibilityTreeReader.contentFingerprint(snapshot);
                if (captureStore.shouldCaptureTreeSnapshot(Integer.toString(window.id), fingerprint,
                        true, request.isWindowTransition())) {
                    captureStore.record("UBER_TREE_SNAPSHOT", DiagnosticCaptureStore.object(
                            "event_type", request.eventType, "event_package", request.sourcePackage,
                            "active_package", activePackage, "window_id", window.id,
                            "window_type", window.type, "window_layer", window.layer,
                            "window_active", window.active, "window_focused", window.focused,
                            "node_count", snapshot.size(),
                            "parser_exception", exception.getClass().getSimpleName(),
                            "tree", AccessibilityTreeReader.diagnosticTree(snapshot), "windows", windowMetadata));
                }
            }
            return null;
        }
    }

    private OfferApplicationResult applyOfferResult(OfferParseResult result, long startedAt,
                                                     String snapshotOrigin, int windowId,
                                                     String correlationId, long authorizationToken) {
        if (!monitoringCaptureGate.isAuthorized(authorizationToken)) {
            recordOfferApplicationDecision(correlationId, snapshotOrigin, windowId, authorizationToken,
                    false, result == null ? java.util.Set.of() : result.foundFields(),
                    OfferApplicationResult.rejected("monitoring_authorization_revoked"));
            return OfferApplicationResult.rejected("monitoring_authorization_revoked");
        }
        if (result == null || !result.accepted()) {
            String rejection = result == null ? "parser_unavailable" : result.rejectionReason();
            OfferApplicationResult application = OfferApplicationResult.rejected("parser_did_not_accept_candidate");
            recordOfferApplicationDecision(correlationId, snapshotOrigin, windowId, authorizationToken,
                    false, result == null ? java.util.Set.of() : result.foundFields(), application, rejection);
            if (monitoringCaptureGate.isAuthorized(authorizationToken)) processMissing(rejection, startedAt);
            return application;
        }
        OfferApplicationResult application = applyOffer(result.offer(), result.contextEvidence(), startedAt,
                snapshotOrigin, windowId, correlationId, authorizationToken);
        recordOfferApplicationDecision(correlationId, snapshotOrigin, windowId, authorizationToken,
                true, result.foundFields(), application);
        return application;
    }

    private void recordOfferApplicationDecision(String correlationId, String snapshotOrigin, int windowId,
                                               long monitoringGeneration, boolean parserAccepted,
                                               java.util.Set<String> foundFields,
                                               OfferApplicationResult application) {
        recordOfferApplicationDecision(correlationId, snapshotOrigin, windowId, monitoringGeneration,
                parserAccepted, foundFields, application, null);
    }

    private void recordOfferApplicationDecision(String correlationId, String snapshotOrigin, int windowId,
                                               long monitoringGeneration, boolean parserAccepted,
                                               java.util.Set<String> foundFields,
                                               OfferApplicationResult application, String parserRejection) {
        if (captureStore == null || !captureStore.isActive()) return;
        captureStore.record("OFFER_APPLICATION_DECISION", DiagnosticCaptureStore.object(
                "correlation_id", correlationId, "snapshot_origin", snapshotOrigin,
                "window_id", windowId, "monitoring_generation", monitoringGeneration,
                "parser_accepted", parserAccepted, "parser_rejection", parserRejection,
                "found_fields", DiagnosticCaptureStore.array(foundFields),
                "context_authorized", application.contextAuthorized,
                "lifecycle_transitioned", application.lifecycleTransitioned,
                "overlay_requested", application.overlayRequested,
                "overlay_visible", overlay != null && overlay.isVisible(),
                "reason", application.reason));
    }

    private void updateUberPageContext(List<AccessibilityNode> snapshot, String source,
                                       boolean authoritativeForegroundSnapshot, int windowId,
                                       long observedAt) {
        UberPageContextDetector.Page detected = pageContextDetector.detect(snapshot);
        long now = observedAt > 0 ? observedAt : SystemClock.elapsedRealtime();
        pageContextTracker.observeUberWindow(windowId, now);
        UberPageContextDetector.Page previous = uberPageContext;
        UberPageContextTracker.PageObservation observation = pageContextTracker.observePage(detected, windowId, now);
        UberPageContextDetector.Page currentObserved = observation.observed();
        uberPageContext = currentObserved;
        String reason = currentObserved == UberPageContextDetector.Page.HOME
                ? "selected_home_tab" : currentObserved == UberPageContextDetector.Page.OTHER
                ? "selected_non_home_tab" : "home_tab_unconfirmed";
        if (previous != currentObserved) {
            DiagnosticLogStore.record(this, "DA_PAGE", "UBER_PAGE_CONTEXT",
                    "page=" + currentObserved.name() + "; effective=" + observation.effective().name()
                            + "; reason=" + reason + "; source=" + safeReason(source));
            if (captureStore != null && captureStore.isActive()) {
                captureStore.record("UBER_PAGE_CONTEXT", DiagnosticCaptureStore.object(
                        "from", previous.name(), "observed", currentObserved.name(),
                        "last_confirmed", observation.lastConfirmed().name(),
                        "effective", observation.effective().name(), "reason", reason,
                        "source", source, "window_id", windowId,
                        "authoritative_foreground_snapshot", authoritativeForegroundSnapshot,
                        "invalidation_reason", observation.invalidationReason()));
            }
        }
        if (currentObserved == UberPageContextDetector.Page.OTHER
                && previous != UberPageContextDetector.Page.OTHER) {
            revokeOfferOverlayAuthorization("confirmed_other_uber_tab");
            recordPageContextInvalidation("selected_non_home_tab", source);
            invalidateVisualCaptureRequests();
            activeOfferEvidence = OfferContextEvidence.none();
            disableLifecycleOnAnalysis("uber_page_other");
            hideOverlay("uber_page_not_home");
        } else if (currentObserved == UberPageContextDetector.Page.HOME && previous != currentObserved
                && config != null && config.monitoringEnabled()) {
            requestForegroundPollSoon();
        }
    }

    private OfferApplicationResult applyOffer(TripOffer newOffer, OfferContextEvidence evidence,
                                               long startedAt, String snapshotOrigin,
                                               int windowId, String correlationId, long authorizationToken) {
        String correlation = correlationId == null ? "offer:" + windowId + ":" + startedAt : correlationId;
        if (newOffer == null || lifecycle == null || config == null || !config.monitoringEnabled()
                || !monitoringCaptureGate.isAuthorized(authorizationToken)) {
            return OfferApplicationResult.rejected("monitoring_authorization_or_service_not_ready");
        }
        if (uberForegroundAuthorizationKnown && !uberForegroundAuthorized) {
            revokeOfferOverlayAuthorization("uber_not_foreground");
            hideOverlay("uber_not_foreground");
            return OfferApplicationResult.blocked("uber_not_foreground");
        }
        long now = SystemClock.elapsedRealtime();
        UberPageContextTracker.AuthorizationDecision pageDecision =
                pageContextTracker.authorize(evidence, now, windowId);
        recordPageContextDecision(pageDecision, snapshotOrigin, correlation, authorizationToken);
        if (!pageDecision.allowed()) {
            if (now - lastPageSuppressionDiagnosticAt >= 5_000) {
                if (captureStore != null && captureStore.isActive()) {
                    captureStore.record("OFFER_SUPPRESSED_PAGE_CONTEXT", DiagnosticCaptureStore.object(
                            "correlation_id", correlation, "observed", pageDecision.observed().name(),
                            "last_confirmed", pageDecision.lastConfirmed().name(),
                            "effective", pageDecision.effective().name(), "snapshot_origin", snapshotOrigin,
                            "reason", pageDecision.reason(), "evidence_fields", pageDecision.evidenceFields()));
                }
                DiagnosticLogStore.record(this, "DA_OFFER", "OFFER_SUPPRESSED_PAGE_CONTEXT",
                        "page=" + pageDecision.effective().name() + "; reason=" + safeReason(pageDecision.reason())
                                + "; source=" + safeReason(snapshotOrigin));
                lastPageSuppressionDiagnosticAt = now;
            }
            if (overlay != null && overlay.isVisible()
                    && pageDecision.effective() == UberPageContextDetector.Page.OTHER) {
                hideOverlay("uber_page_not_home");
            }
            return OfferApplicationResult.blocked(pageDecision.reason());
        }
        OfferApplicationResult revoked = rejectIfMonitoringAuthorizationRevoked(
                authorizationToken, "before_lifecycle");
        if (revoked != null) return revoked;
        OfferLifecycleMachine.ObservationSource observationSource = observationSource(snapshotOrigin);
        OfferLifecycleEvent transition = lifecycle.observe(Optional.of(newOffer), SystemClock.uptimeMillis(),
                observationSource);
        revoked = rejectIfMonitoringAuthorizationRevoked(authorizationToken, "during_lifecycle");
        if (revoked != null) return revoked;
        recordLifecycle(transition, transition.offer(), correlation);
        recordFieldDecisions(transition, observationSource, snapshotOrigin, correlation);
        if (!transition.transitioned()) {
            activeOfferSnapshot = transition.offer();
            activeOfferEvidence = activeOfferEvidence.merge(evidence);
            authorizeActiveOfferForOverlay(authorizationToken, transition.sessionId(),
                    transition.offer(), activeOfferEvidence, windowId);
            if (overlay != null) overlay.keepAlive(transition.sessionId());
            DiagnosticLogStore.recordProcessingTime(this, SystemClock.elapsedRealtime() - startedAt);
            return new OfferApplicationResult(true, false, false, "duplicate_or_unchanged_offer");
        }
        logTransition(transition);
        if (transition.state() == OfferLifecycleState.OFFER_DISAPPEARED) {
            revokeOfferOverlayAuthorization("offer_disappeared");
            activeOfferSnapshot = null;
            activeOfferEvidence = OfferContextEvidence.none();
            invalidateVisualCaptureRequests();
            hideOverlay("offer_disappeared");
            DiagnosticLogStore.recordProcessingTime(this, SystemClock.elapsedRealtime() - startedAt);
            return new OfferApplicationResult(true, true, false, "offer_disappeared");
        }

        TripOffer offer = transition.offer();
        RideMetrics metrics = calculator.calculate(offer);
        var thresholds = config.loadThresholds();
        ClassificationResult classification = classificationService.classify(
                metrics, offer.passengerRating(), offer.pickupDistanceKm(), thresholds);
        revoked = rejectIfMonitoringAuthorizationRevoked(authorizationToken, "before_overlay_request");
        if (revoked != null) return revoked;
        activeOfferSnapshot = offer;
        if (transition.state() == OfferLifecycleState.OFFER_DETECTED) {
            activeOfferEvidence = evidence;
            DiagnosticLogStore.recordOffer(this, offer, metrics, classification.incomplete());
            startForegroundWatch();
            recordOfferRecognition(offer, transition.sessionId(), snapshotOrigin, classification);
        } else {
            activeOfferEvidence = activeOfferEvidence.merge(evidence);
            DiagnosticLogStore.updateLastOffer(this, offer, metrics);
        }
        long authorizationRevision = authorizeActiveOfferForOverlay(authorizationToken,
                transition.sessionId(), offer, activeOfferEvidence, windowId);
        DiagnosticLogStore.record(this, "DA_CALCULATOR", "CLASSIFIED",
                "overall=" + classification.overallSignal() + "; incomplete=" + classification.incomplete()
                        + "; pickup_distance="
                        + classification.indicators().get(Indicator.PICKUP_DISTANCE).signal());
        recordOfferClassification(offer, transition.sessionId(), snapshotOrigin, metrics, classification, thresholds);
        if (overlay == null) overlay = createOverlayController();
        simulationEpoch++;
        long overlayRequestedAt = SystemClock.elapsedRealtime();
        overlay.show(offer, metrics, classification, transition.sessionId(), false, correlation,
                authorizationRevision, authorizationToken);
        if (captureStore != null && captureStore.isActive()) {
            captureStore.record("OFFER_TO_OVERLAY_REQUEST", DiagnosticCaptureStore.object(
                    "correlation_id", correlation,
                    "offer_session_id", transition.sessionId(),
                    "authorization_revision", authorizationRevision,
                    "monitoring_generation", authorizationToken,
                    "offer_window_id", windowId,
                    "snapshot_origin", snapshotOrigin, "event_received_elapsed_ms", startedAt,
                    "overlay_request_elapsed_ms", overlayRequestedAt,
                    "event_to_overlay_request_ms", Math.max(0, overlayRequestedAt - startedAt),
                    "authorization_observed_context", pageDecision.observed().name(),
                    "authorization_effective_context", pageDecision.effective().name(),
                    "authorization_reason", pageDecision.reason(),
                    "foreground_authorized", uberForegroundAuthorized,
                    "external_application_active", externalApplicationActive,
                    "overlay_enabled", config.overlayEnabled(),
                    "initial_offer_display", transition.state() == OfferLifecycleState.OFFER_DETECTED));
        }
        return new OfferApplicationResult(true, true, true, "overlay_show_requested");
    }

    private OfferApplicationResult rejectIfMonitoringAuthorizationRevoked(long monitoringGeneration,
                                                                            String stage) {
        if (monitoringCaptureGate.isAuthorized(monitoringGeneration)) return null;
        String reason = "monitoring_authorization_revoked_" + safeReason(stage);
        disableLifecycle(reason);
        if (captureStore != null && captureStore.isActive()) {
            captureStore.record("OFFER_APPLICATION_REVOKED", DiagnosticCaptureStore.object(
                    "stage", stage, "reason", reason,
                    "monitoring_generation", monitoringGeneration));
        }
        return OfferApplicationResult.rejected(reason);
    }

    private void recordPageContextDecision(UberPageContextTracker.AuthorizationDecision decision,
                                           String source, String correlationId, long monitoringGeneration) {
        if (captureStore == null || !captureStore.isActive() || decision == null) return;
        captureStore.record("PAGE_CONTEXT_DECISION", DiagnosticCaptureStore.object(
                "correlation_id", correlationId, "observed", decision.observed().name(),
                "monitoring_generation", monitoringGeneration,
                "authorization_observed_context", decision.observed().name(),
                "authorization_effective_context", decision.effective().name(),
                "last_confirmed", decision.lastConfirmed().name(), "effective", decision.effective().name(),
                "last_confirmed_age_ms", decision.lastConfirmedAgeMillis(),
                "uber_window_age_ms", decision.uberWindowAgeMillis(),
                "uber_window_continuous", decision.windowContinuous(),
                "observed_window_id", decision.observedWindowId(),
                "candidate_window_id", decision.candidateWindowId(),
                "uber_window_ids", DiagnosticCaptureStore.array(decision.uberWindowIds()),
                "source", source, "authorized", decision.allowed(), "reason", decision.reason(),
                "invalidation_this_decision", decision.invalidationThisDecision(),
                "invalidation_reason", decision.invalidationReason(),
                "parser_accepted", decision.parserAccepted(),
                "explicit_offer_cue", decision.explicitOfferCue(),
                "structured_offer_card", decision.structuredOfferCard(),
                "strong_independent_evidence", decision.strongIndependentEvidence(),
                "evidence_fields", DiagnosticCaptureStore.array(decision.evidenceFields()),
                "route_field_count", decision.routeFieldCount()));
    }

    private void recordPageContextInvalidation(String reason, String source) {
        if (captureStore != null && captureStore.isActive()) {
            captureStore.record("PAGE_CONTEXT_INVALIDATED", DiagnosticCaptureStore.object(
                    "reason", reason, "source", source, "observed", pageContextTracker.observed().name(),
                    "effective", pageContextTracker.effective(SystemClock.elapsedRealtime()).name()));
        }
        DiagnosticLogStore.record(this, "DA_PAGE", "PAGE_CONTEXT_INVALIDATED",
                "reason=" + safeReason(reason) + "; source=" + safeReason(source));
    }

    private void invalidatePageContext(String reason) {
        revokeOfferOverlayAuthorization(reason);
        pageContextTracker.reset(reason);
        uberPageContext = UberPageContextDetector.Page.UNKNOWN;
        activeOfferEvidence = OfferContextEvidence.none();
        recordPageContextInvalidation(reason, "service_lifecycle");
    }

    private record OfferApplicationResult(boolean contextAuthorized, boolean lifecycleTransitioned,
                                          boolean overlayRequested, String reason) {
        static OfferApplicationResult rejected(String reason) {
            return new OfferApplicationResult(false, false, false, reason);
        }
        static OfferApplicationResult blocked(String reason) {
            return new OfferApplicationResult(false, false, false, reason);
        }
    }

    private void processMissing(String reason, long startedAt) {
        OfferLifecycleEvent event = lifecycle.observe(Optional.empty(), SystemClock.uptimeMillis());
        recordLifecycle(event, event.offer());
        DiagnosticLogStore.record(this, "DA_OFFER", "OFFER_CANDIDATE_MISSING", "reason=" + safeReason(reason));
        if (event.transitioned()) {
            logTransition(event);
            if (event.state() == OfferLifecycleState.OFFER_DISAPPEARED) {
                revokeOfferOverlayAuthorization("offer_disappeared");
                activeOfferSnapshot = null;
                activeOfferEvidence = OfferContextEvidence.none();
                invalidateVisualCaptureRequests();
                hideOverlay("offer_disappeared");
            }
        }
        DiagnosticLogStore.recordProcessingTime(this, SystemClock.elapsedRealtime() - startedAt);
    }

    /** Polls Uber-owned windows even before the first offer has been recognized. */
    private void runForegroundPoll() {
        if (!foregroundPollPolicy.begin()) return;
        long pollStartedAt = SystemClock.elapsedRealtime();
        long authorizationToken = monitoringCaptureGate.tokenIfEnabled();
        lastPollStartedAt = pollStartedAt;
        boolean uberVisible = false;
        int uberWindowCount = 0;
        boolean snapshotChanged = false;
        boolean relevantSnapshotChanged = false;
        boolean contextInvalidatedThisPoll = false;
        WindowSnapshot windows = null;
        try {
            if (paused || shuttingDown || !connected || config == null || !config.monitoringEnabled()
                    || !monitoringCaptureGate.isAuthorized(authorizationToken)) return;
            windows = findUberWindowRoots();
            if (!monitoringCaptureGate.isAuthorized(authorizationToken)) return;
            boolean foregroundWasAuthorized = uberForegroundAuthorizationKnown && uberForegroundAuthorized;
            uberVisible = windows.uberWindowVisible;
            uberWindowCount = windows.roots.size();
            uberForegroundAuthorizationKnown = true;
            uberForegroundAuthorized = windows.foregroundAuthorized;
            externalApplicationActive = windows.foreignApplicationActive;
            uberForegroundAuthorizationObservedAt = SystemClock.elapsedRealtime();
            List<Integer> uberWindowIds = new java.util.ArrayList<>(windows.roots.size());
            for (WindowRoot window : windows.roots) uberWindowIds.add(window.id);
            UberPageContextTracker.WindowObservation windowObservation =
                    pageContextTracker.observeUberWindows(uberWindowIds, SystemClock.elapsedRealtime());
            if (windowObservation.contextInvalidated()) {
                recordPageContextInvalidation(windowObservation.invalidationReason(), "foreground_poll");
                disableLifecycleOnAnalysis("page_context_" + safeReason(windowObservation.invalidationReason()));
                hideOverlay("uber_context_continuity_lost");
                contextInvalidatedThisPoll = true;
            }
            if (!uberVisible || !windows.foregroundAuthorized) {
                revokeOfferOverlayAuthorization(uberVisible ? "foreign_application_foreground"
                        : "uber_window_not_visible");
                invalidateVisualCaptureRequests();
                hideOverlay(uberVisible ? "uber_not_foreground" : "uber_not_visible");
                if (foregroundWasAuthorized && !contextInvalidatedThisPoll) {
                    invalidatePageContext("uber_foreground_authorization_lost");
                    disableLifecycleOnAnalysis("uber_foreground_authorization_lost");
                }
                if (captureStore != null && captureStore.isActive()) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastPollStatusAt >= 5_000) {
                        captureStore.record("ACTIVE_WINDOW_NOT_UBER", DiagnosticCaptureStore.object(
                                "reason", uberVisible ? "foreign_application_foreground" : "no_accessible_uber_window",
                                "source", "foreground_poll", "uber_window_visible", uberVisible,
                                "foreground_authorized", false, "poll_elapsed_ms", pollStartedAt));
                        lastPollStatusAt = now;
                    }
                }
                if (activeOfferSnapshot != null) processMissing(
                        uberVisible ? "uber_not_foreground" : "uber_window_unavailable", pollStartedAt);
                return;
            }

            windows.roots.sort((left, right) -> {
                int focusedOrder = Boolean.compare(right.focused, left.focused);
                if (focusedOrder != 0) return focusedOrder;
                int activeOrder = Boolean.compare(right.active, left.active);
                if (activeOrder != 0) return activeOrder;
                return Integer.compare(right.layer, left.layer);
            });
            OfferCaptureStrategy strategy = config.offerCaptureStrategy();
            if (strategy == OfferCaptureStrategy.OCR_ONLY) {
                int pageRoots = Math.min(MAX_POLL_WINDOWS, windows.roots.size());
                for (int index = 0; index < pageRoots; index++) {
                    if (!monitoringCaptureGate.isAuthorized(authorizationToken)) return;
                    WindowRoot pageWindow = windows.roots.get(index);
                    AccessibilityNodeInfo pageRoot = pageWindow.root;
                    pageWindow.root = null;
                    if (pageRoot == null) continue;
                    List<AccessibilityNode> pageSnapshot;
                    try {
                        pageSnapshot = treeReader.read(pageRoot, MAX_POLL_NODES);
                    } catch (RuntimeException exception) {
                        if (captureStore != null && captureStore.isActive()) {
                            captureStore.record("PROCESSING_EXCEPTION", DiagnosticCaptureStore.object(
                                    "exception", exception.getClass().getSimpleName(),
                                    "stage", "page_context_tree_read", "window_id", pageWindow.id));
                        }
                        continue;
                    }
                    if (!monitoringCaptureGate.isAuthorized(authorizationToken)) return;
                    updateUberPageContext(pageSnapshot, "uber_window_poll_ocr_only",
                            pageWindow.active || pageWindow.focused, pageWindow.id,
                            SystemClock.elapsedRealtime());
                }
                WindowRoot target = windows.roots.get(0);
                requestVisualCapture(target.id, "foreground_poll_ocr_only", null, true, pollStartedAt,
                        authorizationToken);
                return;
            }
            int examined = Math.min(MAX_POLL_WINDOWS, windows.roots.size());
            OfferParseResult selectedOffer = null;
            int selectedOfferWindowId = -1;
            int selectedScore = Integer.MIN_VALUE;
            String rejectionReason = "empty_uber_tree";
            boolean parsedWindow = false;
            boolean unchangedWindow = false;
            for (int index = 0; index < examined; index++) {
                if (paused || shuttingDown || !config.monitoringEnabled()
                        || !monitoringCaptureGate.isAuthorized(authorizationToken)) break;
                WindowRoot window = windows.roots.get(index);
                AccessibilityNodeInfo root = window.root;
                window.root = null;
                long captureStartedAt = SystemClock.elapsedRealtime();
                List<AccessibilityNode> snapshot;
                try {
                    snapshot = treeReader.read(root, MAX_POLL_NODES);
                } catch (RuntimeException exception) {
                    if (captureStore != null && captureStore.isActive()) {
                        captureStore.record("PROCESSING_EXCEPTION", DiagnosticCaptureStore.object(
                                "exception", exception.getClass().getSimpleName(), "stage", "poll_tree_read",
                                "window_id", window.id));
                    }
                    continue;
                }
                if (!monitoringCaptureGate.isAuthorized(authorizationToken)) return;
                long captureFinishedAt = SystemClock.elapsedRealtime();
                if (snapshot.isEmpty()) {
                    if (captureStore != null && captureStore.isActive()) {
                        captureStore.recordSnapshotSkipped(pollStartedAt, "empty_polled_uber_window");
                    }
                    continue;
                }
                String fingerprint = AccessibilityTreeReader.contentFingerprint(snapshot);
                String prior = lastSnapshotFingerprints.get(window.id);
                if (fingerprint.equals(prior)) {
                    unchangedWindow = true;
                    if (captureStore != null && captureStore.isActive()) {
                        captureStore.recordSnapshotSkipped(pollStartedAt, "unchanged_polled_uber_window");
                    }
                    continue;
                }

                snapshotChanged = true;
                relevantSnapshotChanged |= EventRequest.snapshotRelevance(snapshot) >= 5;
                long eventUptime = SystemClock.uptimeMillis();
                EventRequest request = new EventRequest(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                        pollStartedAt, captureStartedAt, captureFinishedAt, eventUptime, 0,
                        true, snapshot.size() < MAX_POLL_NODES, snapshot.size() >= MAX_POLL_NODES,
                        "uber_window_poll", UBER_PACKAGE, "", null,
                        window.id, window.type, window.layer, window.active, window.focused,
                        AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE, authorizationToken, snapshot);
                OfferParseResult result = captureSnapshot(request, false);
                if (result == null) continue;
                parsedWindow = true;
                if (result.accepted()) {
                    int score = result.foundFields().size() * 10
                            + (window.focused ? 2 : window.active ? 1 : 0);
                    if (score > selectedScore) {
                        selectedOffer = result;
                        selectedScore = score;
                        selectedOfferWindowId = window.id;
                    }
                } else if (rejectionReason.equals("empty_uber_tree")) {
                    rejectionReason = result.rejectionReason();
                }
            }
            if (!monitoringCaptureGate.isAuthorized(authorizationToken)) return;
            if (selectedOffer != null) {
                applyOfferResult(selectedOffer, pollStartedAt, "uber_window_poll", selectedOfferWindowId,
                        "poll:" + selectedOfferWindowId + ":" + pollStartedAt, authorizationToken);
                if (strategy == OfferCaptureStrategy.COMPARATIVE) {
                    requestVisualCapture(selectedOfferWindowId, "comparative_foreground_poll",
                            selectedOffer, true, pollStartedAt, authorizationToken);
                }
            } else if (strategy.usesVisualCapture()) {
                WindowRoot target = windows.roots.get(0);
                requestVisualCapture(target.id, "foreground_poll_fallback", null, true, pollStartedAt,
                        authorizationToken);
            } else if (snapshotChanged && parsedWindow
                    && (activeOfferSnapshot == null || !unchangedWindow)) {
                processMissing(rejectionReason, pollStartedAt);
            }
        } catch (RuntimeException exception) {
            if (captureStore != null && captureStore.isActive()) {
                captureStore.record("POLL_EXCEPTION", DiagnosticCaptureStore.object(
                        "exception", exception.getClass().getSimpleName(),
                        "stage", "uber_window_poll"));
            }
        } finally {
            if (windows != null) windows.recycle();
            lastPollCompletedAt.set(SystemClock.elapsedRealtime());
            long delay = foregroundPollPolicy.finish(uberVisible, relevantSnapshotChanged);
            if (pollRequestedSoon.getAndSet(false)) delay = Math.min(delay, fastPollDelayMillis());
            Handler handler = analysisHandler;
            if (handler != null && foregroundPollPolicy.enabled() && !paused && !shuttingDown) {
                handler.removeCallbacks(foregroundWatch);
                handler.postDelayed(foregroundWatch, delay);
            }
            if (captureStore != null && captureStore.isActive()) {
                long now = SystemClock.elapsedRealtime();
                if (snapshotChanged || now - lastPollTimingAt >= 5_000) {
                    captureStore.record("POLL_CYCLE", DiagnosticCaptureStore.object(
                            "uber_visible", uberVisible, "snapshot_changed", snapshotChanged,
                            "foreground_authorized", uberForegroundAuthorized,
                            "external_application_active", externalApplicationActive,
                            "foreground_authorization_age_ms", uberForegroundAuthorizationObservedAt <= 0
                                    ? null : Math.max(0, now - uberForegroundAuthorizationObservedAt),
                            "relevant_snapshot_changed", relevantSnapshotChanged,
                            "queue_depth", pendingSnapshots.size(), "next_delay_ms", delay,
                            "cycle_ms", now - pollStartedAt,
                            "uber_window_count", uberWindowCount,
                            "roots_examined", Math.min(MAX_POLL_WINDOWS, uberWindowCount),
                            "roots_omitted", Math.max(0, uberWindowCount - MAX_POLL_WINDOWS),
                            "windows", windows == null ? new JSONArray() : windows.metadata,
                            "diagnostic_writer_queue_ms", captureStore.lastWriteQueueMillis(),
                            "diagnostic_writer_append_ms", captureStore.lastWriteDurationMillis()));
                    lastPollTimingAt = now;
                }
                recordRuntimeHealthIfDue(now);
            }
        }
    }

    private void recordRuntimeHealthIfDue(long nowElapsed) {
        if (nowElapsed - lastRuntimeHealthAt < 60_000) return;
        lastRuntimeHealthAt = nowElapsed;
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        captureStore.record("RUNTIME_HEALTH", DiagnosticCaptureStore.object(
                "pss_kb", Debug.getPss(), "java_heap_used_bytes", heapUsed,
                "java_heap_max_bytes", runtime.maxMemory(),
                "native_heap_allocated_bytes", Debug.getNativeHeapAllocatedSize(),
                "diagnostic_writer_queue_ms", captureStore.lastWriteQueueMillis(),
                "diagnostic_writer_append_ms", captureStore.lastWriteDurationMillis(),
                "pending_diagnostic_write_bytes", captureStore.pendingWriteBytes()));
    }

    private boolean isUberWindowActive() {
        if (!connected) return false;
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            return root != null && root.getPackageName() != null
                    && UBER_PACKAGE.contentEquals(root.getPackageName());
        } catch (RuntimeException ignored) {
            return false;
        } finally {
            if (root != null) root.recycle();
        }
    }

    private void disableLifecycle(String reason) {
        revokeOfferOverlayAuthorization(reason);
        simulationEpoch++;
        Handler handler = analysisHandler;
        if (handler != null) handler.post(() -> disableLifecycleOnAnalysis(reason));
        else activeOfferSnapshot = null;
    }

    private void disableLifecycleOnAnalysis(String reason) {
        revokeOfferOverlayAuthorization(reason);
        activeOfferEvidence = OfferContextEvidence.none();
        if (lifecycle == null) {
            activeOfferSnapshot = null;
            return;
        }
        OfferLifecycleEvent event = lifecycle.disable();
        activeOfferSnapshot = null;
        if (event.transitioned()) {
            DiagnosticLogStore.record(this, "DA_OFFER", "OFFER_LIFECYCLE_RESET", "reason=" + reason);
            logTransition(event);
        }
    }

    private void startForegroundWatch() {
        if (config == null || !config.monitoringEnabled() || !monitoringCaptureGate.isEnabled()
                || paused || shuttingDown) return;
        Handler handler = analysisHandler;
        if (handler == null) return;
        boolean wasEnabled = foregroundPollPolicy.enabled();
        if (!wasEnabled) foregroundPollPolicy.enable();
        foregroundPollPolicy.signalActivity();
        if (foregroundPollPolicy.inFlight()) {
            pollRequestedSoon.set(true);
            return;
        }
        handler.removeCallbacks(foregroundWatch);
        handler.postDelayed(foregroundWatch, wasEnabled ? fastPollDelayMillis() : 0);
    }

    private void requestForegroundPollSoon() {
        if (config == null || !config.monitoringEnabled() || !monitoringCaptureGate.isEnabled()
                || paused || shuttingDown) return;
        Handler handler = analysisHandler;
        if (handler == null) return;
        if (!foregroundPollPolicy.enabled()) foregroundPollPolicy.enable();
        foregroundPollPolicy.signalActivity();
        if (foregroundPollPolicy.inFlight()) {
            pollRequestedSoon.set(true);
            return;
        }
        handler.removeCallbacks(foregroundWatch);
        handler.postDelayed(foregroundWatch, fastPollDelayMillis());
    }

    private long fastPollDelayMillis() {
        long lastPoll = lastPollStartedAt;
        if (lastPoll <= 0) return 75;
        long elapsed = Math.max(0, SystemClock.elapsedRealtime() - lastPoll);
        return Math.max(75, ForegroundPollPolicy.FAST_INTERVAL_MILLIS - elapsed);
    }

    private void stopForegroundWatch() {
        foregroundPollPolicy.disable();
        pollRequestedSoon.set(false);
        Handler handler = analysisHandler;
        if (handler != null) handler.removeCallbacks(foregroundWatch);
        mainHandler.removeCallbacks(foregroundWatch);
    }

    private void logTransition(OfferLifecycleEvent event) {
        if (event == null || !event.transitioned()) return;
        DiagnosticLogStore.record(this, "DA_OFFER", "LIFECYCLE_TRANSITION",
                "state=" + event.state() + "; session=" + event.sessionId() + "; reason=" + event.reason());
    }

    private void recordOfferRecognition(TripOffer offer, long offerSessionId, String source,
                                        ClassificationResult classification) {
        if (captureStore == null || !captureStore.isActive()) return;
        List<String> available = new java.util.ArrayList<>();
        List<String> unavailable = new java.util.ArrayList<>();
        for (TripOffer.Field field : TripOffer.Field.values()) {
            (offer.hasValue(field) ? available : unavailable).add(field.name());
        }
        captureStore.record("OFFER_RECOGNIZED", DiagnosticCaptureStore.object(
                "offer_session_id", offerSessionId, "source", source,
                "amount", offer.offeredAmount(),
                "category", DiagnosticTextSanitizer.sanitizeCategory(offer.category()),
                "rating", offer.passengerRating(), "pickup_km", offer.pickupDistanceKm(),
                "pickup_minutes", offer.pickupEtaMinutes(), "trip_km", offer.tripDistanceKm(),
                "trip_minutes", offer.tripDurationMinutes(),
                "available_fields", DiagnosticCaptureStore.array(available),
                "unavailable_fields", DiagnosticCaptureStore.array(unavailable),
                "initially_incomplete", classification.incomplete()));
    }

    private void recordOfferClassification(TripOffer offer, long offerSessionId, String source,
                                           RideMetrics metrics, ClassificationResult classification,
                                           ThresholdConfig thresholds) {
        if (captureStore == null || !captureStore.isActive()) return;
        JSONObject indicators = new JSONObject();
        for (Map.Entry<com.driverassistant.domain.Indicator, com.driverassistant.domain.IndicatorResult> entry
                : classification.indicators().entrySet()) {
            try {
                indicators.put(entry.getKey().name(), DiagnosticCaptureStore.object(
                        "value", entry.getValue().value(), "signal", entry.getValue().signal().name(),
                        "enabled", entry.getValue().enabled()));
            } catch (org.json.JSONException ignored) { /* Preserve the other indicators. */ }
        }
        captureStore.record("OFFER_CLASSIFICATION", DiagnosticCaptureStore.object(
                "offer_session_id", offerSessionId, "source", source,
                "overall_signal", classification.overallSignal().name(),
                "incomplete", classification.incomplete(), "individual_only", classification.individualOnly(),
                "amount", offer.offeredAmount(), "rating", offer.passengerRating(),
                "pickup_distance_km", offer.pickupDistanceKm(),
                "pickup_distance_thresholds", DiagnosticCaptureStore.object(
                        "green_up_to_km", thresholds.pickupDistanceGreenUpTo(),
                        "red_above_km", thresholds.pickupDistanceRedAbove(),
                        "enabled", thresholds.pickupDistanceEnabled()),
                "total_km", metrics.totalDistanceKm(), "total_minutes", metrics.totalDurationMinutes(),
                "indicators", indicators));
    }

    private void recordFieldDecisions(OfferLifecycleEvent event,
                                      OfferLifecycleMachine.ObservationSource source, String snapshotOrigin,
                                      String correlationId) {
        if (captureStore == null || !captureStore.isActive() || event.fieldDecisions().isEmpty()) return;
        for (OfferLifecycleEvent.FieldDecision decision : event.fieldDecisions()) {
            String kind = switch (decision.decision()) {
                case "accepted_enrichment" -> "OFFER_FIELD_ENRICHED";
                case "held_for_ocr_confirmation", "held_replacement_for_confirmation" -> "OFFER_FIELD_CHANGE_PENDING";
                case "accepted_repeated_ocr_change", "accepted_accessibility_change" -> "OFFER_FIELD_CONFIRMED_UPDATE";
                case "retain_valid_value_after_partial_capture", "kept_existing_within_tolerance" -> "OFFER_FIELD_RETAINED";
                default -> "OFFER_FIELD_DECISION";
            };
            captureStore.record(kind, DiagnosticCaptureStore.object(
                    "correlation_id", correlationId,
                    "offer_session_id", event.sessionId(), "field", decision.field().name(),
                    "previous_value", safeFieldValue(decision.field(), decision.previousValue()),
                    "observed_value", safeFieldValue(decision.field(), decision.observedValue()),
                    "accepted_value", safeFieldValue(decision.field(), decision.acceptedValue()),
                    "decision", decision.decision(), "confirmations", decision.confirmations(),
                    "source", decision.source(), "snapshot_origin", snapshotOrigin));
        }
        DiagnosticLogStore.record(this, "DA_OFFER", "FIELD_DECISIONS",
                "session=" + event.sessionId() + "; source=" + source.name()
                        + "; count=" + event.fieldDecisions().size() + "; reason=" + safeReason(event.reason()));
    }

    private static OfferLifecycleMachine.ObservationSource observationSource(String snapshotOrigin) {
        if (snapshotOrigin == null) return OfferLifecycleMachine.ObservationSource.ACCESSIBILITY;
        if (snapshotOrigin.contains("merged")) return OfferLifecycleMachine.ObservationSource.MIXED;
        return snapshotOrigin.contains("ocr")
                ? OfferLifecycleMachine.ObservationSource.OCR
                : OfferLifecycleMachine.ObservationSource.ACCESSIBILITY;
    }

    private static Object safeFieldValue(TripOffer.Field field, Object value) {
        if (field == TripOffer.Field.CATEGORY && value != null) {
            return DiagnosticTextSanitizer.sanitizeCategory(value.toString());
        }
        return value;
    }

    private void recordLifecycle(OfferLifecycleEvent event, TripOffer offer) {
        recordLifecycle(event, offer, null);
    }

    private void recordLifecycle(OfferLifecycleEvent event, TripOffer offer, String correlationId) {
        if (captureStore == null || !captureStore.isActive() || event == null) return;
        String session = captureStore.currentSessionId();
        if (session != null && !session.equals(lastCaptureSessionId)) {
            lastCaptureSessionId = session;
            lastLifecycleDiagnosticFingerprint = null;
            lastParserDiagnosticFingerprint = null;
            lastParserDiagnosticAt = 0;
        }
        JSONObject details = DiagnosticCaptureStore.object(
                "correlation_id", correlationId,
                "state", String.valueOf(event.state()), "transitioned", event.transitioned(),
                "session_id", event.sessionId(), "reason", event.reason(), "offer_present", offer != null,
                "amount", offer == null ? null : offer.offeredAmount(),
                "category", offer == null ? null : DiagnosticTextSanitizer.sanitizeCategory(offer.category()),
                "pickup_km", offer == null ? null : offer.pickupDistanceKm(),
                "pickup_minutes", offer == null ? null : offer.pickupEtaMinutes(),
                "trip_km", offer == null ? null : offer.tripDistanceKm(),
                "trip_minutes", offer == null ? null : offer.tripDurationMinutes(),
                "rating", offer == null ? null : offer.passengerRating());
        String fingerprint = details.toString();
        if (event.transitioned() || !fingerprint.equals(lastLifecycleDiagnosticFingerprint)) {
            captureStore.record("LIFECYCLE_RESULT", details);
            lastLifecycleDiagnosticFingerprint = fingerprint;
        }
    }

    private void recordParserDiagnostics(List<AccessibilityNode> snapshot, OfferParseResult result,
                                         EventRequest request, String activePackage, JSONArray windows,
                                         long processingMillis, boolean monitoringEnabled,
                                         WindowRoot window, long queueMillis, long treeReadMillis) {
        String correlationId = request.foregroundPoll
                ? "poll:" + window.id + ":" + request.startedAt
                : "event:" + window.id + ":" + request.startedAt;
        String fingerprint = window.id + "|" + AccessibilityTreeReader.contentFingerprint(snapshot);
        boolean candidate = AccessibilityTreeReader.containsOfferCandidate(snapshot);
        boolean structureSignal = AccessibilityTreeReader.containsOfferStructureSignal(snapshot);
        boolean relevantTextEvidence = AccessibilityTreeReader.containsRelevantDiagnosticText(snapshot);
        boolean importantChange = request.isWindowTransition()
                || "event_subtree".equals(request.snapshotOrigin)
                && request.isTextOrContentChange() && relevantTextEvidence;
        if (captureStore.shouldCaptureTreeSnapshot(Integer.toString(window.id), fingerprint,
                candidate, importantChange)) {
            captureStore.record("UBER_TREE_SNAPSHOT", DiagnosticCaptureStore.object(
                    "correlation_id", correlationId,
                    "event_type", request.eventType,
                    "event_type_name", AccessibilityEvent.eventTypeToString(request.eventType),
                    "event_package", request.sourcePackage,
                    "active_package", activePackage,
                    "event_time_uptime_ms", request.eventTimeUptimeMillis,
                    "event_age_at_receipt_ms", request.eventAgeAtReceiptMillis,
                    "event_received_elapsed_ms", request.startedAt,
                    "capture_started_elapsed_ms", request.captureStartedAt,
                    "capture_finished_elapsed_ms", request.captureFinishedAt,
                    "snapshot_origin", request.snapshotOrigin,
                    "queue_delay_ms", queueMillis, "tree_read_ms", treeReadMillis,
                    "event_window_id", request.windowId,
                    "content_change_types", request.contentChangeTypes,
                    "window_id", window.id, "window_type", window.type, "window_layer", window.layer,
                    "window_active", window.active, "window_focused", window.focused,
                    "node_count", snapshot.size(), "offer_candidate_text", candidate,
                    "offer_structure_signal", structureSignal,
                    "protected_snapshot", request.protectedSnapshot(),
                    "snapshot_truncated", request.snapshotTruncated,
                    "relevant_text_evidence", relevantTextEvidence,
                    "snapshot_trigger", request.isWindowTransition() ? "window_transition"
                            : importantChange ? "relevant_content_change" : "changed_tree",
                    "tree", AccessibilityTreeReader.diagnosticTree(snapshot), "windows", windows));
        } else {
            captureStore.recordSnapshotSkipped(request.startedAt, "unchanged_or_rate_limited_snapshot");
        }
        if (shouldRecordParserResult(result, window.id)) {
            captureStore.record("PARSER_RESULT", DiagnosticCaptureStore.object(
                    "correlation_id", correlationId,
                    "accepted", result.accepted(), "rejection_reason", result.rejectionReason(),
                    "found_fields", DiagnosticCaptureStore.array(result.foundFields()),
                    "unavailable_fields", DiagnosticCaptureStore.array(result.unavailableFields()),
                    "validation_trace", DiagnosticCaptureStore.array(result.diagnosticTrace()),
                    "monitoring_enabled", monitoringEnabled, "processing_ms", processingMillis,
                    "queue_ms", queueMillis, "tree_read_ms", treeReadMillis,
                    "snapshot_origin", request.snapshotOrigin,
                    "snapshot_truncated", request.snapshotTruncated,
                    "event_received_elapsed_ms", request.startedAt,
                    "capture_finished_elapsed_ms", request.captureFinishedAt,
                    "event_age_at_receipt_ms", request.eventAgeAtReceiptMillis,
                    "diagnostic_writer_queue_ms", captureStore.lastWriteQueueMillis(),
                    "diagnostic_writer_append_ms", captureStore.lastWriteDurationMillis(),
                    "poll_interval_fast_ms", ForegroundPollPolicy.FAST_INTERVAL_MILLIS,
                    "event_time_uptime_ms", request.eventTimeUptimeMillis,
                    "request_window_id", request.windowId, "window_id", window.id,
                    "window_type", window.type, "window_layer", window.layer,
                    "window_active", window.active, "window_focused", window.focused,
                    "offer_amount", result.offer() == null ? null : result.offer().offeredAmount(),
                    "category", result.offer() == null ? null
                            : DiagnosticTextSanitizer.sanitizeCategory(result.offer().category()),
                    "rating", result.offer() == null ? null : result.offer().passengerRating(),
                    "pickup_km", result.offer() == null ? null : result.offer().pickupDistanceKm(),
                    "pickup_minutes", result.offer() == null ? null : result.offer().pickupEtaMinutes(),
                    "trip_km", result.offer() == null ? null : result.offer().tripDistanceKm(),
                    "trip_minutes", result.offer() == null ? null : result.offer().tripDurationMinutes()));
        }
    }

    private boolean shouldRecordParserResult(OfferParseResult result, int windowId) {
        if (captureStore == null) return false;
        String session = captureStore.currentSessionId();
        if (session != null && !session.equals(lastCaptureSessionId)) {
            lastCaptureSessionId = session;
            lastLifecycleDiagnosticFingerprint = null;
            lastParserDiagnosticFingerprint = null;
            lastParserDiagnosticAt = 0;
        }
        String fingerprint = windowId + "|" + result.accepted() + "|" + result.rejectionReason() + "|"
                + result.foundFields() + "|" + result.unavailableFields() + "|" + result.diagnosticTrace();
        long now = SystemClock.elapsedRealtime();
        boolean shouldRecord = !fingerprint.equals(lastParserDiagnosticFingerprint)
                || now - lastParserDiagnosticAt >= 10_000;
        if (shouldRecord) {
            lastParserDiagnosticFingerprint = fingerprint;
            lastParserDiagnosticAt = now;
        }
        return shouldRecord;
    }

    private void recordExternalEvent(int eventType, int windowId) {
        String key = AccessibilityEvent.eventTypeToString(eventType);
        externalEventCounts.merge(key, 1, Integer::sum);
        if (captureStore == null || !captureStore.isActive()) return;
        long now = SystemClock.elapsedRealtime();
        boolean summaryDue = now - lastExternalSummaryAt >= 5_000;
        if (summaryDue) {
            captureStore.record("NON_UBER_EVENT_SUMMARY", DiagnosticCaptureStore.object(
                    "package", "external", "event_type", eventType,
                    "event_type_name", AccessibilityEvent.eventTypeToString(eventType),
                    "window_id", windowId, "active_window_is_uber", isUberWindowActive(),
                    "coalesced_counts", new JSONObject(externalEventCounts)));
            captureStore.record("TREE_NOT_CAPTURED", DiagnosticCaptureStore.object(
                    "reason", "non_uber_event_content_not_read", "event_package", "external",
                    "event_type", eventType, "coalesced_counts", new JSONObject(externalEventCounts)));
            externalEventCounts.clear();
            lastExternalSummaryAt = now;
        }
    }

    private WindowSnapshot findUberWindowRoots() {
        return findUberWindowRoots(true);
    }

    private WindowSnapshot findUberWindowRoots(boolean retainUberRoots) {
        JSONArray metadata = new JSONArray();
        List<WindowRoot> uberRoots = new java.util.ArrayList<>();
        List<AccessibilityWindowInfo> windows = null;
        boolean uberWindowVisible = false;
        boolean uberWindowActive = false;
        boolean uberWindowFocused = false;
        boolean externalOverlayActive = false;
        boolean foreignApplicationActive = false;
        try {
            windows = getWindows();
            if (windows != null) for (AccessibilityWindowInfo window : windows) {
                if (window == null) continue;
                AccessibilityNodeInfo root = null;
                try {
                    root = window.getRoot();
                    String pkg = root == null || root.getPackageName() == null
                            ? "unknown" : root.getPackageName().toString();
                    boolean active = window.isActive();
                    boolean focused = window.isFocused();
                    boolean uberWindow = UBER_PACKAGE.equals(pkg);
                    Rect bounds = new Rect();
                    if (uberWindow) window.getBoundsInScreen(bounds);
                    metadata.put(DiagnosticCaptureStore.object("id", window.getId(), "type", window.getType(),
                            "layer", window.getLayer(), "active", active, "focused", focused,
                            "root_package", uberWindow ? UBER_PACKAGE : "external",
                            "bounds", uberWindow ? bounds.flattenToString() : JSONObject.NULL));
                    if (uberWindow && root != null) {
                        uberWindowVisible = true;
                        uberWindowActive |= active;
                        uberWindowFocused |= focused;
                        if (retainUberRoots) {
                            uberRoots.add(new WindowRoot(window.getId(), window.getType(), window.getLayer(),
                                    active, focused, AccessibilityNodeInfo.obtain(root)));
                        }
                    } else if (!uberWindow && (active || focused)) {
                        if (window.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                            externalOverlayActive = true;
                        } else if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            foreignApplicationActive = true;
                        }
                    }
                } finally { if (root != null) root.recycle(); }
            }
        } catch (RuntimeException exception) {
            if (captureStore != null && captureStore.isActive()) captureStore.record("WINDOW_METADATA_ERROR",
                    DiagnosticCaptureStore.object("exception", exception.getClass().getSimpleName()));
        } finally {
            if (windows != null) for (AccessibilityWindowInfo window : windows) {
                if (window != null) window.recycle();
            }
        }
        boolean foregroundAuthorized = UberForegroundPolicy.isAuthorized(uberWindowVisible,
                isUberWindowActive(), uberWindowActive, uberWindowFocused,
                externalOverlayActive, foreignApplicationActive);
        return new WindowSnapshot(uberRoots, metadata, uberWindowVisible, foregroundAuthorized,
                foreignApplicationActive);
    }

    private static String safeClass(CharSequence value) {
        if (value == null) return "unknown";
        return value.toString().replaceAll("[^A-Za-z0-9_.$]", "");
    }

    private static final class WindowRoot {
        final int id;
        final int type;
        final int layer;
        final boolean active;
        final boolean focused;
        AccessibilityNodeInfo root;

        WindowRoot(int id, int type, int layer, boolean active, boolean focused, AccessibilityNodeInfo root) {
            this.id = id;
            this.type = type;
            this.layer = layer;
            this.active = active;
            this.focused = focused;
            this.root = root;
        }

        void recycle() { if (root != null) { root.recycle(); root = null; } }
    }

    private static final class WindowSnapshot {
        final List<WindowRoot> roots;
        final JSONArray metadata;
        final boolean uberWindowVisible;
        final boolean foregroundAuthorized;
        final boolean foreignApplicationActive;
        WindowSnapshot(List<WindowRoot> roots, JSONArray metadata, boolean uberWindowVisible,
                       boolean foregroundAuthorized, boolean foreignApplicationActive) {
            this.roots = roots;
            this.metadata = metadata;
            this.uberWindowVisible = uberWindowVisible;
            this.foregroundAuthorized = foregroundAuthorized;
            this.foreignApplicationActive = foreignApplicationActive;
        }
        void recycle() { for (WindowRoot root : roots) root.recycle(); roots.clear(); }
    }

    private record AuthorizedOfferOverlay(long revision, long monitoringGeneration, long sessionId,
                                          TripOffer offer, OfferContextEvidence evidence, int windowId) { }

    private void hideOverlay(String reason) { if (overlay != null) overlay.hide(reason); }

    private void recordAsync(String code, String detail) {
        Handler handler = analysisHandler;
        if (handler == null) return;
        handler.post(() -> DiagnosticLogStore.record(this, "DA_ACCESSIBILITY", code, detail));
    }

    private void runOverlayScenario(String scenario) {
        ensureInitialized();
        String normalized = scenario.trim().toLowerCase(java.util.Locale.ROOT);
        var thresholds = config.loadThresholds();
        double distance = 6.0;
        double minutes = 30.0;
        double greenAmount = Math.max(thresholds.perKmGreenFrom() * distance,
                thresholds.perHourGreenFrom() * minutes / 60.0);
        Double rating = (thresholds.ratingRedBelow() + thresholds.ratingGreenFrom()) / 2.0;
        double amount = greenAmount;
        if ("red".equals(normalized)) {
            if (thresholds.ratingEnabled()) rating = Math.max(0, thresholds.ratingRedBelow() - 0.2);
            else if (thresholds.perKmEnabled()) amount = Math.max(0, thresholds.perKmRedBelow() * distance - 0.01);
            else if (thresholds.perHourEnabled()) amount = Math.max(0, thresholds.perHourRedBelow() * minutes / 60.0 - 0.01);
        }
        if ("green".equals(normalized)) rating = thresholds.ratingGreenFrom();
        if ("yellow".equals(normalized)) {
            if (thresholds.ratingEnabled() && thresholds.ratingRedBelow() < thresholds.ratingGreenFrom()) {
                rating = (thresholds.ratingRedBelow() + thresholds.ratingGreenFrom()) / 2.0;
            } else if (thresholds.perHourEnabled() && thresholds.perHourRedBelow() < thresholds.perHourGreenFrom()) {
                amount = (thresholds.perHourRedBelow() + thresholds.perHourGreenFrom()) / 2.0 * minutes / 60.0;
            } else if (thresholds.perKmEnabled() && thresholds.perKmRedBelow() < thresholds.perKmGreenFrom()) {
                amount = (thresholds.perKmRedBelow() + thresholds.perKmGreenFrom()) / 2.0 * distance;
            }
        }

        TripOffer offer;
        if ("incomplete".equals(normalized)) {
            offer = new TripOffer(amount, "UberX (simulado)", null, 1.5, 8.0, null, null);
        } else if ("no_rating".equals(normalized)) {
            offer = simulatedOffer(amount, null);
        } else {
            offer = simulatedOffer(amount, rating);
        }
        simulationSessionId = nextSimulationSession--;
        long epoch = ++simulationEpoch;
        showSimulation(offer, simulationSessionId, epoch);

        if ("updated".equals(normalized)) {
            long session = simulationSessionId;
            TripOffer updated = simulatedOffer(amount + 2.0, rating);
            mainHandler.postDelayed(() -> {
                if (simulationEpoch == epoch && config.monitoringEnabled()) showSimulation(updated, session, epoch);
            }, 1_000);
        } else if ("duplicate".equals(normalized)) {
            showSimulation(offer, simulationSessionId, epoch);
        } else if ("disappearing".equals(normalized)) {
            long session = simulationSessionId;
            mainHandler.postDelayed(() -> {
                if (simulationEpoch == epoch && simulationSessionId == session) overlay.hide("simulation_disappeared");
            }, Math.max(1_000, config.offerDisappearanceToleranceMillis()));
        }
        DiagnosticLogStore.record(this, "DA_CALCULATOR", "SIMULATION_OVERLAY", "scenario=" + normalized);
    }

    private TripOffer simulatedOffer(Double amount, Double rating) {
        return new TripOffer(amount, "UberX (simulado)", rating, 1.5, 8.0, 4.5, 22.0);
    }

    private void showSimulation(TripOffer offer, long session, long epoch) {
        DiagnosticLogStore.record(this, "DA_OVERLAY", "SIMULATION_OVERLAY_CONTEXT",
                "observed_page=" + uberPageContext.name() + "; effective_page="
                        + pageContextTracker.effective(SystemClock.elapsedRealtime()).name()
                        + "; simulation_only=true");
        RideMetrics metrics = calculator.calculate(offer);
        var thresholds = config.loadThresholds();
        ClassificationResult classification = classificationService.classify(
                metrics, offer.passengerRating(), offer.pickupDistanceKm(), thresholds);
        overlay.show(offer, metrics, classification, session, true, "simulation:" + session,
                epoch, monitoringCaptureGate.tokenIfEnabled());
    }

    private void restoreRealOffer() {
        Handler handler = analysisHandler;
        if (handler == null) return;
        handler.post(() -> {
            TripOffer offer = lifecycle == null ? null : lifecycle.activeOffer();
            long monitoringGeneration = monitoringCaptureGate.tokenIfEnabled();
            if (offer == null || !config.monitoringEnabled()
                    || !monitoringCaptureGate.isAuthorized(monitoringGeneration)) return;
            String correlation = "restore:" + lifecycle.sessionId();
            UberPageContextTracker.AuthorizationDecision decision = pageContextTracker.authorize(
                    activeOfferEvidence, SystemClock.elapsedRealtime(), -1);
            recordPageContextDecision(decision, "overlay_restore", correlation, monitoringGeneration);
            if (!decision.allowed()) {
                revokeOfferOverlayAuthorization("overlay_restore:" + safeReason(decision.reason()));
                hideOverlay("overlay_restore_context_not_authorized");
                return;
            }
            activeOfferSnapshot = offer;
            AuthorizedOfferOverlay authorization = authorizedOfferOverlay;
            int offerWindowId = authorization == null ? -1 : authorization.windowId();
            long authorizationRevision = authorizeActiveOfferForOverlay(monitoringGeneration,
                    lifecycle.sessionId(), offer, activeOfferEvidence, offerWindowId);
            OverlayController.DisplayAuthorization displayAuthorization = authorizeOverlayDisplay(
                    lifecycle.sessionId(), false, offer, authorizationRevision);
            if (!displayAuthorization.authorized()) {
                hideOverlay("overlay_restore:" + safeReason(displayAuthorization.reason()));
                return;
            }
            RideMetrics metrics = calculator.calculate(offer);
            var thresholds = config.loadThresholds();
            ClassificationResult classification = classificationService.classify(
                    metrics, offer.passengerRating(), offer.pickupDistanceKm(), thresholds);
            overlay.show(offer, metrics, classification, lifecycle.sessionId(), false, correlation,
                    authorizationRevision, monitoringGeneration);
            if (captureStore != null && captureStore.isActive()) {
                captureStore.record("OFFER_TO_OVERLAY_RESTORE", DiagnosticCaptureStore.object(
                        "correlation_id", correlation, "offer_session_id", lifecycle.sessionId(),
                        "authorization_revision", authorizationRevision,
                        "monitoring_generation", monitoringGeneration,
                        "reason", "overlay_configuration_changed", "authorized", decision.allowed()));
            }
        });
    }

    private static String safeReason(String reason) {
        if (reason == null) return "unknown";
        return reason.replaceAll("[^a-zA-Z0-9_:-]", "_");
    }
}
