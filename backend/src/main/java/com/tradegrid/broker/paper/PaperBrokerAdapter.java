package com.tradegrid.broker.paper;

import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.persistence.PaperOrderRepository;
import com.tradegrid.persistence.PaperPositionRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

@Component
public class PaperBrokerAdapter implements BrokerAdapter {

    private static final Logger log = LoggerFactory.getLogger(PaperBrokerAdapter.class);

    private final PaperPositionRepository positionRepository;
    private final PaperOrderRepository orderRepository;
    private final DefaultInstrumentCatalog catalog;
    private final SyntheticDepthFeedGenerator syntheticGenerator;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final Clock clock;

    private final List<Consumer<OrderBookSnapshot>> depthListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> orderUpdateListeners = new CopyOnWriteArrayList<>();
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, OrderBookSnapshot> latestDepthByToken = new ConcurrentHashMap<>();
    private final Map<String, PaperScenario> symbolScenarios = new ConcurrentHashMap<>();
    private final Set<String> forceRejectSymbols = ConcurrentHashMap.newKeySet();
    private final Set<String> fillOnCancelSymbols = ConcurrentHashMap.newKeySet();
    private volatile PaperScenario globalScenario = PaperScenario.NORMAL;
    private volatile boolean useSimulatorFeed = true;
    private volatile long simulatorTickIntervalMs;
    private volatile Instant lastSyntheticTickAt;

    public PaperBrokerAdapter(
            PaperPositionRepository positionRepository,
            PaperOrderRepository orderRepository,
            DefaultInstrumentCatalog catalog,
            SyntheticDepthFeedGenerator syntheticGenerator,
            KiteBrokerAdapter kiteBrokerAdapter,
            Clock clock
    ) {
        this(positionRepository, orderRepository, catalog, syntheticGenerator, kiteBrokerAdapter, clock, 500L);
    }

    @Autowired
    public PaperBrokerAdapter(
            PaperPositionRepository positionRepository,
            PaperOrderRepository orderRepository,
            DefaultInstrumentCatalog catalog,
            SyntheticDepthFeedGenerator syntheticGenerator,
            KiteBrokerAdapter kiteBrokerAdapter,
            Clock clock,
            @Value("${tradegrid.paper.synthetic-tick-interval-ms:500}") long initialTickIntervalMs
    ) {
        this.positionRepository = positionRepository;
        this.orderRepository = orderRepository;
        this.catalog = catalog;
        this.syntheticGenerator = syntheticGenerator;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.clock = clock;
        this.simulatorTickIntervalMs = Math.max(50L, Math.min(10000L, initialTickIntervalMs));
        this.lastSyntheticTickAt = clock.instant();
    }

    @PostConstruct
    public void init() {
        kiteBrokerAdapter.addDepthListener(snapshot -> {
            if (useSimulatorFeed || !kiteBrokerAdapter.isConnected()) {
                return;
            }
            if (globalScenario == PaperScenario.NORMAL) {
                publishDepth(snapshot);
            }
        });
    }

    public boolean isUseSimulatorFeed() {
        return useSimulatorFeed;
    }

    public void setUseSimulatorFeed(boolean useSimulatorFeed) {
        this.useSimulatorFeed = useSimulatorFeed;
    }

    public long getSimulatorTickIntervalMs() {
        return simulatorTickIntervalMs;
    }

    public void setSimulatorTickIntervalMs(long ms) {
        this.simulatorTickIntervalMs = Math.max(50L, Math.min(10000L, ms));
    }

    public int getSimulatorMaxTickStep() {
        return syntheticGenerator.getMaxTickStep();
    }

    public void setSimulatorMaxTickStep(int step) {
        syntheticGenerator.setMaxTickStep(step);
    }

    @Override
    public ExecutionMode getMode() {
        return ExecutionMode.PAPER;
    }

    @Override
    public boolean isConnected() {
        return true;
    }

