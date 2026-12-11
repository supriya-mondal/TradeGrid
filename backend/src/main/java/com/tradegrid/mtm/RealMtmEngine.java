package com.tradegrid.mtm;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.config.MarketHours;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.ManagedPosition;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.PositionType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.domain.SessionStatus;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Service
public class RealMtmEngine {

    private final Clock clock;
    private final BrokerRouter brokerRouter;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final DepthSweepCalculator depthSweepCalculator;
    private final ScopeFilter scopeFilter;
    private final AuditService auditService;
    private final long staleThresholdMs;

    private final Map<Long, OrderBookSnapshot> latestDepth = new ConcurrentHashMap<>();
    private final Set<Long> dirtyDepthTokens = ConcurrentHashMap.newKeySet();
    private volatile List<BrokerPosition> cachedPositions = List.of();
    private final AtomicReference<SessionStatus> sessionStatus = new AtomicReference<>(SessionStatus.ACTIVE);
    private final AtomicBoolean dirty = new AtomicBoolean(true);
    private volatile boolean lastFeedHealthy = true;
    private volatile boolean lastMarketOpen = true;
    private volatile boolean lastKiteConnected = false;
    private volatile String lastFeedIssueKey = "";

    public RealMtmEngine(
            Clock clock,
            BrokerRouter brokerRouter,
            DepthSweepCalculator depthSweepCalculator,
            ScopeFilter scopeFilter,
            AuditService auditService,
            TradeGridProperties properties
    ) {
        this(clock, brokerRouter, null, depthSweepCalculator, scopeFilter, auditService, properties);
    }

    @Autowired
    public RealMtmEngine(
            Clock clock,
            BrokerRouter brokerRouter,
            KiteBrokerAdapter kiteBrokerAdapter,
            DepthSweepCalculator depthSweepCalculator,
            ScopeFilter scopeFilter,
            AuditService auditService,
            TradeGridProperties properties
    ) {
        this.clock = clock;
        this.brokerRouter = brokerRouter;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.depthSweepCalculator = depthSweepCalculator;
        this.scopeFilter = scopeFilter;
        this.auditService = auditService;
        this.staleThresholdMs = properties.mtm() != null
                ? properties.mtm().staleThresholdMs()
                : TradeGridConstants.MTM_STALE_THRESHOLD_MS;
    }

    @PostConstruct
    public void init() {
        brokerRouter.registerDepthListener(this::onDepthUpdate);
        if (kiteBrokerAdapter != null) {
            kiteBrokerAdapter.addOrderUpdateListener(() -> {
                if (brokerRouter.getMode() == ExecutionMode.LIVE && brokerRouter.isKiteConnected()) {
                    refreshPositions();
                }
            });
        }
    }

    @Scheduled(fixedDelayString = "${tradegrid.mtm.live-position-sync-ms:5000}")
    public void syncLiveBrokerPositions() {
        if (!MarketHours.isMarketOpen(clock.instant())) {
            return;
        }
        if (brokerRouter.getMode() == ExecutionMode.LIVE && brokerRouter.isKiteConnected()) {
            try {
                refreshPositions();
            } catch (RuntimeException ignored) {
                // Transient Kite errors must not disrupt scheduled sync
            }
        }
    }

    public void onDepthUpdate(OrderBookSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        latestDepth.put(snapshot.instrumentToken(), snapshot);
        dirtyDepthTokens.add(snapshot.instrumentToken());
        dirty.set(true);
    }

    public List<OrderBookSnapshot> consumeDirtyDepthSnapshots() {
        if (dirtyDepthTokens.isEmpty()) {
            return List.of();
        }
        List<OrderBookSnapshot> updates = new ArrayList<>();
        for (Long token : List.copyOf(dirtyDepthTokens)) {
            if (dirtyDepthTokens.remove(token)) {
                OrderBookSnapshot snap = latestDepth.get(token);
                if (snap != null) {
                    updates.add(snap);
                }
            }
        }
        return updates;
    }

