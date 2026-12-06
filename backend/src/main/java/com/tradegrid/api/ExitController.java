package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class ExitController {

    public record ExitAllRequest(
            ExitMode mode,
            ExitSequenceMode sequenceMode,
            Integer batchLots
    ) {
    }

    private final SafeExitOrchestrator safeExitOrchestrator;
    private final SmartLimitChaserService chaserService;
    private final AuditService auditService;

    public ExitController(
            SafeExitOrchestrator safeExitOrchestrator,
            SmartLimitChaserService chaserService,
            AuditService auditService
    ) {
        this.safeExitOrchestrator = safeExitOrchestrator;
        this.chaserService = chaserService;
        this.auditService = auditService;
    }

    @PostMapping("/exit/all")
    public SafeExitRunSnapshot exitAll(@RequestBody(required = false) ExitAllRequest request) {
        ExitMode mode = request != null ? request.mode() : null;
        ExitSequenceMode sequenceMode = request != null ? request.sequenceMode() : null;
        Integer batchLots = request != null ? request.batchLots() : null;
        return safeExitOrchestrator.triggerSafeExit(mode, sequenceMode, batchLots);
    }

    @PostMapping("/exit/position/{tradingSymbol}")
    public SafeExitRunSnapshot exitSinglePosition(
            @PathVariable String tradingSymbol,
            @RequestBody(required = false) ExitAllRequest request
    ) {
        ExitMode mode = request != null ? request.mode() : ExitMode.GRACEFUL;
        return safeExitOrchestrator.triggerSinglePositionExit(tradingSymbol, mode);
    }

    @GetMapping("/exit/latest")
    public ResponseEntity<SafeExitRunSnapshot> latestExit() {
        SafeExitRunSnapshot latest = safeExitOrchestrator.getLatestRun();
        return latest != null ? ResponseEntity.ok(latest) : ResponseEntity.noContent().build();
    }

    @DeleteMapping("/exit/latest")
    public Map<String, Object> dismissLatestExit(@RequestParam(required = false) String runId) {
        boolean dismissed = safeExitOrchestrator.dismissLatestRun(runId);
        return Map.of("dismissed", dismissed);
    }

    @PostMapping("/exit/abort")
    public ResponseEntity<SafeExitRunSnapshot> abortExit() {
        SafeExitRunSnapshot aborted = safeExitOrchestrator.abortActiveRun("Safe Exit cancelled by trader");
        return aborted != null ? ResponseEntity.ok(aborted) : ResponseEntity.noContent().build();
    }

    @PostMapping("/chaser/{chaserId}/aggressive-fill")
    public Map<String, Object> aggressiveFill(@PathVariable String chaserId) {
        boolean triggered = chaserService.triggerAggressiveFill(chaserId);
        return Map.of("chaserId", chaserId, "triggered", triggered);
    }

    @GetMapping("/settings/chaser")
    public ChaserConfig getChaserSettings() {
        return chaserService.getConfig();
    }

    @PutMapping("/settings/chaser")
    public ChaserConfig updateChaserSettings(@RequestBody ChaserConfig config) {
        validateConfig(config);
        ChaserConfig saved = chaserService.updateConfig(config);
        auditService.log(
                AuditSeverity.INFO,
                "CHASER_SETTINGS",
                "Updated chaser settings: shortReprice=" + saved.shortRepriceMs() + "ms, "
                        + "longStep=" + saved.longStepIntervalMs() + "ms, "
                        + "maxMods=" + saved.maxModsBeforeReplace() + ", "
                        + "sequence=" + saved.defaultSequenceMode() + " (" + saved.defaultBatchLots() + " lots)"
        );
        return saved;
    }

    private static void validateConfig(ChaserConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("Chaser config body is required");
        }
        if (config.shortBufferTicks() < 0) {
            throw new IllegalArgumentException("shortBufferTicks must be >= 0");
        }
        if (config.shortRepriceMs() <= 0 || config.shortEscalationMs() <= 0 || config.longStepIntervalMs() <= 0) {
            throw new IllegalArgumentException("Chaser intervals must be > 0 ms");
        }
        if (config.longStepTicks() <= 0 || config.maxModsBeforeReplace() <= 0 || config.defaultBatchLots() <= 0) {
            throw new IllegalArgumentException("Step ticks, maxModsBeforeReplace, and defaultBatchLots must be > 0");
        }
        if (config.shortSafetyCapPct() == null || config.shortSafetyCapPct().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("shortSafetyCapPct must be > 0");
        }
        if (config.shortSafetyCapMinRupees() == null || config.shortSafetyCapMinRupees().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("shortSafetyCapMinRupees must be > 0");
        }
        if (config.tickSize() == null || config.tickSize().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("tickSize must be > 0");
        }
        if (config.longStartMode() == null || config.defaultSequenceMode() == null) {
            throw new IllegalArgumentException("longStartMode and defaultSequenceMode are required");
        }
    }
}
