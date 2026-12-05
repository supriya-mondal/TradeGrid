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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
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

    private final PaperPositionRepository positionRepository;
    private final PaperOrderRepository orderRepository;
    private final DefaultInstrumentCatalog catalog;
    private final SyntheticDepthFeedGenerator syntheticGenerator;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final Clock clock;

    private final List<Consumer<OrderBookSnapshot>> depthListeners = new CopyOnWriteArrayList<>();
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, OrderBookSnapshot> latestDepthByToken = new ConcurrentHashMap<>();
    private final Map<String, PaperScenario> symbolScenarios = new ConcurrentHashMap<>();
    private final Set<String> forceRejectSymbols = ConcurrentHashMap.newKeySet();
    private final Set<String> fillOnCancelSymbols = ConcurrentHashMap.newKeySet();
    private volatile PaperScenario globalScenario = PaperScenario.NORMAL;

    public PaperBrokerAdapter(
            PaperPositionRepository positionRepository,
            PaperOrderRepository orderRepository,
            DefaultInstrumentCatalog catalog,
            SyntheticDepthFeedGenerator syntheticGenerator,
            KiteBrokerAdapter kiteBrokerAdapter,
            Clock clock
    ) {
        this.positionRepository = positionRepository;
        this.orderRepository = orderRepository;
        this.catalog = catalog;
        this.syntheticGenerator = syntheticGenerator;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.clock = clock;
    }

    @PostConstruct
    public void init() {
        kiteBrokerAdapter.addDepthListener(snapshot -> {
            if (!kiteBrokerAdapter.isConnected()) {
                return;
            }
            if (globalScenario == PaperScenario.NORMAL) {
                publishDepth(snapshot);
            }
        });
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
                    Instrument inst = catalog.findBySymbol(row.tradingSymbol())
                            .orElseThrow(() -> new IllegalStateException("Unknown instrument: " + row.tradingSymbol()));
                    int buyQty = row.netQty() > 0 ? row.netQty() : 0;
                    int sellQty = row.netQty() < 0 ? Math.abs(row.netQty()) : 0;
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
                            inst
                    );
                })
                .toList();
    }

    @Override
    public List<BrokerOrder> fetchOpenOrders() {
        return orderRepository.findOpenOrders();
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
        positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                inst.tradingSymbol(),
                inst.exchange().name(),
                product,
                inst.token(),
                netQty,
                averagePrice,
                realizedPnl != null ? realizedPnl : BigDecimal.ZERO,
                clock.instant()
        ));
        syntheticGenerator.setAnchorPrice(inst.token(), averagePrice);
        subscribedTokens.add(inst.token());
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

    @Scheduled(fixedDelayString = "${tradegrid.paper.synthetic-tick-interval-ms:500}")
    public void emitSyntheticTicks() {
        if (kiteBrokerAdapter.isConnected() && globalScenario == PaperScenario.NORMAL && symbolScenarios.isEmpty()) {
            return;
        }
        if (subscribedTokens.isEmpty()) {
            return;
        }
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
            OrderBookSnapshot tick = syntheticGenerator.nextTick(inst, scenario, clock.instant());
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
        OrderBookSnapshot depth = latestDepthByToken.get(instOpt.get().token());
        if (depth == null) {
            executeFill(order, order.price());
            return;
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
            int newNetQty = pos.netQty() + signedDelta;
            BigDecimal realized = pos.realizedPnl();

            if ((pos.netQty() < 0 && signedDelta > 0) || (pos.netQty() > 0 && signedDelta < 0)) {
                int closedQty = Math.min(Math.abs(pos.netQty()), Math.abs(signedDelta));
                BigDecimal tradePnl = pos.netQty() < 0
                        ? pos.averagePrice().subtract(fillPrice).multiply(BigDecimal.valueOf(closedQty))
                        : fillPrice.subtract(pos.averagePrice()).multiply(BigDecimal.valueOf(closedQty));
                realized = realized.add(tradePnl).setScale(2, RoundingMode.HALF_UP);
            }

            positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                    pos.tradingSymbol(),
                    pos.exchange(),
                    pos.product(),
                    pos.instrumentToken(),
                    newNetQty,
                    pos.averagePrice(),
                    realized,
                    clock.instant()
            ));
        } else {
            Instrument inst = catalog.findBySymbol(order.tradingSymbol()).orElseThrow();
            positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                    order.tradingSymbol(),
                    order.exchange().name(),
                    order.product().name(),
                    inst.token(),
                    signedDelta,
                    fillPrice,
                    BigDecimal.ZERO,
                    clock.instant()
            ));
        }
        catalog.findBySymbol(order.tradingSymbol())
                .ifPresent(inst -> subscribeDepth(Set.of(inst.token())));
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
