package com.hedgegate.gateway.observability;

import com.hedgegate.gateway.routing.RoutingTimelineEvent;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * Thread-safe bounded telemetry store backing Overview, Usage & Costs,
 * Analytics, and Request Logs APIs using only actual executed requests.
 * Never persists prompt bodies unless explicitly opted in.
 */
@Component
public class RequestTelemetryStore {

    private static final int MAX_RECORDS = 2000;
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    public record RequestLogRecord(
            String requestId,
            String correlationId,
            Instant timestamp,
            String status,
            int httpStatus,
            String providerId,
            String providerRole,
            String model,
            long latencyMs,
            int promptTokens,
            int completionTokens,
            int totalTokens,
            double estimatedCostUsd,
            boolean hedged,
            String routingDecision,
            String apiKeyId,
            String errorCode,
            String errorMessage,
            List<RoutingTimelineEvent> timeline
    ) {}

    public record GatewaySettings(
            double monthlyCostLimitUsd,
            int budgetAlertThresholdPercent,
            boolean persistPlaygroundPrompts
    ) {}

    public record ProviderComparisonRow(
            String providerId,
            long requests,
            double successRatePercent,
            double avgLatencyMs,
            double p95LatencyMs,
            double errorRatePercent,
            double estimatedCostUsd
    ) {}

    public record OverviewSnapshot(
            String range,
            long totalRequests,
            double successRatePercent,
            double avgLatencyMs,
            double p50LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs,
            double estimatedCostUsd,
            double backupUsagePercent,
            double hedgeTriggerRatePercent,
            double hedgeSuccessRatePercent,
            List<ProviderComparisonRow> providerComparison,
            List<RequestLogRecord> recentRequests,
            List<RequestLogRecord> recentErrors
    ) {}

    public record BreakdownItem(
            String label,
            long requests,
            long inputTokens,
            long outputTokens,
            double estimatedCostUsd
    ) {}

    public record DailyTrendPoint(
            String date,
            long requests,
            double estimatedCostUsd,
            double avgLatencyMs
    ) {}

    public record UsageSnapshot(
            String range,
            long totalRequests,
            long inputTokens,
            long outputTokens,
            double estimatedCostUsd,
            double hedgeOverheadPercent,
            double monthlyCostLimitUsd,
            double budgetUsedPercent,
            String billingNote,
            List<BreakdownItem> byProvider,
            List<BreakdownItem> byModel,
            List<BreakdownItem> byApiKey,
            List<DailyTrendPoint> dailyTrend
    ) {}

    private final Deque<RequestLogRecord> records = new ConcurrentLinkedDeque<>();
    private final AtomicReference<GatewaySettings> settings =
            new AtomicReference<>(new GatewaySettings(50.0, 80, false));

    public void record(RequestLogRecord entry) {
        records.addFirst(entry);
        while (records.size() > MAX_RECORDS) {
            records.pollLast();
        }
    }

    public GatewaySettings getSettings() {
        return settings.get();
    }

    public GatewaySettings updateSettings(GatewaySettings next) {
        if (next.monthlyCostLimitUsd() <= 0 || next.monthlyCostLimitUsd() > 1_000_000) {
            throw new IllegalArgumentException("Monthly cost limit must be between $0.01 and $1,000,000");
        }
        if (next.budgetAlertThresholdPercent() < 10 || next.budgetAlertThresholdPercent() > 100) {
            throw new IllegalArgumentException("Budget alert threshold must be between 10% and 100%");
        }
        settings.set(next);
        return next;
    }

    public List<RequestLogRecord> queryLogs(String search, String providerId, String status, String range, int limit) {
        Instant cutoff = resolveCutoff(range);
        String q = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        int max = Math.max(1, Math.min(200, limit));

        return records.stream()
                .filter(r -> r.timestamp().isAfter(cutoff))
                .filter(r -> providerId == null || providerId.isBlank() || providerId.equalsIgnoreCase(r.providerId()))
                .filter(r -> status == null || status.isBlank() || status.equalsIgnoreCase(r.status()))
                .filter(r -> q.isEmpty()
                        || r.requestId().toLowerCase(Locale.ROOT).contains(q)
                        || (r.correlationId() != null && r.correlationId().toLowerCase(Locale.ROOT).contains(q))
                        || (r.model() != null && r.model().toLowerCase(Locale.ROOT).contains(q)))
                .limit(max)
                .toList();
    }

