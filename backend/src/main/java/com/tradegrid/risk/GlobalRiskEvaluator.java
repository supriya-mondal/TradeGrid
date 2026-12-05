package com.tradegrid.risk;

import com.tradegrid.audit.AuditService;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.ManagedPosition;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.RiskPolicyRepository;
import com.tradegrid.persistence.SessionStateRepository;
import com.tradegrid.recovery.StartupReconciler;
import com.tradegrid.risk.hedge.PositionExclusionService;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

@Service
@DependsOn("sqliteSchemaInitializer")
public class GlobalRiskEvaluator {

    private final RiskPolicyRepository riskPolicyRepository;
    private final SessionStateRepository sessionStateRepository;
    private final PositionExclusionService exclusionService;
    private final RealMtmEngine realMtmEngine;
    private final SafeExitOrchestrator safeExitOrchestrator;
    private final AuditService auditService;
    private final Clock clock;

    private final List<Consumer<RiskStatusSnapshot>> listeners = new CopyOnWriteArrayList<>();

    private GlobalRiskPolicy policy = GlobalRiskPolicy.defaults();
    private RiskStatusSnapshot latestStatus;

    private Instant lossBreachStartedAt;
    private Instant profitBreachStartedAt;
    private Instant lockFloorBreachStartedAt;
    private Instant lockActivationStartedAt;
    private boolean lastStalePaused;

    public GlobalRiskEvaluator(
            RiskPolicyRepository riskPolicyRepository,
            SessionStateRepository sessionStateRepository,
            PositionExclusionService exclusionService,
            RealMtmEngine realMtmEngine,
            SafeExitOrchestrator safeExitOrchestrator,
            AuditService auditService,
            Clock clock
    ) {
        this.riskPolicyRepository = riskPolicyRepository;
        this.sessionStateRepository = sessionStateRepository;
        this.exclusionService = exclusionService;
        this.realMtmEngine = realMtmEngine;
        this.safeExitOrchestrator = safeExitOrchestrator;
        this.auditService = auditService;
        this.clock = clock;
    }

    @PostConstruct
    public synchronized void init() {
        this.policy = riskPolicyRepository.load().orElseGet(GlobalRiskPolicy::defaults);
        if (this.policy.state() == RiskPolicyState.ARMED || this.policy.state() == RiskPolicyState.LOCKED) {
            this.policy = this.policy.withState(RiskPolicyState.RECOVERY_PAUSED, false);
            riskPolicyRepository.save(this.policy);
            auditService.log(
                    AuditSeverity.WARN,
                    "RISK_RECOVERY",
                    "Restored armed risk policy into RECOVERY_PAUSED after restart; click Resume to re-enable."
            );
        }
        this.latestStatus = buildSnapshot(
                this.policy.state(),
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                null,
                0L,
                List.of()
        );
    }

    public void addListener(Consumer<RiskStatusSnapshot> listener) {
        listeners.add(listener);
    }

    public synchronized RiskStatusSnapshot getLatestStatus() {
        if (latestStatus == null) {
            return evaluate(realMtmEngine.evaluateSnapshot());
        }
        return latestStatus;
    }

    public synchronized RiskStatusSnapshot updatePolicy(GlobalRiskPolicy incoming) {
        validatePolicy(incoming);
        boolean shouldArm = incoming.armed() && incoming.anyTriggerEnabled();
        RiskPolicyState nextState = shouldArm ? RiskPolicyState.ARMED : RiskPolicyState.DISARMED;

        this.policy = new GlobalRiskPolicy(
                incoming.profitTargetEnabled(),
                incoming.profitTarget(),
                incoming.lossLimitEnabled(),
                incoming.lossLimit(),
                incoming.lockAndTrailEnabled(),
                incoming.lockActivationProfit(),
                incoming.lockInitialFloor(),
                incoming.trailStepGain(),
                incoming.trailStepFloor(),
                null,
                null,
                incoming.debounceMs(),
                incoming.includeExcludedInMtm(),
                shouldArm,
                nextState,
                null,
                null
        );

        riskPolicyRepository.save(this.policy);
        sessionStateRepository.put(StartupReconciler.KEY_HAD_ACTIVE_AUTOMATION, String.valueOf(shouldArm));
        resetDebounces();
        this.lastStalePaused = false;

        auditService.log(
                AuditSeverity.INFO,
                "RISK_POLICY",
                "Risk policy updated: state=" + nextState
                        + ", profitTarget=" + (policy.profitTargetEnabled() ? "₹" + policy.profitTarget() : "OFF")
                        + ", lossLimit=" + (policy.lossLimitEnabled() ? "₹" + policy.lossLimit() : "OFF")
                        + ", lockAndTrail=" + (policy.lockAndTrailEnabled() ? "ON (act ₹" + policy.lockActivationProfit() + ", floor ₹" + policy.lockInitialFloor() + ")" : "OFF")
                        + ", includeExcludedInMtm=" + policy.includeExcludedInMtm()
        );

        return evaluate(realMtmEngine.evaluateSnapshot());
    }