    @Override
    public List<BrokerPosition> fetchOpenPositions() {
        return positionRepository.findAll().stream()
                .map(row -> {
                    Optional<Instrument> instOpt = catalog.resolveOrRegisterFallback(
                            row.tradingSymbol(),
                            row.exchange(),
                            row.instrumentToken()
                    );
                    if (instOpt.isEmpty()) {
                        log.warn("Skipping persisted paper position with unresolvable instrument: symbol={}, exchange={}",
                                row.tradingSymbol(), row.exchange());
                        return null;
                    }
                    Instrument inst = instOpt.get();
                    int buyQty = row.buyQty() > 0 || row.sellQty() > 0 ? row.buyQty() : (row.netQty() > 0 ? row.netQty() : 0);
                    int sellQty = row.buyQty() > 0 || row.sellQty() > 0 ? row.sellQty() : (row.netQty() < 0 ? Math.abs(row.netQty()) : 0);
                    BigDecimal buyAvg = row.buyAvg() != null && row.buyAvg().compareTo(BigDecimal.ZERO) > 0
                            ? row.buyAvg()
                            : (buyQty > 0 ? row.averagePrice() : BigDecimal.ZERO);
                    BigDecimal sellAvg = row.sellAvg() != null && row.sellAvg().compareTo(BigDecimal.ZERO) > 0
                            ? row.sellAvg()
                            : (sellQty > 0 ? row.averagePrice() : BigDecimal.ZERO);
                    return new BrokerPosition(
                            row.tradingSymbol(),
                            row.exchange(),
                            row.product(),
                            row.instrumentToken(),
                            row.netQty(),
                            row.averagePrice(),
                            row.realizedPnl(),
                            buyQty,
                            sellQty,
                            buyAvg,
                            sellAvg,
                            inst
                    );
                })
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    @Override
    public List<BrokerOrder> fetchOpenOrders() {
        List<BrokerOrder> openOrders = orderRepository.findOpenOrders();
        for (BrokerOrder order : openOrders) {
            if (catalog.findBySymbol(order.tradingSymbol()).isEmpty()) {
                catalog.resolveOrRegisterFallback(order.tradingSymbol(), order.exchange().name(), 0L);
            }
        }
        return openOrders;
    }

    @Override
    public Optional<BrokerOrder> fetchOrder(String orderId) {
        return orderRepository.findById(orderId);
    }

    @Override
    public void subscribeDepth(Set<Long> instrumentTokens) {
        if (instrumentTokens == null || instrumentTokens.isEmpty()) {
            return;
        }
        subscribedTokens.addAll(instrumentTokens);
        if (kiteBrokerAdapter.isConnected()) {
            kiteBrokerAdapter.subscribeDepth(instrumentTokens);
        }
    }

    @Override
    public void addDepthListener(Consumer<OrderBookSnapshot> listener) {
        depthListeners.add(listener);
    }

    public void addOrderUpdateListener(Runnable listener) {
        if (listener != null) {
            orderUpdateListeners.add(listener);
        }
    }

    private void notifyOrderUpdateListeners() {
        for (Runnable listener : orderUpdateListeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                log.debug("Paper order update listener error: {}", ex.getMessage());
            }
        }
    }

    @Override
    public String placeOrder(OrderRequest request) {
        String orderId = "PAPER-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        boolean rejected = forceRejectSymbols.contains(request.tradingSymbol());
        BrokerOrder order = new BrokerOrder(
                orderId,
                request.tradingSymbol(),
                request.exchange(),
                request.product(),
                request.side(),
                request.orderType(),
                request.price(),
                request.quantity(),
                0,
                rejected ? OrderStatus.REJECTED : OrderStatus.OPEN,
                rejected ? "Simulated RMS/margin rejection" : "Paper order accepted",
                clock.instant()
        );
        orderRepository.insert(order);
        catalog.findBySymbol(request.tradingSymbol())
                .ifPresent(inst -> subscribeDepth(Set.of(inst.token())));
        if (!rejected) {
            tryMatchOrder(order);
        }
        notifyOrderUpdateListeners();
        return orderId;
    }

    @Override
    public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {
        BrokerOrder existing = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown paper order: " + orderId));
        if (existing.status() != OrderStatus.OPEN) {
            return;
        }
        orderRepository.updateOrder(orderId, newPrice, newQuantity, existing.filledQty(), OrderStatus.OPEN, "Modified in paper mode");
        BrokerOrder updated = new BrokerOrder(
                existing.orderId(),
                existing.tradingSymbol(),
                existing.exchange(),
                existing.product(),
                existing.side(),
                existing.orderType(),
                newPrice,
                newQuantity,
                existing.filledQty(),
                OrderStatus.OPEN,
                "Modified in paper mode",
                existing.placedAt()
        );
        tryMatchOrder(updated);
        notifyOrderUpdateListeners();
    }

