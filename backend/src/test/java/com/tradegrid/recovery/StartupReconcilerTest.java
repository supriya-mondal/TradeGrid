package com.tradegrid.recovery;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.SessionStatus;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.SessionStateRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StartupReconcilerTest {

    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private BrokerAdapter brokerAdapter;
    @Mock
    private KiteBrokerAdapter kiteBrokerAdapter;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private SessionStateRepository sessionStateRepository;
    @Mock
    private AuditService auditService;

    @Test
    void entersActiveOnCleanStartup() {
        when(brokerRouter.activeAdapter()).thenReturn(brokerAdapter);
        when(brokerAdapter.fetchOpenOrders()).thenReturn(List.of());
        when(sessionStateRepository.get(StartupReconciler.KEY_HAD_ACTIVE_AUTOMATION)).thenReturn(Optional.empty());

        StartupReconciler reconciler = new StartupReconciler(
                brokerRouter, kiteBrokerAdapter, realMtmEngine, sessionStateRepository, auditService
        );
        reconciler.reconcileOnStartup();

        verify(kiteBrokerAdapter).restorePersistedSessionIfValid();
        verify(realMtmEngine).setSessionStatus(SessionStatus.ACTIVE);
        verify(sessionStateRepository).put(StartupReconciler.KEY_SESSION_STATUS, "ACTIVE");
        verify(auditService).log(eq(AuditSeverity.INFO), eq("STARTUP"), anyString());
    }

    @Test
    void entersRecoveryPausedWhenPriorActiveAutomationExisted() {
        when(brokerRouter.activeAdapter()).thenReturn(brokerAdapter);
        when(brokerAdapter.fetchOpenOrders()).thenReturn(List.of());
        when(sessionStateRepository.get(StartupReconciler.KEY_HAD_ACTIVE_AUTOMATION)).thenReturn(Optional.of("true"));

        StartupReconciler reconciler = new StartupReconciler(
                brokerRouter, kiteBrokerAdapter, realMtmEngine, sessionStateRepository, auditService
        );
        reconciler.reconcileOnStartup();

        verify(realMtmEngine).setSessionStatus(SessionStatus.RECOVERY_PAUSED);
        verify(sessionStateRepository).put(StartupReconciler.KEY_SESSION_STATUS, "RECOVERY_PAUSED");
        verify(auditService).log(eq(AuditSeverity.WARN), eq("RECOVERY"), anyString());
    }
}