    public synchronized RiskStatusSnapshot resumeFromRecovery() {
        if (this.policy.state() != RiskPolicyState.RECOVERY_PAUSED) {
            return getLatestStatus();
        }
        RiskPolicyState restored = this.policy.currentLockFloor() != null
                ? RiskPolicyState.LOCKED
                : RiskPolicyState.ARMED;
        this.policy = this.policy.withState(restored, true);
        riskPolicyRepository.save(this.policy);
        sessionStateRepository.put(StartupReconciler.KEY_HAD_ACTIVE_AUTOMATION, "true");
        resetDebounces();
        this.lastStalePaused = false;

        auditService.log(
                AuditSeverity.INFO,
                "RISK_RECOVERY",
                "Resumed risk policy from RECOVERY_PAUSED -> " + restored
        );
        return evaluate(realMtmEngine.evaluateSnapshot());
    }

    @Scheduled(fixedDelayString = "${tradegrid.risk.eval-interval-ms:100}")
    public void scheduledEvaluate() {
        evaluate(realMtmEngine.evaluateSnapshot());
    }

    public synchronized RiskStatusSnapshot evaluate(MtmSnapshot snapshot) {
        List<ManagedPosition> positions = snapshot != null && snapshot.positions() != null
                ? snapshot.positions()
                : List.of();

        BigDecimal eligibleMtm = BigDecimal.ZERO;
        BigDecimal excludedMtm = BigDecimal.ZERO;
        boolean eligibleFeedUnhealthy = false;

        for (ManagedPosition pos : positions) {
            boolean excluded = exclusionService.isExcluded(pos.tradingSymbol());
            if (pos.realPnl() != null) {
                if (excluded) {
                    excludedMtm = excludedMtm.add(pos.realPnl());
                } else {
                    eligibleMtm = eligibleMtm.add(pos.realPnl());
                }
            }
            if (!excluded && (pos.stale() || pos.indeterminateAsk())) {
                eligibleFeedUnhealthy = true;
            }
        }

        if (positions.isEmpty() && snapshot != null && snapshot.feedHealth() != null && !snapshot.feedHealth().healthy()) {
            eligibleFeedUnhealthy = true;
        }

        eligibleMtm = eligibleMtm.setScale(2, RoundingMode.HALF_UP);
        excludedMtm = excludedMtm.setScale(2, RoundingMode.HALF_UP);
        BigDecimal evaluatedMtm = (policy.includeExcludedInMtm()
                ? eligibleMtm.add(excludedMtm)
                : eligibleMtm).setScale(2, RoundingMode.HALF_UP);

        if (policy.state() == RiskPolicyState.DISARMED
                || policy.state() == RiskPolicyState.TRIGGERED_DISARMED
                || policy.state() == RiskPolicyState.RECOVERY_PAUSED) {
            resetDebounces();
            return publishStatus(buildSnapshot(
                    policy.state(), evaluatedMtm, eligibleMtm, excludedMtm, null, 0L, positions
            ));
        }

        if (eligibleFeedUnhealthy) {
            resetDebounces();
            if (!lastStalePaused) {
                lastStalePaused = true;
                auditService.log(
                        AuditSeverity.WARN,
                        "RISK_STALE_PAUSE",
                        "Feed stale or indeterminate Short Ask detected; automated risk triggers PAUSED."
                );
            }
            return publishStatus(buildSnapshot(
                    RiskPolicyState.PAUSED_STALE_FEED, evaluatedMtm, eligibleMtm, excludedMtm, null, 0L, positions
            ));
        }

        if (lastStalePaused) {
            lastStalePaused = false;
            auditService.log(
                    AuditSeverity.INFO,
                    "RISK_STALE_PAUSE",
                    "Market depth feed healthy; automated risk triggers resumed."
            );
        }

        Instant now = clock.instant();
        evaluateLockAndTrail(evaluatedMtm, now);

        // Evaluate breach conditions independently
        boolean lossBreached = policy.lossLimitEnabled() && policy.lossLimit() != null
                && evaluatedMtm.compareTo(policy.lossLimit()) <= 0;
        boolean lockFloorBreached = policy.lockAndTrailEnabled()
                && policy.state() == RiskPolicyState.LOCKED
                && policy.currentLockFloor() != null
                && evaluatedMtm.compareTo(policy.currentLockFloor()) <= 0;
        boolean profitBreached = policy.profitTargetEnabled() && policy.profitTarget() != null
                && evaluatedMtm.compareTo(policy.profitTarget()) >= 0;

        lossBreachStartedAt = updateBreachStart(lossBreachStartedAt, lossBreached, now);
        lockFloorBreachStartedAt = updateBreachStart(lockFloorBreachStartedAt, lockFloorBreached, now);
        profitBreachStartedAt = updateBreachStart(profitBreachStartedAt, profitBreached, now);

        long lossElapsed = elapsedMs(lossBreachStartedAt, now);
        long lockFloorElapsed = elapsedMs(lockFloorBreachStartedAt, now);
        long profitElapsed = elapsedMs(profitBreachStartedAt, now);

        // Priority: LOSS_LIMIT > LOCK_FLOOR > PROFIT_TARGET
        if (lossBreached && lossElapsed >= policy.debounceMs()) {
            fireTrigger(RiskTriggerType.LOSS_LIMIT, ExitMode.EMERGENCY, evaluatedMtm, now);
            return publishStatus(buildSnapshot(
                    policy.state(), evaluatedMtm, eligibleMtm, excludedMtm, null, 0L, positions
            ));
        }
        if (lockFloorBreached && lockFloorElapsed >= policy.debounceMs()) {
            fireTrigger(RiskTriggerType.LOCK_FLOOR, ExitMode.GRACEFUL, evaluatedMtm, now);
            return publishStatus(buildSnapshot(
                    policy.state(), evaluatedMtm, eligibleMtm, excludedMtm, null, 0L, positions
            ));
        }
        if (profitBreached && profitElapsed >= policy.debounceMs()) {
            fireTrigger(RiskTriggerType.PROFIT_TARGET, ExitMode.GRACEFUL, evaluatedMtm, now);
            return publishStatus(buildSnapshot(
                    policy.state(), evaluatedMtm, eligibleMtm, excludedMtm, null, 0L, positions
            ));
        }

        RiskTriggerType activeType = null;
        long activeElapsed = 0L;
        if (lossBreached) {
            activeType = RiskTriggerType.LOSS_LIMIT;
            activeElapsed = lossElapsed;
        } else if (lockFloorBreached) {
            activeType = RiskTriggerType.LOCK_FLOOR;
            activeElapsed = lockFloorElapsed;
        } else if (profitBreached) {
            activeType = RiskTriggerType.PROFIT_TARGET;
            activeElapsed = profitElapsed;
        } else if (lockActivationStartedAt != null) {
            activeType = RiskTriggerType.LOCK_ACTIVATION;
            activeElapsed = elapsedMs(lockActivationStartedAt, now);
        }

        return publishStatus(buildSnapshot(
                policy.state(), evaluatedMtm, eligibleMtm, excludedMtm, activeType, activeElapsed, positions
        ));
    }