    public Optional<OrderBookSnapshot> getLatestDepth(long instrumentToken) {
        return Optional.ofNullable(latestDepth.get(instrumentToken));
    }

    public void refreshPositions() {
        List<BrokerPosition> fetched = brokerRouter.activeAdapter().fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .toList();
        List<BrokerPosition> previous = this.cachedPositions;
        List<BrokerPosition> next = List.copyOf(fetched);
        this.cachedPositions = next;

        Set<Long> tokens = next.stream()
                .filter(p -> p.netQty() != 0)
                .map(BrokerPosition::instrumentToken)
                .collect(Collectors.toSet());
        if (!tokens.isEmpty()) {
            brokerRouter.activeAdapter().subscribeDepth(tokens);
        }
        if (!next.equals(previous) || previous.isEmpty()) {
            dirty.set(true);
        }
    }

    public void setSessionStatus(SessionStatus status) {
        sessionStatus.set(status);
        dirty.set(true);
    }

    public SessionStatus getSessionStatus() {
        return sessionStatus.get();
    }

    public boolean consumeDirty() {
        return dirty.getAndSet(false);
    }

    public void markDirty() {
        dirty.set(true);
    }

    public void clearDepthCache() {
        latestDepth.clear();
        dirtyDepthTokens.clear();
        dirty.set(true);
    }

