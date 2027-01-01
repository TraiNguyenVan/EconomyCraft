package com.reazip.economycraft.pi.reprice;

import com.mojang.logging.LogUtils;
import com.reazip.economycraft.EconomyConfig;
import com.reazip.economycraft.EconomyCraft;
import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.pi.agent.PiAgentConfig;
import com.reazip.economycraft.pi.agent.PiAgentLoop;
import com.reazip.economycraft.pi.ai.PiLlmClient;
import com.reazip.economycraft.pi.ai.PiModelConfig;
import com.reazip.economycraft.util.EconomyExecutors;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates single-flight asynchronous repricing runs using the native Java Pi agent loop.
 */
public final class PricingAgentService {
    private static final Logger LOGGER = LogUtils.getLogger();

    public record RepricingOutcome(
            boolean dryRun,
            boolean aborted,
            int turns,
            int inputTokens,
            int outputTokens,
            List<RepricingTools.PriceChange> changes,
            String summary,
            String error
    ) {}

    private final PiLlmClient llmClient;
    private final PiAgentLoop agentLoop;
    private final ExecutorService executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile AtomicBoolean activeAbortSignal = new AtomicBoolean(false);

    public PricingAgentService() {
        this.llmClient = new PiLlmClient();
        this.agentLoop = new PiAgentLoop(llmClient);
        this.executor = EconomyExecutors.newSingleThreadExecutor("economycraft-pi-agent");
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean abort() {
        if (!running.get()) {
            return false;
        }
        activeAbortSignal.set(true);
        return true;
    }

    public CompletableFuture<RepricingOutcome> triggerRun(
            MinecraftServer server,
            boolean dryRunOverride,
            String instruction
    ) {
        PricingAgentConfig cfg = PricingAgentConfig.get();
        if (!cfg.enabled) {
            return CompletableFuture.completedFuture(new RepricingOutcome(
                    dryRunOverride, false, 0, 0, 0, List.of(), "", "pricing_agent.json has enabled=false"));
        }
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(new RepricingOutcome(
                    dryRunOverride, false, 0, 0, 0, List.of(), "", "A repricing agent run is already in progress"));
        }

        AtomicBoolean abortSignal = new AtomicBoolean(false);
        this.activeAbortSignal = abortSignal;
        PiModelConfig modelConfig = PiModelConfig.resolve(cfg, EconomyConfig.get().geminiGossip);
        boolean effectiveDryRun = dryRunOverride || cfg.dryRun;

        return CompletableFuture.supplyAsync(() -> {
            try {
                EconomyManager manager = EconomyCraft.getManager(server);
                RepricingGuardrails guardrails = RepricingGuardrails.fromConfig(cfg);
                RepricingTools toolset = new RepricingTools(server, manager, guardrails, effectiveDryRun);

                String prompt = (instruction == null || instruction.isBlank())
                        ? "Review the market summary and key shop categories, then propose conservative price adjustments where warranted."
                        : instruction.trim();

                PiAgentConfig agentConfig = new PiAgentConfig(
                        modelConfig,
                        cfg.systemPrompt,
                        cfg.maxTurns,
                        PiAgentConfig.ToolExecutionMode.SEQUENTIAL,
                        null
                );

                LOGGER.info("[EconomyCraft-Pi] Starting repricing run (provider={}, model={}, dryRun={})",
                        modelConfig.provider(), modelConfig.model(), effectiveDryRun);

                PiAgentLoop.RunResult res = agentLoop.run(
                        prompt,
                        toolset.buildTools(),
                        agentConfig,
                        abortSignal,
                        event -> {}
                );

                LOGGER.info("[EconomyCraft-Pi] Finished repricing run: turns={}, changes={}, tokens={}+{}, aborted={}",
                        res.turnsExecuted(), toolset.changes().size(),
                        res.totalInputTokens(), res.totalOutputTokens(), res.aborted());

                return new RepricingOutcome(
                        effectiveDryRun,
                        res.aborted(),
                        res.turnsExecuted(),
                        res.totalInputTokens(),
                        res.totalOutputTokens(),
                        toolset.changes(),
                        res.finalText(),
                        null
                );
            } catch (Exception ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                LOGGER.warn("[EconomyCraft-Pi] Repricing run failed: {}", cause.getMessage());
                return new RepricingOutcome(
                        effectiveDryRun, false, 0, 0, 0, List.of(), "",
                        cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName()
                );
            } finally {
                running.set(false);
            }
        }, executor);
    }

    public void shutdown() {
        activeAbortSignal.set(true);
        executor.shutdownNow();
    }
}