    private void evaluateLockAndTrail(BigDecimal evaluatedMtm, Instant now) {
        if (!policy.lockAndTrailEnabled() || policy.lockActivationProfit() == null || policy.lockInitialFloor() == null) {
            lockActivationStartedAt = null;
            return;
        }

        if (policy.state() == RiskPolicyState.ARMED) {
            boolean activationReached = evaluatedMtm.compareTo(policy.lockActivationProfit()) >= 0;
            lockActivationStartedAt = updateBreachStart(lockActivationStartedAt, activationReached, now);
            if (activationReached && elapsedMs(lockActivationStartedAt, now) >= policy.debounceMs()) {
                BigDecimal newFloor = computeCandidateFloor(evaluatedMtm);
                this.policy = new GlobalRiskPolicy(
                        policy.profitTargetEnabled(),
                        policy.profitTarget(),
                        policy.lossLimitEnabled(),
                        policy.lossLimit(),
                        policy.lockAndTrailEnabled(),
                        policy.lockActivationProfit(),
                        policy.lockInitialFloor(),
                        policy.trailStepGain(),
                        policy.trailStepFloor(),
                        newFloor,
                        evaluatedMtm,
                        policy.debounceMs(),
                        policy.includeExcludedInMtm(),
                        true,
                        RiskPolicyState.LOCKED,
                        policy.lastTriggerReason(),
                        policy.lastTriggeredAt()
                );
                riskPolicyRepository.save(this.policy);
                lockActivationStartedAt = null;
                auditService.log(
                        AuditSeverity.INFO,
                        "LOCK_AND_TRAIL",
                        "Lock & Trail LOCKED at MTM ₹" + evaluatedMtm + " -> Active Floor ₹" + newFloor
                );
            }
            return;
        }

        if (policy.state() == RiskPolicyState.LOCKED) {
            BigDecimal peak = policy.lockPeakProfit() != null ? policy.lockPeakProfit().max(evaluatedMtm) : evaluatedMtm;
            BigDecimal candidateFloor = computeCandidateFloor(evaluatedMtm);
            BigDecimal currentFloor = policy.currentLockFloor() != null ? policy.currentLockFloor() : policy.lockInitialFloor();
            boolean floorRaised = candidateFloor.compareTo(currentFloor) > 0;
            boolean peakRaised = policy.lockPeakProfit() == null || peak.compareTo(policy.lockPeakProfit()) > 0;

            if (floorRaised || peakRaised) {
                BigDecimal updatedFloor = floorRaised ? candidateFloor : currentFloor;
                this.policy = new GlobalRiskPolicy(
                        policy.profitTargetEnabled(),
                        policy.profitTarget(),
                        policy.lossLimitEnabled(),
                        policy.lossLimit(),
                        policy.lockAndTrailEnabled(),
                        policy.lockActivationProfit(),
                        policy.lockInitialFloor(),
                        policy.trailStepGain(),
                        policy.trailStepFloor(),
                        updatedFloor,
                        peak,
                        policy.debounceMs(),
                        policy.includeExcludedInMtm(),
                        true,
                        RiskPolicyState.LOCKED,
                        policy.lastTriggerReason(),
                        policy.lastTriggeredAt()
                );
                if (floorRaised) {
                    riskPolicyRepository.save(this.policy);
                    auditService.log(
                            AuditSeverity.INFO,
                            "LOCK_AND_TRAIL",
                            "Lock & Trail floor trailed up to ₹" + updatedFloor + " (MTM ₹" + evaluatedMtm + ")"
                    );
                }
            }
        }
    }

