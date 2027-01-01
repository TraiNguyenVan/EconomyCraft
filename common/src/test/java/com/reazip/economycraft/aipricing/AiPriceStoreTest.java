package com.reazip.economycraft.aipricing;

import com.reazip.economycraft.aipricing.AiPriceStore.AiPriceOverride;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditEntry;
import com.reazip.economycraft.aipricing.AiPriceStore.AuditOutcome;
import com.reazip.economycraft.aipricing.AiPriceStore.RunRecord;
import com.reazip.economycraft.aipricing.AiPriceStore.RunStatus;
import com.reazip.economycraft.db.EconomyDatabase;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiPriceStoreTest {

    @Test
    void persistsOverridesRunHistoryAndAuditLogAndResetsCleanly() throws Exception {
        try (EconomyDatabase db = EconomyDatabase.createInMemory()) {
            db.initialize();
            AiPriceStore store = new AiPriceStore(db);
            assertEquals(0, store.overrideCount());

            var run = new RunRecord(1_000L, 2_000L, false, RunStatus.SUCCESS, 3, 420, 85, "Adjusted diamond", null);
            var audit = new AuditEntry("minecraft:diamond", 100L, 115L, 50L, 55L,
                    AuditOutcome.APPLIED, "P2P VWAP at 130", null);
            var override = new AiPriceOverride("minecraft:diamond", 115L, 55L, 2_000L, "P2P VWAP at 130");

            long runId = store.recordRunAndApply(run, List.of(audit), List.of(override));
            assertTrue(runId > 0);
            assertEquals(1, store.overrideCount());
            assertEquals(115L, store.getOverride("minecraft:diamond").buyPrice());

            // Reload from DB to verify durability
            AiPriceStore reloaded = new AiPriceStore(db);
            assertEquals(1, reloaded.overrideCount());
            assertEquals(55L, reloaded.getOverride("minecraft:diamond").sellPrice());

            var runs = reloaded.getRecentRuns(5);
            assertEquals(1, runs.size());
            assertEquals(1, runs.get(0).auditCount());
            assertEquals(RunStatus.SUCCESS, runs.get(0).status());
            assertEquals(420, runs.get(0).inputTokens());
            assertEquals(85, runs.get(0).outputTokens());

            var audits = reloaded.getRunAudit(runId);
            assertEquals(1, audits.size());
            assertEquals(AuditOutcome.APPLIED, audits.get(0).outcome());

            assertTrue(reloaded.resetItem("minecraft:diamond"));
            assertFalse(reloaded.resetItem("minecraft:diamond"));
            assertEquals(0, reloaded.overrideCount());

            reloaded.recordRunAndApply(run, List.of(), List.of(override));
            assertEquals(1, reloaded.resetAll());
            assertEquals(0, reloaded.overrideCount());
        }
    }
}