    public Optional<RequestLogRecord> findByRequestId(String requestId) {
        return records.stream()
                .filter(r -> r.requestId().equals(requestId))
                .findFirst();
    }

    public OverviewSnapshot getOverview(String range) {
        String effectiveRange = (range == null || range.isBlank()) ? "24h" : range;
        Instant cutoff = resolveCutoff(effectiveRange);
        List<RequestLogRecord> window = records.stream()
                .filter(r -> r.timestamp().isAfter(cutoff))
                .toList();

        long total = window.size();
        if (total == 0) {
            return new OverviewSnapshot(
                    effectiveRange, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                    List.of(), List.of(), List.of()
            );
        }

        long succeeded = window.stream().filter(r -> "SUCCESS".equals(r.status())).count();
        long backupWins = window.stream().filter(r -> "BACKUP".equalsIgnoreCase(r.providerRole())).count();
        long hedgedCount = window.stream().filter(RequestLogRecord::hedged).count();
        long hedgeWins = window.stream()
                .filter(r -> r.hedged() && "SUCCESS".equals(r.status()))
                .count();
        double totalCost = window.stream().mapToDouble(RequestLogRecord::estimatedCostUsd).sum();

        List<Long> latencies = window.stream().map(RequestLogRecord::latencyMs).sorted().toList();
        double avgLatency = latencies.stream().mapToLong(Long::longValue).average().orElse(0.0);

        Map<String, List<RequestLogRecord>> groupedByProvider = new LinkedHashMap<>();
        for (RequestLogRecord r : window) {
            String key = r.providerId() != null ? r.providerId() : "unknown";
            groupedByProvider.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }

        List<ProviderComparisonRow> comparison = groupedByProvider.entrySet().stream()
                .map(e -> {
                    List<RequestLogRecord> rows = e.getValue();
                    long pTotal = rows.size();
                    long pOk = rows.stream().filter(r -> "SUCCESS".equals(r.status())).count();
                    List<Long> pLat = rows.stream().map(RequestLogRecord::latencyMs).sorted().toList();
                    double pAvg = pLat.stream().mapToLong(Long::longValue).average().orElse(0.0);
                    double pCost = rows.stream().mapToDouble(RequestLogRecord::estimatedCostUsd).sum();
                    return new ProviderComparisonRow(
                            e.getKey(),
                            pTotal,
                            round2((pOk * 100.0) / pTotal),
                            round2(pAvg),
                            round2(percentile(pLat, 0.95)),
                            round2(((pTotal - pOk) * 100.0) / pTotal),
                            round6(pCost)
                    );
                })
                .toList();

        List<RequestLogRecord> recent = window.stream().limit(8).toList();
        List<RequestLogRecord> recentErrors = window.stream()
                .filter(r -> !"SUCCESS".equals(r.status()))
                .limit(6)
                .toList();

        return new OverviewSnapshot(
                effectiveRange,
                total,
                round2((succeeded * 100.0) / total),
                round2(avgLatency),
                round2(percentile(latencies, 0.50)),
                round2(percentile(latencies, 0.95)),
                round2(percentile(latencies, 0.99)),
                round6(totalCost),
                round2((backupWins * 100.0) / total),
                round2((hedgedCount * 100.0) / total),
                hedgedCount == 0 ? 0.0 : round2((hedgeWins * 100.0) / hedgedCount),
                comparison,
                recent,
                recentErrors
        );
    }

