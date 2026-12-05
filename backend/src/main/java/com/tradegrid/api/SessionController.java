package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.SessionStatus;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.SessionStateRepository;
import com.tradegrid.recovery.StartupReconciler;
import com.tradegrid.risk.GlobalRiskEvaluator;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/session")
public class SessionController {

    public record ModeSwitchRequest(@NotNull ExecutionMode mode) {
    }

    private final RealMtmEngine realMtmEngine;
    private final BrokerRouter brokerRouter;
    private final SessionStateRepository sessionStateRepository;
    private final AuditService auditService;
    private final GlobalRiskEvaluator riskEvaluator;

    public SessionController(
            RealMtmEngine realMtmEngine,
            BrokerRouter brokerRouter,
            SessionStateRepository sessionStateRepository,
            AuditService auditService,
            GlobalRiskEvaluator riskEvaluator
    ) {
        this.realMtmEngine = realMtmEngine;
        this.brokerRouter = brokerRouter;
        this.sessionStateRepository = sessionStateRepository;
        this.auditService = auditService;
        this.riskEvaluator = riskEvaluator;
    }

    @PostMapping("/resume")
    public Map<String, Object> resume() {
        realMtmEngine.setSessionStatus(SessionStatus.ACTIVE);
        sessionStateRepository.put(StartupReconciler.KEY_SESSION_STATUS, SessionStatus.ACTIVE.name());
        sessionStateRepository.put(StartupReconciler.KEY_HAD_ACTIVE_AUTOMATION, "false");
        riskEvaluator.resumeFromRecovery();
        auditService.log(AuditSeverity.INFO, "SESSION", "Automation and monitoring resumed by trader");
        return Map.of("sessionStatus", SessionStatus.ACTIVE);
    }

    @PostMapping("/mode")
    public Map<String, Object> switchMode(@Valid @RequestBody ModeSwitchRequest request) {
        brokerRouter.setMode(request.mode());
        realMtmEngine.refreshPositions();
        auditService.log(AuditSeverity.INFO, "MODE", "Execution mode switched to " + request.mode());
        return Map.of("mode", brokerRouter.getMode());
    }
}