    private BigDecimal computeCandidateFloor(BigDecimal evaluatedMtm) {
        BigDecimal floor = policy.lockInitialFloor();
        if (policy.trailStepGain() != null
                && policy.trailStepFloor() != null
                && policy.trailStepGain().compareTo(BigDecimal.ZERO) > 0
                && policy.trailStepFloor().compareTo(BigDecimal.ZERO) > 0
                && evaluatedMtm.compareTo(policy.lockActivationProfit()) > 0) {
            BigDecimal excess = evaluatedMtm.subtract(policy.lockActivationProfit());
            long steps = excess.divideToIntegralValue(policy.trailStepGain()).longValue();
            if (steps > 0) {
                floor = floor.add(policy.trailStepFloor().multiply(BigDecimal.valueOf(steps)));
            }
        }
        return floor.setScale(2, RoundingMode.HALF_UP);
    }

    private void fireTrigger(RiskTriggerType type, ExitMode exitMode, BigDecimal evaluatedMtm, Instant now) {
        String reason = switch (type) {
            case LOSS_LIMIT -> "Global Loss Limit breached (MTM ₹" + evaluatedMtm + " <= ₹" + policy.lossLimit() + ")";
            case LOCK_FLOOR -> "Lock & Trail floor breached (MTM ₹" + evaluatedMtm + " <= ₹" + policy.currentLockFloor() + ")";
            case PROFIT_TARGET -> "Global Profit Target reached (MTM ₹" + evaluatedMtm + " >= ₹" + policy.profitTarget() + ")";
            case LOCK_ACTIVATION -> "Lock Activation";
        };

        this.policy = new GlobalRiskPolicy(
                policy.profitTargetEnabled(),
                policy.profitTarget(),
                policy.lossLimitEnabled(),
                policy.lossLimit(),
                policy.lockAndTrailEnabled(),
                policy.lockActivationProfit(),
                policy.lockInitialFloor(),
                policy.trailStepGain(),
                policy.trailStepFloor(),
                policy.currentLockFloor(),
                policy.lockPeakProfit(),
                policy.debounceMs(),
                policy.includeExcludedInMtm(),
                false,
                RiskPolicyState.TRIGGERED_DISARMED,
                reason,
                now
        );

        riskPolicyRepository.save(this.policy);
        sessionStateRepository.put(StartupReconciler.KEY_HAD_ACTIVE_AUTOMATION, "false");
        resetDebounces();

        auditService.log(
                exitMode == ExitMode.EMERGENCY ? AuditSeverity.CRITICAL : AuditSeverity.WARN,
                "RISK_TRIGGER",
                reason + " — triggering " + exitMode + " Safe Exit & latching TRIGGERED_DISARMED"
        );

        safeExitOrchestrator.triggerSafeExit(exitMode, null, null);
    }