    @Override
    public void cancelOrder(String orderId) {
        BrokerOrder existing = orderRepository.findById(orderId).orElse(null);
        if (existing == null || existing.status() != OrderStatus.OPEN) {
            return;
        }
        if (fillOnCancelSymbols.contains(existing.tradingSymbol())) {
            executeFill(existing, existing.price());
            return;
        }
        orderRepository.updateOrder(orderId, existing.price(), existing.quantity(), existing.filledQty(), OrderStatus.CANCELLED, "Cancelled in paper mode");
        notifyOrderUpdateListeners();
    }

    @Override
    public Collection<Instrument> getInstrumentMaster() {
        return catalog.all();
    }

    @Override
    public Optional<Instrument> findInstrument(String tradingSymbol) {
        return catalog.findBySymbol(tradingSymbol);
    }

    public void seedPosition(
            String tradingSymbol,
            String product,
            int lots,
            boolean isShort,
            BigDecimal averagePrice,
            BigDecimal realizedPnl
    ) {
        Instrument inst = catalog.findBySymbol(tradingSymbol)
                .orElseThrow(() -> new IllegalArgumentException("Unsupported instrument: " + tradingSymbol));
        int netQty = lots * inst.lotSize() * (isShort ? -1 : 1);
        int buyQty = isShort ? 0 : Math.abs(netQty);
        int sellQty = isShort ? Math.abs(netQty) : 0;
        BigDecimal buyAvg = isShort ? BigDecimal.ZERO : averagePrice;
        BigDecimal sellAvg = isShort ? averagePrice : BigDecimal.ZERO;
        positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                inst.tradingSymbol(),
                inst.exchange().name(),
                product,
                inst.token(),
                netQty,
                averagePrice,
                realizedPnl != null ? realizedPnl : BigDecimal.ZERO,
                buyQty,
                sellQty,
                buyAvg,
                sellAvg,
                clock.instant()
        ));
        syntheticGenerator.setAnchorPrice(inst.token(), averagePrice);
        subscribedTokens.add(inst.token());
        if (lots > 0) {
            PaperScenario scenario = symbolScenarios.getOrDefault(inst.tradingSymbol(), globalScenario);
            if (scenario != PaperScenario.STALE_FEED) {
                publishDepth(syntheticGenerator.peekSnapshot(inst, scenario, clock.instant()));
            }
        }
    }

    public void seedRawOrder(BrokerOrder order) {
        orderRepository.insert(order);
    }

    public void setForceReject(String tradingSymbol, boolean reject) {
        if (reject) {
            forceRejectSymbols.add(tradingSymbol);
        } else {
            forceRejectSymbols.remove(tradingSymbol);
        }
    }

    public void setFillOnCancel(String tradingSymbol, boolean fillOnCancel) {
        if (fillOnCancel) {
            fillOnCancelSymbols.add(tradingSymbol);
        } else {
            fillOnCancelSymbols.remove(tradingSymbol);
        }
    }

    public void clearPositions() {
        positionRepository.deleteAll();
        orderRepository.deleteAll();
        forceRejectSymbols.clear();
        fillOnCancelSymbols.clear();
        subscribedTokens.clear();
        latestDepthByToken.clear();
        symbolScenarios.clear();
        globalScenario = PaperScenario.NORMAL;
        syntheticGenerator.clearAnchors();
        notifyOrderUpdateListeners();
    }

    public OrderBookSnapshot getOrInitQuote(Instrument inst) {
        if (inst == null) {
            return null;
        }
        OrderBookSnapshot cached = latestDepthByToken.get(inst.token());
        if (cached != null) {
            return cached;
        }
        PaperScenario scenario = symbolScenarios.getOrDefault(inst.tradingSymbol(), globalScenario);
        return syntheticGenerator.peekSnapshot(inst, scenario, clock.instant());
    }

    public PaperScenario getGlobalScenario() {
        return globalScenario;
    }

    public Set<String> getForceRejectSymbols() {
        return Set.copyOf(forceRejectSymbols);
    }

    public void setScenario(String symbol, PaperScenario scenario) {
        if (symbol == null || symbol.isBlank()) {
            this.globalScenario = scenario;
        } else {
            this.symbolScenarios.put(symbol, scenario);
        }
    }

    public void publishDepth(OrderBookSnapshot snapshot) {
        if (snapshot != null) {
            latestDepthByToken.put(snapshot.instrumentToken(), snapshot);
        }
        for (Consumer<OrderBookSnapshot> listener : depthListeners) {
            listener.accept(snapshot);
        }
        matchOpenOrdersForToken(snapshot != null ? snapshot.instrumentToken() : 0L);
    }

    @Scheduled(fixedDelayString = "${tradegrid.paper.tick-poll-ms:50}")
    public void emitSyntheticTicks() {
        if (!useSimulatorFeed || subscribedTokens.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        if (lastSyntheticTickAt != null
                && Duration.between(lastSyntheticTickAt, now).toMillis() < simulatorTickIntervalMs) {
            return;
        }
        lastSyntheticTickAt = now;
        for (Long token : subscribedTokens) {
            Optional<Instrument> instOpt = catalog.findByToken(token);
            if (instOpt.isEmpty()) {
                continue;
            }
            Instrument inst = instOpt.get();
            PaperScenario scenario = symbolScenarios.getOrDefault(inst.tradingSymbol(), globalScenario);
            if (scenario == PaperScenario.STALE_FEED) {
                continue;
            }
            OrderBookSnapshot tick = syntheticGenerator.nextTick(inst, scenario, now);
            publishDepth(tick);
        }
    }

    private void matchOpenOrdersForToken(long token) {
        if (token == 0L) {
            return;
        }
        for (BrokerOrder order : orderRepository.findOpenOrders()) {
            Optional<Instrument> inst = catalog.findBySymbol(order.tradingSymbol());
            if (inst.isPresent() && inst.get().token() == token) {
                tryMatchOrder(order);
            }
        }
    }

    private void tryMatchOrder(BrokerOrder order) {
        Optional<Instrument> instOpt = catalog.findBySymbol(order.tradingSymbol());
        if (instOpt.isEmpty()) {
            return;
        }
        Instrument inst = instOpt.get();
        OrderBookSnapshot depth = latestDepthByToken.get(inst.token());
        if (depth == null) {
            PaperScenario scenario = symbolScenarios.getOrDefault(inst.tradingSymbol(), globalScenario);
            if (scenario == PaperScenario.STALE_FEED) {
                return;
            }
            depth = syntheticGenerator.peekSnapshot(inst, scenario, clock.instant());
            latestDepthByToken.put(inst.token(), depth);
        }
        if (order.side() == OrderSide.BUY) {
            BigDecimal bestAsk = firstValidPrice(depth.asks());
            if (bestAsk != null && order.price().compareTo(bestAsk) >= 0) {
                executeFill(order, bestAsk);
            }
        } else {
            BigDecimal bestBid = firstValidPrice(depth.bids());
            if (bestBid != null && order.price().compareTo(bestBid) <= 0) {
                executeFill(order, bestBid);
            }
        }
    }

    private void executeFill(BrokerOrder order, BigDecimal fillPrice) {
        int remaining = order.quantity() - order.filledQty();
        if (remaining <= 0) {
            return;
        }
        orderRepository.updateOrder(
                order.orderId(),
                order.price(),
                order.quantity(),
                order.quantity(),
                OrderStatus.COMPLETE,
                "Filled @ " + fillPrice.toPlainString()
        );

        int signedDelta = order.side() == OrderSide.BUY ? remaining : -remaining;
        Optional<PaperPositionRepository.PaperPositionRow> existingOpt = positionRepository.findAll().stream()
                .filter(p -> p.tradingSymbol().equals(order.tradingSymbol()))
                .findFirst();

        if (existingOpt.isPresent()) {
            PaperPositionRepository.PaperPositionRow pos = existingOpt.get();
            int oldNet = pos.netQty();
            int newNetQty = oldNet + signedDelta;
            BigDecimal realized = pos.realizedPnl();

            if ((oldNet < 0 && signedDelta > 0) || (oldNet > 0 && signedDelta < 0)) {
                int closedQty = Math.min(Math.abs(oldNet), Math.abs(signedDelta));
                BigDecimal tradePnl = oldNet < 0
                        ? pos.averagePrice().subtract(fillPrice).multiply(BigDecimal.valueOf(closedQty))
                        : fillPrice.subtract(pos.averagePrice()).multiply(BigDecimal.valueOf(closedQty));
                realized = realized.add(tradePnl).setScale(2, RoundingMode.HALF_UP);
            }

            BigDecimal newAvg;
            if (oldNet == 0 || (oldNet > 0 && newNetQty < 0) || (oldNet < 0 && newNetQty > 0)) {
                newAvg = fillPrice.setScale(2, RoundingMode.HALF_UP);
            } else if ((oldNet > 0 && signedDelta > 0) || (oldNet < 0 && signedDelta < 0)) {
                int oldAbs = Math.abs(oldNet);
                int addAbs = Math.abs(signedDelta);
                BigDecimal totalCost = pos.averagePrice().multiply(BigDecimal.valueOf(oldAbs))
                        .add(fillPrice.multiply(BigDecimal.valueOf(addAbs)));
                newAvg = totalCost.divide(BigDecimal.valueOf(oldAbs + addAbs), 2, RoundingMode.HALF_UP);
            } else {
                newAvg = pos.averagePrice();
            }

            int buyQty = pos.buyQty();
            BigDecimal buyAvg = pos.buyAvg() != null ? pos.buyAvg() : BigDecimal.ZERO;
            int sellQty = pos.sellQty();
            BigDecimal sellAvg = pos.sellAvg() != null ? pos.sellAvg() : BigDecimal.ZERO;
            if (order.side() == OrderSide.BUY) {
                BigDecimal totalBuyCost = buyAvg.multiply(BigDecimal.valueOf(buyQty))
                        .add(fillPrice.multiply(BigDecimal.valueOf(remaining)));
                buyQty += remaining;
                buyAvg = totalBuyCost.divide(BigDecimal.valueOf(buyQty), 2, RoundingMode.HALF_UP);
            } else {
                BigDecimal totalSellCost = sellAvg.multiply(BigDecimal.valueOf(sellQty))
                        .add(fillPrice.multiply(BigDecimal.valueOf(remaining)));
                sellQty += remaining;
                sellAvg = totalSellCost.divide(BigDecimal.valueOf(sellQty), 2, RoundingMode.HALF_UP);
            }

            positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                    pos.tradingSymbol(),
                    pos.exchange(),
                    pos.product(),
                    pos.instrumentToken(),
                    newNetQty,
                    newAvg,
                    realized,
                    buyQty,
                    sellQty,
                    buyAvg,
                    sellAvg,
                    clock.instant()
            ));
        } else {
            Instrument inst = catalog.resolveOrRegisterFallback(order.tradingSymbol(), order.exchange().name(), 0L)
                    .orElseThrow(() -> new IllegalStateException("Unknown instrument: " + order.tradingSymbol()));
            int buyQty = order.side() == OrderSide.BUY ? remaining : 0;
            int sellQty = order.side() == OrderSide.SELL ? remaining : 0;
            BigDecimal buyAvg = order.side() == OrderSide.BUY ? fillPrice.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            BigDecimal sellAvg = order.side() == OrderSide.SELL ? fillPrice.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                    order.tradingSymbol(),
                    order.exchange().name(),
                    order.product().name(),
                    inst.token(),
                    signedDelta,
                    fillPrice.setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.ZERO,
                    buyQty,
                    sellQty,
                    buyAvg,
                    sellAvg,
                    clock.instant()
            ));
        }
        catalog.findBySymbol(order.tradingSymbol()).ifPresent(inst -> {
            if (!syntheticGenerator.hasAnchor(inst.token())) {
                syntheticGenerator.setAnchorPrice(inst.token(), fillPrice);
            }
            subscribeDepth(Set.of(inst.token()));
            if (latestDepthByToken.get(inst.token()) == null) {
                PaperScenario scenario = symbolScenarios.getOrDefault(inst.tradingSymbol(), globalScenario);
                if (scenario != PaperScenario.STALE_FEED) {
                    publishDepth(syntheticGenerator.peekSnapshot(inst, scenario, clock.instant()));
                }
            }
        });
        notifyOrderUpdateListeners();
    }

    private static BigDecimal firstValidPrice(List<DepthLevel> levels) {
        if (levels == null) {
            return null;
        }
        for (DepthLevel l : levels) {
            if (l != null && l.quantity() > 0 && l.price() != null && l.price().compareTo(BigDecimal.ZERO) > 0) {
                return l.price();
            }
        }
        return null;
    }
}
