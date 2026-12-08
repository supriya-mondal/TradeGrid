package com.tradegrid.execution.chaser;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ChaserTaskSnapshot;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.ChaserSettingsRepository;
import com.tradegrid.persistence.SafeExitRepository;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class SmartLimitChaserService {

    private final ChaserPriceCalculator priceCalculator;
    private final BrokerRateLimiter rateLimiter;
    private final RealMtmEngine realMtmEngine;
    private final SafeExitRepository safeExitRepository;
    private final ChaserSettingsRepository settingsRepository;
    private final AuditService auditService;
    private final Clock clock;

    private final Map<String, ChaserTask> activeTasks = new ConcurrentHashMap<>();

    public SmartLimitChaserService(
            ChaserPriceCalculator priceCalculator,
            BrokerRateLimiter rateLimiter,
            RealMtmEngine realMtmEngine,
            SafeExitRepository safeExitRepository,
            ChaserSettingsRepository settingsRepository,
            AuditService auditService,
            Clock clock
    ) {
        this.priceCalculator = priceCalculator;
        this.rateLimiter = rateLimiter;
        this.realMtmEngine = realMtmEngine;
        this.safeExitRepository = safeExitRepository;
        this.settingsRepository = settingsRepository;
        this.auditService = auditService;
        this.clock = clock;
    }

    public ChaserConfig getConfig() {
        return settingsRepository.load();
    }

    public ChaserConfig updateConfig(ChaserConfig config) {
        return settingsRepository.save(config);
    }

    public ChaserTask createTask(
            String runId,
            Instrument instrument,
            ProductType product,
            ChaserProfile profile,
            ExitMode exitMode,
            int targetQty,
            BrokerAdapter broker
    ) {
        String chaserId = "CHS-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        ChaserConfig config = getConfig();
        ChaserTask task = new ChaserTask(
                chaserId,
                runId,
                instrument,
                product,
                profile,
                exitMode,
                targetQty,
                config,
                broker,
                priceCalculator,
                rateLimiter,
                () -> realMtmEngine.getLatestDepth(instrument.token()).orElse(null),
                safeExitRepository,
                auditService,
                clock
        );
        activeTasks.put(chaserId, task);
        return task;
    }

    public ChaserTask createTaskForExistingOrder(
            String runId,
            Instrument instrument,
            ProductType product,
            ChaserProfile profile,
            ExitMode exitMode,
            int targetQty,
            String existingOrderId,
            BigDecimal existingLimitPrice,
            int existingFilledQty,
            BrokerAdapter broker
    ) {
        ChaserTask task = createTask(runId, instrument, product, profile, exitMode, targetQty, broker);
        task.adoptExistingOrder(existingOrderId, existingLimitPrice, existingFilledQty);
        return task;
    }

    public ChaserTaskSnapshot runToCompletion(ChaserTask task, Runnable onTickUpdate) {
        while (!task.isTerminal()) {
            task.step();
            if (onTickUpdate != null) {
                onTickUpdate.run();
            }
            if (!task.isTerminal()) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return task.snapshot();
    }

    public boolean triggerAggressiveFill(String chaserId) {
        ChaserTask task = activeTasks.get(chaserId);
        if (task == null || task.isTerminal()) {
            return false;
        }
        task.requestAggressiveFill();
        return true;
    }

    public void cancelAllForRun(String runId, String reason) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        for (ChaserTask task : activeTasks.values()) {
            if (runId.equals(task.getRunId()) && !task.isTerminal()) {
                task.cancel(reason);
            }
        }
    }

    public void cancelAllActive(String reason) {
        for (ChaserTask task : activeTasks.values()) {
            if (!task.isTerminal()) {
                task.cancel(reason);
            }
        }
    }

    public Optional<ChaserTask> findActiveTaskByOrderId(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return Optional.empty();
        }
        return activeTasks.values().stream()
                .filter(task -> !task.isTerminal() && orderId.equals(task.getCurrentOrderId()))
                .findFirst();
    }

    public boolean notifyManualModify(String orderId, BigDecimal newPrice) {
        Optional<ChaserTask> taskOpt = findActiveTaskByOrderId(orderId);
        if (taskOpt.isEmpty()) {
            return false;
        }
        taskOpt.get().notifyManualModify(newPrice);
        return true;
    }

    public boolean cancelByOrderId(String orderId, String reason) {
        Optional<ChaserTask> taskOpt = findActiveTaskByOrderId(orderId);
        if (taskOpt.isEmpty()) {
            return false;
        }
        taskOpt.get().cancel(reason);
        return true;
    }

    public List<ChaserTaskSnapshot> snapshotsForRun(String runId) {
        return activeTasks.values().stream()
                .map(ChaserTask::snapshot)
                .filter(s -> runId.equals(s.runId()))
                .toList();
    }
}
