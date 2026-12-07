package com.tradegrid.recovery;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.SessionStatus;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.SessionStateRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class StartupReconciler {

    public static final String KEY_HAD_ACTIVE_AUTOMATION = "had_active_automation";
    public static final String KEY_SESSION_STATUS = "session_status";

    private final BrokerRouter brokerRouter;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final RealMtmEngine realMtmEngine;
    private final SessionStateRepository sessionStateRepository;
    private final AuditService auditService;
    private final MarketIndexService marketIndexService;

    public StartupReconciler(
            BrokerRouter brokerRouter,
            KiteBrokerAdapter kiteBrokerAdapter,
            RealMtmEngine realMtmEngine,
            SessionStateRepository sessionStateRepository,
            AuditService auditService
    ) {
        this(brokerRouter, kiteBrokerAdapter, realMtmEngine, sessionStateRepository, auditService, null);
    }

    @Autowired
    public StartupReconciler(
            BrokerRouter brokerRouter,
            KiteBrokerAdapter kiteBrokerAdapter,
            RealMtmEngine realMtmEngine,
            SessionStateRepository sessionStateRepository,
            AuditService auditService,
            MarketIndexService marketIndexService
    ) {
        this.brokerRouter = brokerRouter;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.realMtmEngine = realMtmEngine;
        this.sessionStateRepository = sessionStateRepository;
        this.auditService = auditService;
        this.marketIndexService = marketIndexService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        boolean kiteRestored = kiteBrokerAdapter.restorePersistedSessionIfValid();
        if (kiteRestored) {
            auditService.log(
                    AuditSeverity.INFO,
                    "BROKER_AUTH",
                    "Restored encrypted Kite session for user " + kiteBrokerAdapter.getUserId()
            );
            if (marketIndexService != null) {
                marketIndexService.refreshOnce();
            }
        }

        realMtmEngine.refreshPositions();
        List<BrokerOrder> openOrders = brokerRouter.activeAdapter().fetchOpenOrders();
        if (!openOrders.isEmpty()) {
            Set<Long> orderTokens = new LinkedHashSet<>();
            for (BrokerOrder order : openOrders) {
                brokerRouter.activeAdapter().findInstrument(order.tradingSymbol())
                        .ifPresent(inst -> orderTokens.add(inst.token()));
            }
            if (!orderTokens.isEmpty()) {
                brokerRouter.activeAdapter().subscribeDepth(orderTokens);
            }
        }

        boolean hadActiveAutomation = sessionStateRepository.get(KEY_HAD_ACTIVE_AUTOMATION)
                .map(Boolean::parseBoolean)
                .orElse(false);

        if (hadActiveAutomation) {
            realMtmEngine.setSessionStatus(SessionStatus.RECOVERY_PAUSED);
            sessionStateRepository.put(KEY_SESSION_STATUS, SessionStatus.RECOVERY_PAUSED.name());
            auditService.log(
                    AuditSeverity.WARN,
                    "RECOVERY",
                    "Backend restarted with prior active automation state; entered RECOVERY_PAUSED. "
                            + "Reconciled " + openOrders.size() + " open order(s). Live MTM monitoring active."
            );
        } else {
            realMtmEngine.setSessionStatus(SessionStatus.ACTIVE);
            sessionStateRepository.put(KEY_SESSION_STATUS, SessionStatus.ACTIVE.name());
            auditService.log(
                    AuditSeverity.INFO,
                    "STARTUP",
                    "TradeGrid initialized in " + brokerRouter.getMode() + " mode. Reconciled "
                            + openOrders.size() + " open order(s)."
            );
        }
    }
}
