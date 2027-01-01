package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.db.EconomyDatabase;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory cache of AI-managed price overrides backed synchronously by SQLite tables in
 * {@link EconomyDatabase}. Writes must happen on the server thread.
 */
public final class AiPriceStore {
    private final EconomyDatabase database;
    private final Map<String, AiPriceOverride> overrides = new ConcurrentHashMap<>();

    public AiPriceStore(EconomyDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
        reload();
    }

    public void reload() {
        overrides.clear();
        overrides.putAll(database.loadAiPriceOverrides());
    }

    @Nullable
    public AiPriceOverride getOverride(String marketKey) {
        if (marketKey == null || marketKey.isBlank()) return null;
        return overrides.get(marketKey);
    }

    public Map<String, AiPriceOverride> snapshot() {
        return Map.copyOf(overrides);
    }

    public int overrideCount() {
        return overrides.size();
    }

    public long recordRunAndApply(RunRecord run, List<AuditEntry> audits, List<AiPriceOverride> updatesToApply) {
        long runId = database.recordAiPricingRun(run, audits, updatesToApply);
        for (AiPriceOverride update : updatesToApply) {
            overrides.put(update.marketKey(), update);
        }
        return runId;
    }

    public boolean resetItem(String marketKey) {
        if (marketKey == null || marketKey.isBlank()) return false;
        boolean removed = database.deleteAiPriceOverride(marketKey);
        overrides.remove(marketKey);
        return removed;
    }

    public int resetAll() {
        int removed = database.clearAiPriceOverrides();
        overrides.clear();
        return removed;
    }

    public List<RunSummary> getRecentRuns(int limit) {
        return database.getRecentAiPricingRuns(Math.clamp(limit, 1, 50));
    }

    public List<AuditEntry> getRunAudit(long runId) {
        return database.getAiPricingAudit(runId);
    }

    public record AiPriceOverride(
            String marketKey,
            @Nullable Long buyPrice,
            @Nullable Long sellPrice,
            long updatedAt,
            @Nullable String lastReason
    ) {}

    public enum RunStatus {
        SUCCESS,
        SKIPPED,
        ABORTED,
        ERROR,
        CIRCUIT_OPEN
    }

    public enum AuditOutcome {
        APPLIED,
        DRY_RUN,
        CLAMPED_AND_APPLIED,
        NOT_APPLIED,
        REJECTED
    }

    public record RunRecord(
            long startedAt,
            long finishedAt,
            boolean dryRun,
            RunStatus status,
            int stepsUsed,
            int inputTokens,
            int outputTokens,
            @Nullable String summary,
            @Nullable String error
    ) {}

    public record RunSummary(
            long runId,
            long startedAt,
            long finishedAt,
            boolean dryRun,
            RunStatus status,
            int stepsUsed,
            int inputTokens,
            int outputTokens,
            @Nullable String summary,
            @Nullable String error,
            int auditCount
    ) {}

    public record AuditEntry(
            String marketKey,
            @Nullable Long oldBuy,
            @Nullable Long newBuy,
            @Nullable Long oldSell,
            @Nullable Long newSell,
            AuditOutcome outcome,
            @Nullable String reason,
            @Nullable String guardrailNote
    ) {}
}
