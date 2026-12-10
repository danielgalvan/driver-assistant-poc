package com.driverassistant.overlay;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.card.MaterialCardView;

import com.driverassistant.R;
import com.driverassistant.config.ConfigRepository;
import com.driverassistant.config.ThresholdConfig;
import com.driverassistant.domain.ClassificationResult;
import com.driverassistant.domain.Indicator;
import com.driverassistant.domain.IndicatorResult;
import com.driverassistant.domain.RideMetrics;
import com.driverassistant.domain.Signal;
import com.driverassistant.domain.TripOffer;
import com.driverassistant.lifecycle.OverlaySessionPolicy;
import com.driverassistant.util.DiagnosticLogStore;
import com.driverassistant.util.DiagnosticCaptureStore;
import com.driverassistant.diagnostics.DiagnosticTextSanitizer;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/** Apresenta um cartão não clicável e não focalizável sobre o app monitorado. */
public final class OverlayController {
    private final AccessibilityService service;
    private final WindowManager windowManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ConfigRepository config;
    private final DisplayAuthorizer displayAuthorizer;
    private final OverlaySessionPolicy sessionPolicy = new OverlaySessionPolicy();
    private final AtomicLong showRequestSequence = new AtomicLong();
    private View card;
    private Runnable dismissTask;
    private long dismissSessionId = Long.MIN_VALUE;
    private volatile boolean visible;
    private long lastKeepAliveDiagnosticAt;
    private long currentSessionId = Long.MIN_VALUE;
    private long currentDisplayStartedAt;
    private TripOffer currentOffer;
    private boolean currentSimulated;
    private String currentCorrelationId;
    private long currentAuthorizationRevision = Long.MIN_VALUE;
    private long currentMonitoringGeneration = Long.MIN_VALUE;

    public OverlayController(AccessibilityService service, DisplayAuthorizer displayAuthorizer) {
        this.service = service;
        this.windowManager = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        this.config = new ConfigRepository(service);
        this.displayAuthorizer = displayAuthorizer;
    }

    public void show(TripOffer offer, RideMetrics metrics, ClassificationResult classification,
                     long sessionId, boolean simulated) {
        show(offer, metrics, classification, sessionId, simulated, null, Long.MIN_VALUE, Long.MIN_VALUE);
    }

    public void show(TripOffer offer, RideMetrics metrics, ClassificationResult classification,
                     long sessionId, boolean simulated, String correlationId) {
        show(offer, metrics, classification, sessionId, simulated, correlationId,
                Long.MIN_VALUE, Long.MIN_VALUE);
    }

    public void show(TripOffer offer, RideMetrics metrics, ClassificationResult classification,
                     long sessionId, boolean simulated, String correlationId,
                     long authorizationRevision, long monitoringGeneration) {
        recordCapture("OVERLAY_SHOW_REQUESTED", offer, sessionId, simulated,
                "overlay_enabled=" + (config.overlayEnabled() || simulated), -1, correlationId,
                authorizationRevision, monitoringGeneration);
        if (!config.overlayEnabled() && !simulated) {
            recordCapture("OVERLAY_SHOW_SUPPRESSED", offer, sessionId, simulated,
                    "reason=overlay_disabled", -1, correlationId,
                    authorizationRevision, monitoringGeneration);
            hide("overlay_disabled");
            return;
        }
        long requestedAt = android.os.SystemClock.uptimeMillis();
        long requestSequence = showRequestSequence.incrementAndGet();
        handler.post(() -> showOnMainThread(offer, metrics, classification, sessionId, simulated,
                requestedAt, correlationId, requestSequence, authorizationRevision, monitoringGeneration));
    }

    public void hide() {
        hide("unspecified");
    }

    public void hide(String reason) {
        showRequestSequence.incrementAndGet();
        handler.post(() -> {
            boolean wasVisible = visible;
            long sessionId = currentSessionId;
            long shownForMillis = visibleDurationMillis();
            TripOffer offer = currentOffer;
            boolean simulated = currentSimulated;
            String correlationId = currentCorrelationId;
            long authorizationRevision = currentAuthorizationRevision;
            long monitoringGeneration = currentMonitoringGeneration;
            sessionPolicy.clear();
            boolean removed = removeOnMainThread();
            if (wasVisible) {
                recordCapture("OVERLAY_REMOVE_REQUESTED", offer, sessionId, simulated,
                        "requested:" + safe(reason), shownForMillis, correlationId,
                        authorizationRevision, monitoringGeneration);
                recordCapture("OVERLAY_REMOVED", offer, sessionId, simulated,
                        safe(reason) + "; removed=" + removed, shownForMillis, correlationId,
                        authorizationRevision, monitoringGeneration);
            }
        });
    }