    public UsageSnapshot getUsage(String range, String providerFilter, String modelFilter) {
        String effectiveRange = (range == null || range.isBlank()) ? "30d" : range;
        Instant cutoff = resolveCutoff(effectiveRange);
        List<RequestLogRecord> window = records.stream()
                .filter(r -> r.timestamp().isAfter(cutoff))
                .filter(r -> providerFilter == null || providerFilter.isBlank()
                        || providerFilter.equalsIgnoreCase(r.providerId()))
                .filter(r -> modelFilter == null || modelFilter.isBlank()
                        || modelFilter.equalsIgnoreCase(r.model()))
                .toList();

        GatewaySettings currentSettings = settings.get();
        long total = window.size();
        long inputTokens = window.stream().mapToLong(RequestLogRecord::promptTokens).sum();
        long outputTokens = window.stream().mapToLong(RequestLogRecord::completionTokens).sum();
        double totalCost = round6(window.stream().mapToDouble(RequestLogRecord::estimatedCostUsd).sum());
        long hedgedCount = window.stream().filter(RequestLogRecord::hedged).count();
        double hedgeOverhead = total == 0 ? 0.0 : round2((hedgedCount * 100.0) / total);
        double budgetUsed = currentSettings.monthlyCostLimitUsd() <= 0
                ? 0.0
                : round2((totalCost / currentSettings.monthlyCostLimitUsd()) * 100.0);

        List<BreakdownItem> byProvider = groupBreakdown(window, r -> r.providerId() != null ? r.providerId() : "unknown");
        List<BreakdownItem> byModel = groupBreakdown(window, r -> r.model() != null ? r.model() : "unknown");
        List<BreakdownItem> byApiKey = groupBreakdown(window, r -> r.apiKeyId() != null ? r.apiKeyId() : "playground/direct");

        Map<String, List<RequestLogRecord>> byDay = new LinkedHashMap<>();
        List<RequestLogRecord> chronological = new ArrayList<>(window);
        Collections.reverse(chronological);
        for (RequestLogRecord r : chronological) {
            String day = DAY_FMT.format(r.timestamp());
            byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(r);
        }
        List<DailyTrendPoint> dailyTrend = byDay.entrySet().stream()
                .map(e -> new DailyTrendPoint(
                        e.getKey(),
                        e.getValue().size(),
                        round6(e.getValue().stream().mapToDouble(RequestLogRecord::estimatedCostUsd).sum()),
                        round2(e.getValue().stream().mapToLong(RequestLogRecord::latencyMs).average().orElse(0.0))
                ))
                .toList();

        return new UsageSnapshot(
                effectiveRange,
                total,
                inputTokens,
                outputTokens,
                totalCost,
                hedgeOverhead,
                currentSettings.monthlyCostLimitUsd(),
                budgetUsed,
                "Estimated from token counts and published model list rates. Always reconcile against confirmed upstream provider invoices.",
                byProvider,
                byModel,
                byApiKey,
                dailyTrend
        );
    }

    public void clearAllForTest() {
        records.clear();
    }

    private List<BreakdownItem> groupBreakdown(
            List<RequestLogRecord> rows,
            java.util.function.Function<RequestLogRecord, String> keyFn
    ) {
        Map<String, List<RequestLogRecord>> grouped = new LinkedHashMap<>();
        for (RequestLogRecord r : rows) {
            grouped.computeIfAbsent(keyFn.apply(r), k -> new ArrayList<>()).add(r);
        }
        return grouped.entrySet().stream()
                .map(e -> new BreakdownItem(
                        e.getKey(),
                        e.getValue().size(),
                        e.getValue().stream().mapToLong(RequestLogRecord::promptTokens).sum(),
                        e.getValue().stream().mapToLong(RequestLogRecord::completionTokens).sum(),
                        round6(e.getValue().stream().mapToDouble(RequestLogRecord::estimatedCostUsd).sum())
                ))
                .sorted(Comparator.comparingDouble(BreakdownItem::estimatedCostUsd).reversed())
                .toList();
    }

    private Instant resolveCutoff(String range) {
        Instant now = Instant.now();
        if (range == null) {
            return now.minusSeconds(86400L);
        }
        return switch (range.trim().toLowerCase(Locale.ROOT)) {
            case "1h" -> now.minusSeconds(3600L);
            case "7d" -> now.minusSeconds(7 * 86400L);
            case "30d" -> now.minusSeconds(30 * 86400L);
            default -> now.minusSeconds(86400L);
        };
    }

    private double percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0.0;
        }
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(p * sorted.size()) - 1));
        return sorted.get(idx);
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private double round6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }
}