    private RiskStatusSnapshot buildSnapshot(
            RiskPolicyState effectiveState,
            BigDecimal evaluatedMtm,
            BigDecimal eligibleMtm,
            BigDecimal excludedMtm,
            RiskTriggerType activeType,
            long activeElapsed,
            List<ManagedPosition> positions
    ) {
        Map<String, Boolean> excludedMap = exclusionService.getExcludedMap();
        Map<String, Boolean> overrideMap = exclusionService.getAllowNakedMap();
        Map<String, List<String>> warnings = exclusionService.computeUnexcludedHedgeWarnings(positions);
        Set<String> protectedHedges = exclusionService.computeProtectedLongHedges(positions);
        return new RiskStatusSnapshot(
                policy,
                effectiveState,
                evaluatedMtm,
                eligibleMtm,
                excludedMtm,
                activeType,
                activeElapsed,
                excludedMap,
                overrideMap,
                warnings,
                protectedHedges
        );
    }

    private RiskStatusSnapshot publishStatus(RiskStatusSnapshot next) {
        RiskStatusSnapshot prev = this.latestStatus;
        this.latestStatus = next;
        if (prev == null || !prev.equals(next)) {
            for (Consumer<RiskStatusSnapshot> listener : listeners) {
                listener.accept(next);
            }
        }
        return next;
    }

    private void resetDebounces() {
        lossBreachStartedAt = null;
        profitBreachStartedAt = null;
        lockFloorBreachStartedAt = null;
        lockActivationStartedAt = null;
    }

    private static Instant updateBreachStart(Instant existing, boolean breached, Instant now) {
        if (!breached) {
            return null;
        }
        return existing != null ? existing : now;
    }

    private static long elapsedMs(Instant start, Instant now) {
        return start == null ? 0L : Math.max(0L, Duration.between(start, now).toMillis());
    }

    private static void validatePolicy(GlobalRiskPolicy incoming) {
        if (incoming == null) {
            throw new IllegalArgumentException("Risk policy body is required");
        }
        if (incoming.debounceMs() < 0) {
            throw new IllegalArgumentException("debounceMs must be >= 0");
        }
        if (incoming.profitTargetEnabled()
                && (incoming.profitTarget() == null || incoming.profitTarget().compareTo(BigDecimal.ZERO) <= 0)) {
            throw new IllegalArgumentException("profitTarget must be > 0 when enabled");
        }
        if (incoming.lossLimitEnabled()
                && (incoming.lossLimit() == null || incoming.lossLimit().compareTo(BigDecimal.ZERO) >= 0)) {
            throw new IllegalArgumentException("lossLimit must be < 0 when enabled");
        }
        if (incoming.lockAndTrailEnabled()) {
            if (incoming.lockActivationProfit() == null || incoming.lockActivationProfit().compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("lockActivationProfit must be > 0 when Lock & Trail is enabled");
            }
            if (incoming.lockInitialFloor() == null
                    || incoming.lockInitialFloor().compareTo(incoming.lockActivationProfit()) >= 0) {
                throw new IllegalArgumentException("lockInitialFloor must be < lockActivationProfit");
            }
            if (incoming.trailStepGain() != null && incoming.trailStepGain().compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("trailStepGain must be >= 0");
            }
            if (incoming.trailStepFloor() != null && incoming.trailStepFloor().compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("trailStepFloor must be >= 0");
            }
        }
    }
}