    public boolean isVisible() { return visible; }

    /** Keeps a pending offer visible while fresh snapshots continue confirming the same session. */
    public void keepAlive(long sessionId) {
        handler.post(() -> keepAliveOnMainThread(sessionId));
    }

    private void keepAliveOnMainThread(long sessionId) {
        if (!visible || card == null || currentSessionId != sessionId) return;
        DisplayAuthorization authorization = authorizeDisplay(sessionId, currentSimulated,
                currentOffer, currentAuthorizationRevision);
        if (!authorization.authorized()) {
            removeForAuthorizationFailure(sessionId, currentOffer, currentSimulated,
                    currentCorrelationId, currentAuthorizationRevision,
                    authorization.monitoringGeneration(), authorization.reason());
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        long durationMillis = config.overlayDurationSeconds() * 1000L;
        if (!sessionPolicy.refresh(sessionId, now, durationMillis)) return;
        scheduleDismiss(sessionId, currentOffer, currentSimulated);
        if (now - lastKeepAliveDiagnosticAt >= 5_000) {
            lastKeepAliveDiagnosticAt = now;
            DiagnosticLogStore.record(service, "DA_OVERLAY", "OVERLAY_KEEP_ALIVE",
                    "session=" + sessionId + "; reason=pending_offer_confirmed");
            recordCapture("OVERLAY_KEEP_ALIVE", null, sessionId, false,
                    "reason=pending_offer_confirmed");
        }
    }

    private void showOnMainThread(TripOffer offer, RideMetrics metrics,
                                  ClassificationResult classification, long sessionId, boolean simulated,
                                  long requestedAt, String correlationId, long requestSequence,
                                  long authorizationRevision, long requestedMonitoringGeneration) {
        try {
            if (requestSequence != showRequestSequence.get()) {
                recordCapture("OVERLAY_SHOW_SUPPRESSED", offer, sessionId, simulated,
                        "reason=stale_show_request", -1, correlationId,
                        authorizationRevision, requestedMonitoringGeneration);
                return;
            }
            DisplayAuthorization authorization = authorizeDisplay(sessionId, simulated, offer,
                    authorizationRevision);
            if (!authorization.authorized()) {
                removeForAuthorizationFailure(sessionId, offer, simulated, correlationId,
                        authorizationRevision, authorization.monitoringGeneration(), authorization.reason());
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            long durationMillis = config.overlayDurationSeconds() * 1000L;
            String fingerprint = displayFingerprint(offer, metrics, classification);
            OverlaySessionPolicy.Decision decision = sessionPolicy.show(sessionId, fingerprint, now, durationMillis);
            if (decision == OverlaySessionPolicy.Decision.EXPIRED) {
                TripOffer displayedOffer = currentOffer;
                long displayedSessionId = currentSessionId;
                boolean displayedSimulated = currentSimulated;
                String displayedCorrelationId = currentCorrelationId;
                long displayedAuthorizationRevision = currentAuthorizationRevision;
                long displayedMonitoringGeneration = currentMonitoringGeneration;
                long shownForMillis = visibleDurationMillis();
                boolean removed = removeOnMainThread();
                DiagnosticLogStore.record(service, "DA_OVERLAY", "OVERLAY_EXPIRED", "session=" + sessionId);
                recordCapture("OVERLAY_EXPIRED", displayedOffer == null ? offer : displayedOffer,
                        displayedSessionId == Long.MIN_VALUE ? sessionId : displayedSessionId,
                        displayedOffer == null ? simulated : displayedSimulated,
                        "reason=session_expired; removed=" + removed, shownForMillis,
                        displayedCorrelationId, displayedAuthorizationRevision,
                        displayedMonitoringGeneration);
                return;
            }
            if (decision == OverlaySessionPolicy.Decision.NEW_SESSION && visible) {
                recordCapture("OVERLAY_REPLACED", currentOffer, currentSessionId, currentSimulated,
                        "reason=new_offer_session", visibleDurationMillis());
            }
            if (decision == OverlaySessionPolicy.Decision.DUPLICATE) {
                currentAuthorizationRevision = authorizationRevision;
                currentMonitoringGeneration = authorization.monitoringGeneration();
                recordCapture("OVERLAY_SHOW_SUPPRESSED", offer, sessionId, simulated,
                        "reason=duplicate", -1, correlationId, authorizationRevision,
                        authorization.monitoringGeneration());
                return;
            }
            if (card == null) {
                ContextThemeWrapper themedContext = new ContextThemeWrapper(service, R.style.Theme_DriverAssistant);
                card = LayoutInflater.from(themedContext).inflate(R.layout.overlay_offer_card, null, false);
                card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
            ThresholdConfig thresholds = config.loadThresholds();
            bind(card, offer, metrics, classification, thresholds, simulated);
            if (decision == OverlaySessionPolicy.Decision.NEW_SESSION) {
                currentSessionId = sessionId;
                currentDisplayStartedAt = android.os.SystemClock.elapsedRealtime();
            }
            currentOffer = offer;
            currentSimulated = simulated;
            currentCorrelationId = correlationId;
            currentAuthorizationRevision = authorizationRevision;
            currentMonitoringGeneration = authorization.monitoringGeneration();
            DisplayAuthorization finalAuthorization = authorizeDisplay(sessionId, simulated, offer,
                    authorizationRevision);
            if (!finalAuthorization.authorized() || requestSequence != showRequestSequence.get()) {
                String reason = finalAuthorization.authorized()
                        ? "show_request_revoked_before_draw" : finalAuthorization.reason();
                removeForAuthorizationFailure(sessionId, offer, simulated, correlationId,
                        authorizationRevision, finalAuthorization.monitoringGeneration(), reason);
                return;
            }
            WindowManager.LayoutParams params = layoutParams();
            if (card.getParent() == null) windowManager.addView(card, params);
            else windowManager.updateViewLayout(card, params);
            visible = true;

            if (decision == OverlaySessionPolicy.Decision.NEW_SESSION) {
                scheduleDismiss(sessionId, offer, simulated);
            }
            DiagnosticLogStore.record(service, "DA_OVERLAY",
                    decision == OverlaySessionPolicy.Decision.NEW_SESSION ? "OVERLAY_SHOWN" : "OVERLAY_UPDATED",
                    "source=" + (simulated ? "simulation" : "uber") + "; session=" + sessionId
                            + "; main_queue_ms=" + Math.max(0, android.os.SystemClock.uptimeMillis() - requestedAt));
            recordCapture(decision == OverlaySessionPolicy.Decision.NEW_SESSION
                    ? "OVERLAY_SHOWN" : "OVERLAY_UPDATED", offer, sessionId, simulated,
                    "decision=" + decision + "; visible=" + visible + "; main_queue_ms="
                            + Math.max(0, android.os.SystemClock.uptimeMillis() - requestedAt), -1, correlationId,
                    authorizationRevision, authorization.monitoringGeneration());
        } catch (RuntimeException exception) {
            DiagnosticLogStore.record(service, "DA_OVERLAY", "OVERLAY_ERROR",
                    "exception=" + exception.getClass().getSimpleName());
            recordCapture("OVERLAY_ERROR", offer, sessionId, simulated,
                    "exception=" + exception.getClass().getSimpleName(), -1, correlationId);
            boolean wasVisible = visible;
            TripOffer displayedOffer = currentOffer;
            long displayedSessionId = currentSessionId;
            boolean displayedSimulated = currentSimulated;
            String displayedCorrelationId = currentCorrelationId;
            long displayedAuthorizationRevision = currentAuthorizationRevision;
            long displayedMonitoringGeneration = currentMonitoringGeneration;
            long shownForMillis = visibleDurationMillis();
            sessionPolicy.clear();
            boolean removed = removeOnMainThread();
            if (wasVisible) {
                recordCapture("OVERLAY_REMOVED", displayedOffer, displayedSessionId, displayedSimulated,
                        "reason=overlay_error; removed=" + removed, shownForMillis,
                        displayedCorrelationId, displayedAuthorizationRevision,
                        displayedMonitoringGeneration);
            }
        }
    }

    private void bind(View root, TripOffer offer, RideMetrics metrics,
                      ClassificationResult classification, ThresholdConfig thresholds, boolean simulated) {
        TextView sourceBadge = root.findViewById(R.id.overlay_app_badge);
        sourceBadge.setText(simulated ? "SIM" : "U");
        sourceBadge.setTextSize(simulated ? 8 : 11);
        sourceBadge.setBackgroundTintList(ColorStateList.valueOf(service.getColor(
                simulated ? R.color.brand_primary : R.color.ink)));
        sourceBadge.setPadding(simulated ? dp(3) : 0, 0, simulated ? dp(3) : 0, 0);
        sourceBadge.setContentDescription(simulated ? "Simulação, não é uma oferta real" : "Uber Driver");
        setText(root, R.id.overlay_title, (simulated ? "SIMULAÇÃO · " : "") + summary(metrics));
        setIndicatorMetric(root, R.id.overlay_per_km_item, R.id.overlay_per_km,
                R.id.overlay_per_km_bar, service.getString(R.string.offer_per_km),
                indicator(classification, Indicator.EARNINGS_PER_KM),
                config.showPerKm() && thresholds.perKmEnabled(), thresholds);
        setIndicatorMetric(root, R.id.overlay_per_hour_item, R.id.overlay_per_hour,
                R.id.overlay_per_hour_bar, service.getString(R.string.offer_per_hour),
                indicator(classification, Indicator.EARNINGS_PER_HOUR),
                config.showPerHour() && thresholds.perHourEnabled(), thresholds);
        setIndicatorMetric(root, R.id.overlay_rating_item, R.id.overlay_rating,
                R.id.overlay_rating_bar, service.getString(R.string.offer_rating),
                indicator(classification, Indicator.PASSENGER_RATING),
                config.showRating() && thresholds.ratingEnabled(), thresholds);
        setIndicatorMetric(root, R.id.overlay_pickup_distance_item, R.id.overlay_pickup_distance_value,
                R.id.overlay_pickup_distance_bar, service.getString(R.string.pickup_distance),
                indicator(classification, Indicator.PICKUP_DISTANCE),
                config.showPickupDistanceIndicator(), thresholds);
        arrangeIndicatorRows(root);

        Signal overallSignal = Signal.UNKNOWN;
        String overallLabel = "INCOMPLETO";
        if (classification != null && classification.individualOnly()) {
            overallLabel = "INCOMPLETO";
        } else if (classification != null && classification.incomplete()) {
            overallLabel = "INCOMPLETO";
        } else if (classification != null) {
            overallSignal = classification.overallSignal();
            overallLabel = recommendation(overallSignal);
        }
        TextView overall = root.findViewById(R.id.overlay_overall);
        if (!config.showOverall() || (classification != null && classification.individualOnly())) {
            overall.setVisibility(View.GONE);
        } else {
            overall.setVisibility(View.VISIBLE);
            overall.setText(overallLabel);
            overall.setTextColor(badgeTextColor(overallSignal));
            overall.setBackgroundTintList(ColorStateList.valueOf(badgeColor(overallSignal)));
        }

        MaterialCardView offerCard = root.findViewById(R.id.offer_card);
        int borderColor = config.showOverall()
                ? color(overallSignal) : service.getColor(R.color.surface_border);
        offerCard.setStrokeColor(borderColor);
        offerCard.setStrokeWidth(dp(2));

        boolean showCategory = config.showCategory();
        boolean showPickup = config.showPickupDistance();
        boolean showTrip = config.showTripDistance();
        setOptional(root, R.id.overlay_amount, service.getString(R.string.offer_amount),
                money(offer == null ? null : offer.offeredAmount()), config.showAmount());
        setOptional(root, R.id.overlay_category, service.getString(R.string.offer_category),
                offer == null ? null : offer.category(), showCategory);
        Double pickupDistance = offer == null ? null : offer.pickupDistanceKm();
        Double pickupEta = offer == null ? null : offer.pickupEtaMinutes();
        boolean pickupDistanceShownAsIndicator = config.showPickupDistanceIndicator();
        String pickupDetailsLabel = pickupDistanceShownAsIndicator
                ? service.getString(R.string.offer_pickup_time)
                : service.getString(R.string.offer_pickup_distance);
        String pickupDetailsValue = pickupDistanceShownAsIndicator
                ? travelMetric(null, pickupEta) : travelMetric(pickupDistance, pickupEta);
        setOptional(root, R.id.overlay_pickup_distance, pickupDetailsLabel,
                pickupDetailsValue, showPickup);
        setOptional(root, R.id.overlay_trip_distance, service.getString(R.string.offer_trip_distance),
                travelMetric(offer == null ? null : offer.tripDistanceKm(), offer == null ? null : offer.tripDurationMinutes()), showTrip);
        root.findViewById(R.id.overlay_details).setVisibility(
                showCategory || showPickup || showTrip ? View.VISIBLE : View.GONE);
    }

    private void setIndicatorMetric(View root, int itemId, int valueId, int barId,
                                   String label, IndicatorResult result, boolean visible,
                                   ThresholdConfig thresholds) {
        View item = root.findViewById(itemId);
        if (!visible) {
            item.setVisibility(View.GONE);
            return;
        }
        item.setVisibility(View.VISIBLE);
        boolean available = result != null && result.value() != null;
        String value = available ? indicatorValue(result, thresholds) : "—";
        Signal signal = result == null || !result.enabled() ? Signal.UNKNOWN : result.signal();
        TextView valueView = root.findViewById(valueId);
        valueView.setText(value);
        valueView.setAutoSizeTextTypeUniformWithConfiguration(13, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        View bar = root.findViewById(barId);
        bar.setBackgroundTintList(ColorStateList.valueOf(color(signal)));
        item.setContentDescription(label + ": " + value + ", " + signalName(signal));
    }

    private void arrangeIndicatorRows(View root) {
        LinearLayout metrics = root.findViewById(R.id.overlay_metrics_row);
        LinearLayout firstRow = root.findViewById(R.id.overlay_metrics_first_row);
        LinearLayout secondRow = root.findViewById(R.id.overlay_metrics_second_row);
        View[] items = {
                root.findViewById(R.id.overlay_per_km_item),
                root.findViewById(R.id.overlay_per_hour_item),
                root.findViewById(R.id.overlay_rating_item),
                root.findViewById(R.id.overlay_pickup_distance_item)
        };
        firstRow.removeAllViews();
        secondRow.removeAllViews();

        java.util.ArrayList<View> visibleItems = new java.util.ArrayList<>(items.length);
        for (View item : items) {
            if (item.getVisibility() == View.VISIBLE) visibleItems.add(item);
        }
        if (visibleItems.size() == 4) {
            addMetricItems(firstRow, visibleItems.subList(0, 2));
            addMetricItems(secondRow, visibleItems.subList(2, 4));
            secondRow.setVisibility(View.VISIBLE);
        } else {
            addMetricItems(firstRow, visibleItems);
            secondRow.setVisibility(View.GONE);
        }
        metrics.setVisibility(visibleItems.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void addMetricItems(LinearLayout row, java.util.List<View> items) {
        for (int index = 0; index < items.size(); index++) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (index < items.size() - 1) params.setMarginEnd(dp(8));
            View item = items.get(index);
            ViewGroup oldParent = (ViewGroup) item.getParent();
            if (oldParent != null) oldParent.removeView(item);
            item.setLayoutParams(params);
            row.addView(item);
        }
    }

    private void setOptional(View root, int id, String label, String value, boolean visible) {
        TextView view = root.findViewById(id);
        if (!visible) {
            view.setVisibility(View.GONE);
            return;
        }
        view.setVisibility(View.VISIBLE);
        view.setText(label + ": " + (value == null ? service.getString(R.string.unknown) : value));
    }

    private static IndicatorResult indicator(ClassificationResult result, Indicator indicator) {
        return result == null ? null : result.indicators().get(indicator);
    }

    private WindowManager.LayoutParams layoutParams() {
        String position = config.overlayPosition();
        boolean left = "TOP_LEFT".equals(position) || "BOTTOM_LEFT".equals(position);
        boolean bottom = "BOTTOM_LEFT".equals(position) || "BOTTOM_RIGHT".equals(position);
        int gravity = (bottom ? Gravity.BOTTOM : Gravity.TOP) | (left ? Gravity.LEFT : Gravity.RIGHT);
        int margin = dp(14);
        int y = dp(bottom ? 96 : 76);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        int availableWidth = service.getResources().getDisplayMetrics().widthPixels - 2 * margin;
        params.width = Math.max(dp(1), Math.min(dp(360), availableWidth));
        params.gravity = gravity;
        params.x = margin;
        params.y = y;
        return params;
    }

    private static String distance(Double value) {
        return valid(value) ? String.format(Locale.forLanguageTag("pt-BR"), "%.1f km", value) : null;
    }

    private static String duration(Double value) {
        return valid(value) ? String.format(Locale.forLanguageTag("pt-BR"), "%.0f min", value) : null;
    }

    private static String money(Double value) {
        return valid(value) ? String.format(Locale.forLanguageTag("pt-BR"), "R$ %.2f", value) : "—";
    }

    private static String indicatorValue(IndicatorResult result, ThresholdConfig thresholds) {
        if (result.indicator() == Indicator.PICKUP_DISTANCE) {
            double value = result.value();
            if (result.enabled() && thresholds != null) {
                double rounded = Math.round(value * 10.0) / 10.0;
                if (pickupDistanceSignal(value, thresholds) != pickupDistanceSignal(rounded, thresholds)) {
                    return String.format(Locale.forLanguageTag("pt-BR"), "%.2f km", value);
                }
            }
            return String.format(Locale.forLanguageTag("pt-BR"), "%.1f km", value);
        }
        return String.format(Locale.forLanguageTag("pt-BR"), "%.2f", result.value());
    }

    private static Signal pickupDistanceSignal(double value, ThresholdConfig thresholds) {
        if (value <= thresholds.pickupDistanceGreenUpTo()) return Signal.GREEN;
        if (value > thresholds.pickupDistanceRedAbove()) return Signal.RED;
        return Signal.YELLOW;
    }

    private static boolean valid(Double value) { return value != null && Double.isFinite(value); }

    private String travelMetric(Double distanceKm, Double minutes) {
        StringBuilder value = new StringBuilder();
        if (valid(distanceKm)) value.append(distance(distanceKm));
        if (valid(minutes)) {
            if (value.length() > 0) value.append(" · ");
            value.append(duration(minutes));
        }
        return value.length() == 0 ? null : value.toString();
    }

    private String signalName(Signal signal) {
        if (signal == null || signal == Signal.UNKNOWN) return "ANALISAR";
        return switch (signal) {
            case RED -> "RUIM";
            case YELLOW -> "ATENÇÃO";
            case GREEN -> "BOM";
            case UNKNOWN -> "ANALISAR";
        };
    }

    private String recommendation(Signal signal) {
        return switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED -> "POUCO RENTÁVEL";
            case YELLOW -> "AVALIAR";
            case GREEN -> "INTERESSANTE";
            case UNKNOWN -> "INCOMPLETO";
        };
    }

    private String summary(RideMetrics metrics) {
        StringBuilder summary = new StringBuilder();
        String time = config.showTotalTime() && metrics != null
                ? duration(metrics.totalDurationMinutes()) : null;
        String totalDistance = config.showTotalDistance() && metrics != null
                ? distance(metrics.totalDistanceKm()) : null;
        if (time != null) summary.append(time);
        if (totalDistance != null) {
            if (summary.length() > 0) summary.append(" · ");
            summary.append(totalDistance);
        }
        return summary.length() == 0 ? "Oferta Uber" : summary.toString();
    }

    private int color(Signal signal) {
        int resource = switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED -> R.color.signal_red;
            case YELLOW -> R.color.signal_yellow;
            case GREEN -> R.color.signal_green;
            case UNKNOWN -> R.color.signal_unknown;
        };
        return service.getColor(resource);
    }

    private int softColor(Signal signal) {
        int resource = switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED -> R.color.signal_red_soft;
            case YELLOW -> R.color.signal_yellow_soft;
            case GREEN -> R.color.signal_green_soft;
            case UNKNOWN -> R.color.signal_unknown_soft;
        };
        return service.getColor(resource);
    }

    private int badgeColor(Signal signal) {
        return switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED -> color(Signal.RED);
            case YELLOW -> softColor(Signal.YELLOW);
            case GREEN -> color(Signal.GREEN);
            case UNKNOWN -> softColor(Signal.UNKNOWN);
        };
    }

    private int badgeTextColor(Signal signal) {
        return switch (signal == null ? Signal.UNKNOWN : signal) {
            case RED, GREEN -> service.getColor(android.R.color.white);
            case YELLOW, UNKNOWN -> color(signal);
        };
    }

    private static void setText(View root, int id, String value) {
        TextView view = root.findViewById(id);
        view.setText(value);
    }

    private int dp(int value) {
        return Math.round(value * service.getResources().getDisplayMetrics().density);
    }

    private boolean removeOnMainThread() {
        if (dismissTask != null) handler.removeCallbacks(dismissTask);
        dismissTask = null;
        dismissSessionId = Long.MIN_VALUE;
        boolean removed = true;
        if (card != null && card.getParent() != null) {
            try {
                windowManager.removeView(card);
            } catch (RuntimeException ignored) {
                removed = false;
            }
        }
        visible = false;
        currentSessionId = Long.MIN_VALUE;
        currentDisplayStartedAt = 0;
        currentOffer = null;
        currentSimulated = false;
        currentAuthorizationRevision = Long.MIN_VALUE;
        currentMonitoringGeneration = Long.MIN_VALUE;
        return removed;
    }

    private DisplayAuthorization authorizeDisplay(long sessionId, boolean simulated, TripOffer offer,
                                                  long authorizationRevision) {
        if (displayAuthorizer == null) {
            return DisplayAuthorization.denied("display_authorizer_unavailable", Long.MIN_VALUE);
        }
        DisplayAuthorization result = displayAuthorizer.authorize(sessionId, simulated, offer,
                authorizationRevision);
        return result == null
                ? DisplayAuthorization.denied("display_authorization_unavailable", Long.MIN_VALUE) : result;
    }

    private void removeForAuthorizationFailure(long requestedSessionId, TripOffer requestedOffer,
                                               boolean requestedSimulated, String correlationId,
                                               long authorizationRevision, long monitoringGeneration,
                                               String reason) {
        TripOffer displayedOffer = currentOffer;
        long displayedSessionId = currentSessionId;
        boolean displayedSimulated = currentSimulated;
        String displayedCorrelationId = currentCorrelationId;
        long displayedAuthorizationRevision = currentAuthorizationRevision;
        long displayedMonitoringGeneration = currentMonitoringGeneration;
        long shownForMillis = visibleDurationMillis();
        boolean wasVisible = visible;
        sessionPolicy.clear();
        boolean removed = removeOnMainThread();
        if (wasVisible) {
            recordCapture("OVERLAY_REMOVED", displayedOffer, displayedSessionId, displayedSimulated,
                    "reason=authorization_revoked:" + safe(reason) + "; removed=" + removed,
                    shownForMillis, displayedCorrelationId, displayedAuthorizationRevision,
                    displayedMonitoringGeneration);
        }
        DiagnosticLogStore.record(service, "DA_OVERLAY", "OVERLAY_SHOW_SUPPRESSED",
                "reason=" + safe(reason) + "; session=" + requestedSessionId);
        recordCapture("OVERLAY_SHOW_SUPPRESSED", requestedOffer, requestedSessionId, requestedSimulated,
                "reason=" + safe(reason), -1, correlationId, authorizationRevision, monitoringGeneration);
    }

    @FunctionalInterface
    public interface DisplayAuthorizer {
        DisplayAuthorization authorize(long sessionId, boolean simulated, TripOffer offer,
                                      long authorizationRevision);
    }

    public record DisplayAuthorization(boolean authorized, String reason, long monitoringGeneration) {
        public static DisplayAuthorization allow(long monitoringGeneration) {
            return new DisplayAuthorization(true, "authorized", monitoringGeneration);
        }

        public static DisplayAuthorization denied(String reason, long monitoringGeneration) {
            return new DisplayAuthorization(false, reason == null ? "authorization_rejected" : reason,
                    monitoringGeneration);
        }
    }

    private void scheduleDismiss(long sessionId, TripOffer offer, boolean simulated) {
        if (dismissTask != null && dismissSessionId == sessionId) return;
        if (dismissTask != null) handler.removeCallbacks(dismissTask);
        dismissSessionId = sessionId;
        dismissTask = () -> {
            dismissTask = null;
            dismissSessionId = Long.MIN_VALUE;
            if (sessionPolicy.expire(sessionId, android.os.SystemClock.uptimeMillis())) {
                TripOffer displayedOffer = currentOffer;
                long displayedSessionId = currentSessionId;
                boolean displayedSimulated = currentSimulated;
                String displayedCorrelationId = currentCorrelationId;
                long displayedAuthorizationRevision = currentAuthorizationRevision;
                long displayedMonitoringGeneration = currentMonitoringGeneration;
                long shownForMillis = visibleDurationMillis();
                boolean removed = removeOnMainThread();
                DiagnosticLogStore.record(service, "DA_OVERLAY", "OVERLAY_EXPIRED", "session=" + sessionId);
                recordCapture("OVERLAY_EXPIRED", displayedOffer == null ? offer : displayedOffer,
                        displayedSessionId == Long.MIN_VALUE ? sessionId : displayedSessionId,
                        displayedOffer == null ? simulated : displayedSimulated,
                        "reason=display_duration_without_fresh_offer; removed=" + removed, shownForMillis,
                        displayedCorrelationId, displayedAuthorizationRevision,
                        displayedMonitoringGeneration);
            } else if (sessionPolicy.sessionId() == sessionId && visible) {
                scheduleDismiss(sessionId, currentOffer, currentSimulated);
            }
        };
        handler.postDelayed(dismissTask, sessionPolicy.remainingMillis(
                android.os.SystemClock.uptimeMillis()));
    }

    private void recordCapture(String kind, TripOffer offer, long sessionId, boolean simulated, String reason) {
        recordCapture(kind, offer, sessionId, simulated, reason, -1);
    }

    private void recordCapture(String kind, TripOffer offer, long sessionId, boolean simulated,
                               String reason, long visibleDurationMillis) {
        recordCapture(kind, offer, sessionId, simulated, reason, visibleDurationMillis, currentCorrelationId);
    }

    private void recordCapture(String kind, TripOffer offer, long sessionId, boolean simulated,
                               String reason, long visibleDurationMillis, String correlationId) {
        recordCapture(kind, offer, sessionId, simulated, reason, visibleDurationMillis, correlationId,
                currentAuthorizationRevision, currentMonitoringGeneration);
    }

    private void recordCapture(String kind, TripOffer offer, long sessionId, boolean simulated,
                               String reason, long visibleDurationMillis, String correlationId,
                               long authorizationRevision, long monitoringGeneration) {
        DiagnosticCaptureStore store = DiagnosticCaptureStore.get(service);
        if (!store.isActive()) return;
        store.record(kind, DiagnosticCaptureStore.object(
                "correlation_id", correlationId,
                "session_id", sessionId, "offer_session_id", sessionId,
                "authorization_revision", authorizationRevision == Long.MIN_VALUE ? null : authorizationRevision,
                "monitoring_generation", monitoringGeneration == Long.MIN_VALUE ? null : monitoringGeneration,
                "simulated", simulated, "reason", reason,
                "visible_duration_ms", visibleDurationMillis < 0 ? null : visibleDurationMillis,
                "amount", offer == null ? null : offer.offeredAmount(),
                "category", offer == null ? null : DiagnosticTextSanitizer.sanitizeCategory(offer.category()),
                "rating", offer == null ? null : offer.passengerRating(),
                "pickup_km", offer == null ? null : offer.pickupDistanceKm(),
                "pickup_minutes", offer == null ? null : offer.pickupEtaMinutes(),
                "trip_km", offer == null ? null : offer.tripDistanceKm(),
                "trip_minutes", offer == null ? null : offer.tripDurationMinutes()));
    }

    private long visibleDurationMillis() {
        return currentDisplayStartedAt <= 0 ? 0
                : Math.max(0, android.os.SystemClock.elapsedRealtime() - currentDisplayStartedAt);
    }

    private static String safe(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9_:-]", "_");
    }

    private static String displayFingerprint(TripOffer offer, RideMetrics metrics,
                                             ClassificationResult classification) {
        if (offer == null) return "empty";
        StringBuilder fingerprint = new StringBuilder(String.valueOf(offer.offeredAmount()) + '|' + offer.category() + '|'
                + offer.passengerRating() + '|' + offer.pickupDistanceKm() + '|'
                + offer.pickupEtaMinutes() + '|' + offer.tripDistanceKm() + '|'
                + offer.tripDurationMinutes() + '|' + (metrics == null ? "" : metrics.totalDistanceKm()) + '|'
                + (metrics == null ? "" : metrics.totalDurationMinutes()) + '|'
                + (classification == null ? "" : classification.overallSignal()) + '|'
                + (classification != null && classification.incomplete()));
        if (classification != null) {
            classification.indicators().forEach((indicator, result) -> fingerprint.append('|')
                    .append(indicator.name()).append(':').append(result.enabled()).append(':')
                    .append(result.signal()).append(':').append(result.value()));
            fingerprint.append('|').append(classification.individualOnly());
        }
        return fingerprint.toString();
    }
}