    public MtmSnapshot evaluateSnapshot() {
        Instant now = clock.instant();
        List<ManagedPosition> managedPositions = new ArrayList<>();
        List<ManagedPosition> closedPositions = new ArrayList<>();
        BigDecimal totalRealMtm = BigDecimal.ZERO;
        BigDecimal totalRealizedPnl = BigDecimal.ZERO;
        List<String> staleSymbols = new ArrayList<>();
        List<String> indeterminateAskSymbols = new ArrayList<>();

        for (BrokerPosition pos : cachedPositions) {
            if (pos.realizedPnl() != null) {
                totalRealizedPnl = totalRealizedPnl.add(pos.realizedPnl());
            }
            Instrument inst = pos.instrument();
            int lotSize = Math.max(1, inst.lotSize());
            BigDecimal realized = pos.realizedPnl() != null
                    ? pos.realizedPnl().setScale(2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

            BigDecimal buyAvg = pos.buyAvg() != null
                    ? pos.buyAvg().setScale(2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            BigDecimal sellAvg = pos.sellAvg() != null
                    ? pos.sellAvg().setScale(2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

            if (pos.netQty() == 0) {
                closedPositions.add(new ManagedPosition(
                        pos.tradingSymbol(),
                        Exchange.valueOf(pos.exchange()),
                        ProductType.valueOf(pos.product()),
                        pos.instrumentToken(),
                        inst.underlying(),
                        inst.strike(),
                        inst.expiry(),
                        inst.optionType(),
                        lotSize,
                        0,
                        0,
                        pos.sellQty() > pos.buyQty() ? PositionType.SHORT : PositionType.LONG,
                        pos.averagePrice().setScale(2, RoundingMode.HALF_UP),
                        null,
                        null,
                        realized,
                        pos.buyQty(),
                        pos.sellQty(),
                        buyAvg,
                        sellAvg,
                        false,
                        false,
                        false,
                        false,
                        null
                ));
                continue;
            }

            OrderBookSnapshot depth = latestDepth.get(pos.instrumentToken());
            boolean stale = depth == null || depth.lastTickAt() == null
                    || Duration.between(depth.lastTickAt(), now).toMillis() > staleThresholdMs;

            DepthSweepResult sweep = depthSweepCalculator.calculate(pos.netQty(), pos.averagePrice(), depth);

            if (stale) {
                staleSymbols.add(pos.tradingSymbol());
            }
            if (sweep.indeterminateAsk()) {
                indeterminateAskSymbols.add(pos.tradingSymbol());
            }
            if (sweep.realPnl() != null) {
                totalRealMtm = totalRealMtm.add(sweep.realPnl());
            }

            int lots = Math.abs(pos.netQty()) / lotSize;

            managedPositions.add(new ManagedPosition(
                    pos.tradingSymbol(),
                    Exchange.valueOf(pos.exchange()),
                    ProductType.valueOf(pos.product()),
                    pos.instrumentToken(),
                    inst.underlying(),
                    inst.strike(),
                    inst.expiry(),
                    inst.optionType(),
                    lotSize,
                    pos.netQty(),
                    lots,
                    pos.netQty() < 0 ? PositionType.SHORT : PositionType.LONG,
                    pos.averagePrice().setScale(2, RoundingMode.HALF_UP),
                    sweep.sweepPrice() != null ? sweep.sweepPrice().setScale(2, RoundingMode.HALF_UP) : null,
                    sweep.realPnl(),
                    realized,
                    pos.buyQty(),
                    pos.sellQty(),
                    buyAvg,
                    sellAvg,
                    sweep.thinBook(),
                    sweep.illiquid(),
                    stale,
                    sweep.indeterminateAsk(),
                    depth != null ? depth.lastTickAt() : null
            ));
        }

        boolean healthy = staleSymbols.isEmpty() && indeterminateAskSymbols.isEmpty();
        FeedHealthStatus feedHealth = new FeedHealthStatus(
                healthy,
                healthy ? "LIVE" : "FEED_STALE",
                List.copyOf(staleSymbols),
                List.copyOf(indeterminateAskSymbols)
        );

        return new MtmSnapshot(
                brokerRouter.getMode(),
                brokerRouter.getFeedSource(),
                MarketHours.isMarketOpen(now),
                brokerRouter.activeAdapter().isConnected(),
                brokerRouter.isKiteConnected(),
                sessionStatus.get(),
                totalRealMtm.setScale(2, RoundingMode.HALF_UP),
                totalRealizedPnl.setScale(2, RoundingMode.HALF_UP),
                feedHealth,
                List.copyOf(managedPositions),
                List.copyOf(closedPositions),
                now
        );
    }

    @Scheduled(fixedDelayString = "${tradegrid.mtm.watchdog-interval-ms:500}")
    public void feedWatchdog() {
        MtmSnapshot snapshot = evaluateSnapshot();
        boolean marketOpen = snapshot.marketOpen();
        boolean liveFeedClosed = snapshot.feedSource() == com.tradegrid.domain.FeedSource.LIVE_FEED && !marketOpen;
        boolean currentlyHealthy = snapshot.feedHealth().healthy();
        String issueKey = snapshot.feedHealth().staleSymbols() + "|" + snapshot.feedHealth().indeterminateAskSymbols();

        boolean healthChanged = currentlyHealthy != lastFeedHealthy;
        boolean marketChanged = marketOpen != lastMarketOpen;
        boolean kiteConnectedChanged = snapshot.kiteConnected() != lastKiteConnected;
        boolean issueChanged = !issueKey.equals(lastFeedIssueKey);

        if (healthChanged) {
            lastFeedHealthy = currentlyHealthy;
            if (!liveFeedClosed) {
                if (!currentlyHealthy) {
                    auditService.log(
                            AuditSeverity.WARN,
                            "FEED_HEALTH",
                            "Feed stale or indeterminate Ask detected: stale=" + snapshot.feedHealth().staleSymbols()
                                    + ", noAsk=" + snapshot.feedHealth().indeterminateAskSymbols()
                    );
                } else {
                    auditService.log(
                            AuditSeverity.INFO,
                            "FEED_HEALTH",
                            "Market depth feed recovered and is LIVE"
                    );
                }
            }
        }
        lastMarketOpen = marketOpen;
        lastKiteConnected = snapshot.kiteConnected();
        lastFeedIssueKey = issueKey;
        if (healthChanged || marketChanged || issueChanged || kiteConnectedChanged) {
            dirty.set(true);
        }
    }
}
