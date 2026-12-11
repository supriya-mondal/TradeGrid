package com.tradegrid.broker.kite;

import com.neovisionaries.ws.client.OpeningHandshakeException;
import com.neovisionaries.ws.client.StatusLine;
import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.mtm.IndexQuote;
import com.tradegrid.persistence.KiteSessionRepository;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.TokenException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.LTPQuote;
import com.zerodhatech.models.OHLCQuote;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import com.zerodhatech.models.OrderResponse;
import com.zerodhatech.models.Position;
import com.zerodhatech.models.Profile;
import com.zerodhatech.models.Quote;
import com.zerodhatech.models.Tick;
import com.zerodhatech.models.User;
import com.zerodhatech.ticker.KiteTicker;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Component
public class KiteBrokerAdapter implements BrokerAdapter {

    private static final Logger log = LoggerFactory.getLogger(KiteBrokerAdapter.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final DefaultInstrumentCatalog catalog;
    private final ScopeFilter scopeFilter;
    private final TradeGridProperties properties;
    private final KiteSessionRepository sessionRepository;
    private final TokenEncryptor tokenEncryptor;
    private final Clock clock;
    private final AuditService auditService;

    private final List<Consumer<OrderBookSnapshot>> depthListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> orderUpdateListeners = new CopyOnWriteArrayList<>();
    private final Map<Long, String> tokenToSymbol = new ConcurrentHashMap<>();
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Map<String, CachedSpotPrice> spotCache = new ConcurrentHashMap<>();

    private record CachedSpotPrice(BigDecimal price, Instant fetchedAt) {
    }

    private record CachedOrder(BrokerOrder order, Instant updatedAt) {
    }

    private final Map<String, CachedOrder> realtimeOrderCache = new ConcurrentHashMap<>();

    private volatile KiteConnect kiteConnect;
    private volatile KiteTicker kiteTicker;
    private volatile String userId;
    private volatile Instant expiresAt;
    private volatile boolean connected;
    private volatile List<BrokerPosition> lastFetchedPositions = List.of();
    private volatile List<BrokerOrder> lastFetchedOpenOrders = List.of();

    public KiteBrokerAdapter(
            DefaultInstrumentCatalog catalog,
            ScopeFilter scopeFilter,
            TradeGridProperties properties,
            KiteSessionRepository sessionRepository,
            TokenEncryptor tokenEncryptor,
            Clock clock
    ) {
        this(catalog, scopeFilter, properties, sessionRepository, tokenEncryptor, clock, null);
    }

    @Autowired
    public KiteBrokerAdapter(
            DefaultInstrumentCatalog catalog,
            ScopeFilter scopeFilter,
            TradeGridProperties properties,
            KiteSessionRepository sessionRepository,
            TokenEncryptor tokenEncryptor,
            Clock clock,
            AuditService auditService
    ) {
        this.catalog = catalog;
        this.scopeFilter = scopeFilter;
        this.properties = properties;
        this.sessionRepository = sessionRepository;
        this.tokenEncryptor = tokenEncryptor;
        this.clock = clock;
        this.auditService = auditService;
        catalog.all().forEach(inst -> tokenToSymbol.put(inst.token(), inst.tradingSymbol()));
    }

    public boolean isConfigured() {
        return properties.kite() != null
                && properties.kite().apiKey() != null && !properties.kite().apiKey().isBlank()
                && properties.kite().apiSecret() != null && !properties.kite().apiSecret().isBlank();
    }

    public String buildLoginUrl() {
        if (!isConfigured()) {
            throw new IllegalStateException("KITE_API_KEY and KITE_API_SECRET environment variables are not configured");
        }
        return new KiteConnect(properties.kite().apiKey().trim()).getLoginURL();
    }

    public synchronized String completeLoginWithRequestToken(String requestToken) {
        if (!isConfigured()) {
            throw new IllegalStateException("KITE_API_KEY and KITE_API_SECRET environment variables are not configured");
        }
        if (requestToken == null || requestToken.isBlank()) {
            throw new IllegalArgumentException("Missing request_token from Kite callback");
        }

        String apiKey = properties.kite().apiKey().trim();
        String apiSecret = properties.kite().apiSecret().trim();

        try {
            KiteConnect client = new KiteConnect(apiKey);
            configureSessionExpiryHook(client);

            User user = client.generateSession(requestToken.trim(), apiSecret);
            client.setAccessToken(user.accessToken);
            if (user.publicToken != null) {
                client.setPublicToken(user.publicToken);
            }

            String resolvedUserId = (user.userId != null && !user.userId.isBlank())
                    ? user.userId
                    : resolveProfileUserId(client);
            Instant sessionExpiry = endOfCurrentIstDay();

            String encSeed = encryptionSeed();
            sessionRepository.save(
                    resolvedUserId,
                    tokenEncryptor.encrypt(user.accessToken, encSeed),
                    tokenEncryptor.encrypt(user.publicToken, encSeed),
                    sessionExpiry
            );

            loadIndexOptionInstruments(client);
            this.kiteConnect = client;
            this.userId = resolvedUserId;
            this.expiresAt = sessionExpiry;
            this.connected = true;
            connectTicker(client);
            return resolvedUserId;
        } catch (KiteException e) {
            this.connected = false;
            throw new IllegalStateException("Kite session exchange failed: " + e.message + " (code " + e.code + ")", e);
        } catch (Exception e) {
            this.connected = false;
            throw new IllegalStateException("Kite session exchange failed: " + e.getMessage(), e);
        }
    }

    public synchronized boolean restorePersistedSessionIfValid() {
        if (!isConfigured()) {
            return false;
        }
        Optional<KiteSessionRepository.KiteSessionRow> rowOpt = sessionRepository.findActive();
        if (rowOpt.isEmpty()) {
            return false;
        }

        KiteSessionRepository.KiteSessionRow row = rowOpt.get();
        Instant now = clock.instant();
        if (!now.isBefore(row.expiresAt())) {
            log.info("Stored Kite session expired at {}; clearing", row.expiresAt());
            sessionRepository.deleteAll();
            return false;
        }

        try {
            String encSeed = encryptionSeed();
            String accessToken = tokenEncryptor.decrypt(row.encryptedAccessToken(), encSeed);
            String publicToken = tokenEncryptor.decrypt(row.encryptedPublicToken(), encSeed);

            KiteConnect client = new KiteConnect(properties.kite().apiKey().trim());
            configureSessionExpiryHook(client);
            client.setAccessToken(accessToken);
            if (publicToken != null) {
                client.setPublicToken(publicToken);
            }

            // Validate token against Kite profile API
            client.getProfile();
            loadIndexOptionInstruments(client);
            this.kiteConnect = client;
            this.userId = row.userId();
            this.expiresAt = row.expiresAt();
            this.connected = true;
            connectTicker(client);
            log.info("Restored encrypted Kite session for user {} (expires {})", row.userId(), row.expiresAt());
            return true;
        } catch (Exception | KiteException e) {
            log.warn("Stored Kite session is invalid or expired on Kite servers; clearing: {}", e.getMessage());
            sessionRepository.deleteAll();
            this.connected = false;
            return false;
        }
    }

    public synchronized void logout() {
        KiteConnect client = this.kiteConnect;
        if (client != null && connected) {
            try {
                client.logout();
            } catch (Exception | KiteException e) {
                log.debug("Best-effort Kite logout error: {}", e.getMessage());
            }
        }
        disconnectTicker();
        catalog.clearLiveInstruments();
        sessionRepository.deleteAll();
        this.kiteConnect = null;
        this.userId = null;
        this.expiresAt = null;
        this.connected = false;
        this.lastFetchedPositions = List.of();
        this.lastFetchedOpenOrders = List.of();
        this.realtimeOrderCache.clear();
    }

    public boolean verifyPostbackChecksum(String orderId, String orderTimestamp, String checksum) {
        if (properties.kite() == null || properties.kite().apiSecret() == null || properties.kite().apiSecret().isBlank()) {
            return false;
        }
        if (orderId == null || orderId.isBlank()
                || orderTimestamp == null || orderTimestamp.isBlank()
                || checksum == null || checksum.isBlank()) {
            return false;
        }
        String raw = orderId + orderTimestamp + properties.kite().apiSecret().trim();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            String expected = HexFormat.of().formatHex(digest);
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    checksum.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)
            );
        } catch (NoSuchAlgorithmException e) {
            return false;
        }
    }

    public void ingestRealtimeOrderUpdate(BrokerOrder order) {
        if (order == null || order.orderId() == null || order.orderId().isBlank()) {
            return;
        }
        Instant now = clock.instant();
        realtimeOrderCache.compute(order.orderId(), (id, existing) -> {
            if (existing != null && existing.order().status() != OrderStatus.OPEN && order.status() == OrderStatus.OPEN) {
                return existing;
            }
            return new CachedOrder(order, now);
        });
        if (order.status() != OrderStatus.OPEN) {
            List<BrokerOrder> currentOpen = this.lastFetchedOpenOrders;
            if (!currentOpen.isEmpty()) {
                this.lastFetchedOpenOrders = currentOpen.stream()
                        .filter(o -> !order.orderId().equals(o.orderId()))
                        .toList();
            }
        }
        Thread.ofVirtual().name("kite-order-sync").start(this::notifyOrderUpdateListeners);
    }

    public void addOrderUpdateListener(Runnable listener) {
        if (listener != null) {
            orderUpdateListeners.add(listener);
        }
    }

    void notifyOrderUpdateListeners() {
        for (Runnable listener : orderUpdateListeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                log.warn("Order update listener error: {}", ex.getMessage());
            }
        }
    }

    public String getUserId() {
        return userId;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Optional<BigDecimal> fetchUnderlyingSpotLtp(String underlying) {
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null || underlying == null || underlying.isBlank()) {
            return Optional.empty();
        }
        String key = underlying.trim().toUpperCase();
        String spotSymbol = TradeGridConstants.spotSymbolFor(key);
        if (spotSymbol == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        CachedSpotPrice cached = spotCache.get(key);
        if (cached != null && Duration.between(cached.fetchedAt(), now).toSeconds() < TradeGridConstants.SPOT_LTP_CACHE_SECONDS) {
            return Optional.of(cached.price());
        }
        try {
            Map<String, LTPQuote> quotes = client.getLTP(new String[]{spotSymbol});
            LTPQuote quote = quotes != null ? quotes.get(spotSymbol) : null;
            if (quote != null && quote.lastPrice > 0) {
                BigDecimal price = BigDecimal.valueOf(quote.lastPrice);
                spotCache.put(key, new CachedSpotPrice(price, now));
                return Optional.of(price);
            }
        } catch (Exception | KiteException e) {
            log.debug("Failed to fetch Kite spot LTP for {}: {}", spotSymbol, e.getMessage());
        }
        return Optional.empty();
    }

    public Map<String, IndexQuote> fetchLiveIndexQuotes(List<TradeGridConstants.IndexTickerSpec> specs) {
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null || specs == null || specs.isEmpty()) {
            return Map.of();
        }
        String[] symbols = specs.stream()
                .map(TradeGridConstants.IndexTickerSpec::spotSymbol)
                .toArray(String[]::new);
        try {
            Map<String, OHLCQuote> raw = client.getOHLC(symbols);
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            Instant now = clock.instant();
            Map<String, IndexQuote> result = new java.util.LinkedHashMap<>();
            for (TradeGridConstants.IndexTickerSpec spec : specs) {
                OHLCQuote q = raw.get(spec.spotSymbol());
                if (q != null && q.lastPrice > 0) {
                    BigDecimal ltp = BigDecimal.valueOf(q.lastPrice).setScale(2, RoundingMode.HALF_UP);
                    BigDecimal prevClose = (q.ohlc != null && q.ohlc.close > 0)
                            ? BigDecimal.valueOf(q.ohlc.close).setScale(2, RoundingMode.HALF_UP)
                            : ltp;
                    BigDecimal change = ltp.subtract(prevClose).setScale(2, RoundingMode.HALF_UP);
                    BigDecimal changePct = prevClose.compareTo(BigDecimal.ZERO) > 0
                            ? change.multiply(BigDecimal.valueOf(100)).divide(prevClose, 2, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                    result.put(spec.spotSymbol(), new IndexQuote(
                            spec.spotSymbol(),
                            spec.label(),
                            ltp,
                            change,
                            changePct,
                            now
                    ));
                }
            }
            return result;
        } catch (Exception | KiteException e) {
            log.debug("Failed to fetch Kite OHLC index quotes: {}", e.getMessage());
            return Map.of();
        }
    }

    public Map<String, OrderBookSnapshot> fetchLiveOptionQuotes(List<Instrument> instruments) {
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null || instruments == null || instruments.isEmpty()) {
            return Map.of();
        }
        Map<String, Instrument> byQuoteKey = new java.util.LinkedHashMap<>();
        for (Instrument inst : instruments) {
            if (inst != null && inst.exchange() != null && inst.tradingSymbol() != null) {
                byQuoteKey.put(inst.exchange().name() + ":" + inst.tradingSymbol(), inst);
            }
        }
        if (byQuoteKey.isEmpty()) {
            return Map.of();
        }
        String[] keys = byQuoteKey.keySet().toArray(String[]::new);
        Instant now = clock.instant();
        Map<String, OrderBookSnapshot> result = new java.util.LinkedHashMap<>();

        try {
            Map<String, Quote> quotes = client.getQuote(keys);
            if (quotes != null) {
                for (Map.Entry<String, Instrument> entry : byQuoteKey.entrySet()) {
                    Quote q = quotes.get(entry.getKey());
                    if (q != null && q.lastPrice > 0) {
                        Instrument inst = entry.getValue();
                        List<DepthLevel> bids = mapSdkDepth(q.depth != null ? q.depth.buy : null);
                        List<DepthLevel> asks = mapSdkDepth(q.depth != null ? q.depth.sell : null);
                        BigDecimal ltp = BigDecimal.valueOf(q.lastPrice).setScale(2, RoundingMode.HALF_UP);
                        result.put(inst.tradingSymbol(), new OrderBookSnapshot(
                                inst.token(), inst.tradingSymbol(), bids, asks, ltp, now
                        ));
                    }
                }
            }
        } catch (Exception | KiteException e) {
            log.debug("Failed to fetch Kite full quotes: {}", e.getMessage());
        }

        if (result.size() < byQuoteKey.size()) {
            List<String> missingKeys = byQuoteKey.entrySet().stream()
                    .filter(e -> !result.containsKey(e.getValue().tradingSymbol()))
                    .map(Map.Entry::getKey)
                    .toList();
            if (!missingKeys.isEmpty()) {
                try {
                    Map<String, LTPQuote> ltpQuotes = client.getLTP(missingKeys.toArray(String[]::new));
                    if (ltpQuotes != null) {
                        for (String key : missingKeys) {
                            LTPQuote lq = ltpQuotes.get(key);
                            if (lq != null && lq.lastPrice > 0) {
                                Instrument inst = byQuoteKey.get(key);
                                BigDecimal ltp = BigDecimal.valueOf(lq.lastPrice).setScale(2, RoundingMode.HALF_UP);
                                result.put(inst.tradingSymbol(), new OrderBookSnapshot(
                                        inst.token(), inst.tradingSymbol(), List.of(), List.of(), ltp, now
                                ));
                            }
                        }
                    }
                } catch (Exception | KiteException e) {
                    log.debug("Failed to fetch Kite LTP quotes: {}", e.getMessage());
                }
            }
        }
        return result;
    }

    private static List<DepthLevel> mapSdkDepth(List<Depth> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        int limit = Math.min(TradeGridConstants.MAX_DEPTH_LEVELS, entries.size());
        List<DepthLevel> levels = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Depth d = entries.get(i);
            if (d == null) {
                continue;
            }
            BigDecimal price = BigDecimal.valueOf(d.getPrice()).setScale(2, RoundingMode.HALF_UP);
            levels.add(new DepthLevel(price, d.getQuantity(), d.getOrders()));
        }
        return List.copyOf(levels);
    }

    @Override
    public ExecutionMode getMode() {
        return ExecutionMode.LIVE;
    }

    @Override
    public boolean isConnected() {
        return connected && (expiresAt == null || clock.instant().isBefore(expiresAt));
    }

    @Override
    public List<BrokerPosition> fetchOpenPositions() {
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null) {
            return List.of();
        }
        try {
            Map<String, List<Position>> positionsMap = client.getPositions();
            List<Position> netPositions = positionsMap != null ? positionsMap.get("net") : List.of();
            if (netPositions == null) {
                return List.of();
            }

            List<BrokerPosition> managed = new ArrayList<>();
            for (Position p : netPositions) {
                long token = parseToken(p.instrumentToken);
                Instrument inst = resolveInstrument(p.tradingSymbol, p.exchange, token);
                if (inst == null) {
                    continue;
                }
                BigDecimal avgPrice = BigDecimal.valueOf(p.averagePrice);
                BigDecimal realised = resolveRealisedPnl(p);
                BigDecimal buyPrice = p.buyPrice != null ? BigDecimal.valueOf(p.buyPrice) : BigDecimal.ZERO;
                BigDecimal sellPrice = p.sellPrice != null ? BigDecimal.valueOf(p.sellPrice) : BigDecimal.ZERO;

                BrokerPosition bp = new BrokerPosition(
                        p.tradingSymbol,
                        p.exchange,
                        p.product,
                        token,
                        p.netQuantity,
                        avgPrice,
                        realised,
                        p.buyQuantity,
                        p.sellQuantity,
                        buyPrice,
                        sellPrice,
                        inst
                );
                if (scopeFilter.isManagedPosition(bp)) {
                    tokenToSymbol.put(token, p.tradingSymbol);
                    managed.add(bp);
                }
            }
            List<BrokerPosition> snapshot = List.copyOf(managed);
            this.lastFetchedPositions = snapshot;
            return snapshot;
        } catch (KiteException e) {
            log.warn("Kite getPositions error {}: {}", e.code, e.message);
            return lastFetchedPositions;
        } catch (Exception e) {
            log.error("Failed to fetch Kite positions", e);
            return lastFetchedPositions;
        }
    }

    @Override
    public List<BrokerOrder> fetchOpenOrders() {
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null) {
            return List.of();
        }
        try {
            List<Order> allOrders = client.getOrders();
            if (allOrders == null) {
                return List.of();
            }
            Map<String, BrokerOrder> previousById = new java.util.HashMap<>();
            for (BrokerOrder prev : this.lastFetchedOpenOrders) {
                previousById.put(prev.orderId(), prev);
            }
            List<BrokerOrder> open = new ArrayList<>();
            for (Order o : allOrders) {
                if (!isWorkingKiteOrderStatus(o.status)) {
                    continue;
                }
                CachedOrder cached = o.orderId != null ? realtimeOrderCache.get(o.orderId) : null;
                if (cached != null && cached.order().status() != OrderStatus.OPEN) {
                    continue;
                }
                if ((!"NFO".equals(o.exchange) && !"BFO".equals(o.exchange))
                        || (!"NRML".equals(o.product) && !"MIS".equals(o.product))) {
                    continue;
                }
                if (catalog.findBySymbol(o.tradingSymbol).isEmpty()) {
                    resolveInstrument(o.tradingSymbol, o.exchange, 0L);
                }
                BigDecimal parsedPrice = parseBigDecimal(o.price);
                if (parsedPrice.compareTo(BigDecimal.ZERO) <= 0) {
                    BrokerOrder prev = previousById.get(o.orderId);
                    if (prev != null && prev.price() != null && prev.price().compareTo(BigDecimal.ZERO) > 0) {
                        parsedPrice = prev.price();
                    }
                }
                open.add(new BrokerOrder(
                        o.orderId,
                        o.tradingSymbol,
                        Exchange.valueOf(o.exchange),
                        ProductType.valueOf(o.product),
                        OrderSide.valueOf(o.transactionType),
                        OrderType.LIMIT,
                        parsedPrice,
                        parseInt(o.quantity),
                        parseInt(o.filledQuantity),
                        OrderStatus.OPEN,
                        o.statusMessage,
                        o.orderTimestamp != null ? o.orderTimestamp.toInstant() : clock.instant()
                ));
            }
            List<BrokerOrder> snapshot = List.copyOf(open);
            this.lastFetchedOpenOrders = snapshot;
            return snapshot;
        } catch (KiteException e) {
            log.warn("Kite getOrders error {}: {}", e.code, e.message);
            return lastFetchedOpenOrders;
        } catch (Exception e) {
            log.error("Failed to fetch Kite orders", e);
            return lastFetchedOpenOrders;
        }
    }

    @Override
    public Optional<BrokerOrder> fetchOrder(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return Optional.empty();
        }
        CachedOrder cached = realtimeOrderCache.get(orderId);
        if (cached != null) {
            if (cached.order().status() != OrderStatus.OPEN) {
                return Optional.of(cached.order());
            }
            if (Duration.between(cached.updatedAt(), clock.instant()).toMillis() < 500L) {
                return Optional.of(cached.order());
            }
        }
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null) {
            return Optional.empty();
        }
        try {
            List<Order> history = client.getOrderHistory(orderId);
            if (history == null || history.isEmpty()) {
                return Optional.empty();
            }
            Order o = history.get(history.size() - 1);
            OrderStatus mappedStatus = switch (o.status != null ? o.status.toUpperCase() : "") {
                case "COMPLETE" -> OrderStatus.COMPLETE;
                case "CANCELLED" -> OrderStatus.CANCELLED;
                case "REJECTED" -> OrderStatus.REJECTED;
                default -> OrderStatus.OPEN;
            };
            BrokerOrder resolved = new BrokerOrder(
                    o.orderId,
                    o.tradingSymbol,
                    Exchange.valueOf(o.exchange),
                    ProductType.valueOf(o.product),
                    OrderSide.valueOf(o.transactionType),
                    OrderType.LIMIT,
                    parseBigDecimal(o.price),
                    parseInt(o.quantity),
                    parseInt(o.filledQuantity),
                    mappedStatus,
                    o.statusMessage,
                    o.orderTimestamp != null ? o.orderTimestamp.toInstant() : clock.instant()
            );
            realtimeOrderCache.put(orderId, new CachedOrder(resolved, clock.instant()));
            return Optional.of(resolved);
        } catch (KiteException e) {
            log.warn("Kite getOrderHistory error {}: {}", e.code, e.message);
            return cached != null ? Optional.of(cached.order()) : Optional.empty();
        } catch (Exception e) {
            log.error("Failed to fetch Kite order {}", orderId, e);
            return cached != null ? Optional.of(cached.order()) : Optional.empty();
        }
    }

    @Override
    public void subscribeDepth(Set<Long> instrumentTokens) {
        if (instrumentTokens == null || instrumentTokens.isEmpty()) {
            return;
        }
        ArrayList<Long> newlyAdded = new ArrayList<>();
        for (Long token : instrumentTokens) {
            if (token != null && subscribedTokens.add(token)) {
                newlyAdded.add(token);
            }
        }
        if (newlyAdded.isEmpty()) {
            return;
        }
        KiteTicker ticker = this.kiteTicker;
        if (ticker != null && ticker.isConnectionOpen()) {
            ticker.subscribe(newlyAdded);
            ticker.setMode(newlyAdded, KiteTicker.modeFull);
        }
    }

    @Override
    public void addDepthListener(Consumer<OrderBookSnapshot> listener) {
        depthListeners.add(listener);
    }

    @Override
    public String placeOrder(OrderRequest request) {
        KiteConnect client = requireClient();
        OrderParams params = new OrderParams();
        params.exchange = request.exchange().name();
        params.tradingsymbol = request.tradingSymbol();
        params.transactionType = request.side().name();
        params.quantity = request.quantity();
        params.price = request.price().doubleValue();
        params.product = request.product().name();
        params.orderType = Constants.ORDER_TYPE_LIMIT;
        params.validity = Constants.VALIDITY_DAY;
        params.tag = request.tag();

        try {
            OrderResponse response = client.placeOrder(params, Constants.VARIETY_REGULAR);
            return response.orderId;
        } catch (KiteException e) {
            throw new IllegalStateException("Kite placeOrder rejected: " + e.message, e);
        } catch (IOException e) {
            throw new IllegalStateException("Kite placeOrder IO error: " + e.getMessage(), e);
        }
    }

    @Override
    public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {
        KiteConnect client = requireClient();
        OrderParams params = new OrderParams();
        params.orderType = Constants.ORDER_TYPE_LIMIT;
        params.validity = Constants.VALIDITY_DAY;
        params.price = newPrice.doubleValue();
        params.quantity = newQuantity;

        try {
            client.modifyOrder(orderId, params, Constants.VARIETY_REGULAR);
            log.info("Kite modified order {} to price={} qty={}", orderId, newPrice, newQuantity);
            realtimeOrderCache.computeIfPresent(orderId, (id, existing) ->
                    existing.order().status() == OrderStatus.OPEN ? null : existing);
        } catch (KiteException e) {
            throw new IllegalStateException("Kite modifyOrder rejected: " + e.message, e);
        } catch (IOException e) {
            throw new IllegalStateException("Kite modifyOrder IO error: " + e.getMessage(), e);
        }
    }

    @Override
    public void cancelOrder(String orderId) {
        KiteConnect client = requireClient();
        try {
            client.cancelOrder(orderId, Constants.VARIETY_REGULAR);
            realtimeOrderCache.computeIfPresent(orderId, (id, existing) ->
                    existing.order().status() == OrderStatus.OPEN ? null : existing);
        } catch (KiteException e) {
            throw new IllegalStateException("Kite cancelOrder rejected: " + e.message, e);
        } catch (IOException e) {
            throw new IllegalStateException("Kite cancelOrder IO error: " + e.getMessage(), e);
        }
    }

    @Override
    public Collection<Instrument> getInstrumentMaster() {
        return catalog.all();
    }

    @Override
    public Optional<Instrument> findInstrument(String tradingSymbol) {
        return catalog.findBySymbol(tradingSymbol);
    }

    @PreDestroy
    public void shutdown() {
        disconnectTicker();
    }

    private void configureSessionExpiryHook(KiteConnect client) {
        client.setSessionExpiryHook(() -> handleSessionExpired(
                client,
                "Kite Connect session expired; disconnected live ticker and cleared persisted session"
        ));
    }

    @Scheduled(fixedDelayString = "${tradegrid.kite.session-expiry-check-ms:60000}")
    public void disconnectExpiredSessionIfNeeded() {
        try {
            Instant expiry = this.expiresAt;
            if (expiry != null && !clock.instant().isBefore(expiry) && (this.connected || this.kiteTicker != null)) {
                handleSessionExpired(
                        this.kiteConnect,
                        "Kite Connect daily session expired at " + expiry + "; disconnected live ticker cleanly"
                );
            }
        } catch (RuntimeException e) {
            log.debug("Error during Kite session expiry check: {}", e.getMessage());
        }
    }

    synchronized void handleSessionExpired(KiteConnect expectedClient, String reason) {
        if (expectedClient != null && this.kiteConnect != null && this.kiteConnect != expectedClient) {
            return;
        }
        disconnectTicker();
        try {
            sessionRepository.deleteAll();
        } catch (RuntimeException e) {
            log.debug("Failed to clear persisted Kite session on expiry: {}", e.getMessage());
        }
        this.connected = false;
        this.kiteConnect = null;
        this.userId = null;
        this.expiresAt = null;
        this.lastFetchedPositions = List.of();
        this.lastFetchedOpenOrders = List.of();
        this.realtimeOrderCache.clear();
        log.warn(reason);
        logAudit(AuditSeverity.WARN, "BROKER_AUTH", reason);
    }

    private void logAudit(AuditSeverity severity, String category, String message) {
        if (auditService == null) {
            return;
        }
        try {
            auditService.log(severity, category, message);
        } catch (RuntimeException e) {
            log.debug("Failed to write Kite audit event: {}", e.getMessage());
        }
    }

    private String resolveProfileUserId(KiteConnect client) throws IOException, KiteException {
        Profile profile = client.getProfile();
        return profile.userShortname != null && !profile.userShortname.isBlank()
                ? profile.userShortname
                : profile.userName;
    }

    private Instant endOfCurrentIstDay() {
        return LocalDate.now(clock.withZone(IST))
                .atTime(23, 59, 59)
                .atZone(IST)
                .toInstant();
    }

    private String encryptionSeed() {
        String custom = properties.kite().tokenEncryptionSecret();
        if (custom != null && !custom.isBlank()) {
            return custom.trim();
        }
        return properties.kite().apiSecret().trim() + ":tradegrid-kite-session";
    }

    private void loadIndexOptionInstruments(KiteConnect client) {
        for (String exchange : List.of("NFO", "BFO")) {
            try {
                List<com.zerodhatech.models.Instrument> raw = client.getInstruments(exchange);
                if (raw == null) {
                    continue;
                }
                int registered = 0;
                for (com.zerodhatech.models.Instrument ki : raw) {
                    if (scopeFilter.isManagedInstrument(
                            ki.getExchange(),
                            "NRML",
                            ki.getName(),
                            ki.getInstrument_type()
                    )) {
                        Instrument domainInst = KiteTickMapper.toDomainInstrument(ki);
                        if (domainInst != null) {
                            TradeGridConstants.IndexDerivativeSpec spec = TradeGridConstants.specFor(domainInst.underlying());
                            if (spec != null && spec.exchange() != domainInst.exchange()) {
                                continue;
                            }
                            catalog.registerLive(domainInst);
                            tokenToSymbol.put(domainInst.token(), domainInst.tradingSymbol());
                            registered++;
                        }
                    }
                }
                log.info("Loaded {} {} index option instruments from Kite", registered, exchange);
            } catch (Exception | KiteException e) {
                log.warn("Could not load {} instrument master from Kite: {}", exchange, e.getMessage());
            }
        }
    }

    private void connectTicker(KiteConnect client) {
        disconnectTicker();
        if (client == null
                || client.getAccessToken() == null || client.getAccessToken().isBlank()
                || client.getApiKey() == null || client.getApiKey().isBlank()) {
            log.warn("Skipping KiteTicker connect: missing API key or access token");
            return;
        }

        KiteTicker ticker = new KiteTicker(client.getAccessToken(), client.getApiKey());
        ticker.setTryReconnection(true);
        try {
            ticker.setMaximumRetries(10);
            ticker.setMaximumRetryInterval(30);
        } catch (KiteException e) {
            log.warn("Failed to configure KiteTicker reconnection settings: {}", e.message);
        }

        AtomicBoolean authFailureHandled = new AtomicBoolean(false);

        ticker.setOnConnectedListener(() -> {
            log.info("KiteTicker connected");
            if (!subscribedTokens.isEmpty()) {
                ArrayList<Long> tokens = new ArrayList<>(subscribedTokens);
                ticker.subscribe(tokens);
                ticker.setMode(tokens, KiteTicker.modeFull);
            }
        });

        ticker.setOnDisconnectedListener(() -> log.warn("KiteTicker disconnected"));

        ticker.setOnErrorListener(new com.zerodhatech.ticker.OnError() {
            @Override
            public void onError(Exception exception) {
                try {
                    handleTickerException(ticker, client, exception, authFailureHandled);
                } catch (Exception e) {
                    log.warn("Unexpected error handling KiteTicker exception: {}", e.getMessage());
                }
            }

            @Override
            public void onError(KiteException kiteException) {
                log.warn("KiteTicker KiteException: {}", kiteException != null ? kiteException.message : "unknown");
            }

            @Override
            public void onError(String error) {
                log.warn("KiteTicker error: {}", error != null ? error : "unknown");
            }
        });

        ticker.setOnTickerArrivalListener((ArrayList<Tick> ticks) -> {
            if (ticks == null || ticks.isEmpty()) {
                return;
            }
            Instant now = clock.instant();
            for (Tick tick : ticks) {
                OrderBookSnapshot snapshot = KiteTickMapper.toOrderBookSnapshot(tick, tokenToSymbol, now);
                for (Consumer<OrderBookSnapshot> listener : depthListeners) {
                    listener.accept(snapshot);
                }
            }
        });

        ticker.setOnOrderUpdateListener(order -> {
            if (order != null) {
                log.info("Kite order update: {} {} status={}", order.orderId, order.tradingSymbol, order.status);
                BrokerOrder mapped = mapSdkOrder(order);
                if (mapped != null) {
                    ingestRealtimeOrderUpdate(mapped);
                } else {
                    Thread.ofVirtual().name("kite-order-sync").start(this::notifyOrderUpdateListeners);
                }
            }
        });

        this.kiteTicker = ticker;
        try {
            ticker.connect();
        } catch (Exception e) {
            log.warn("KiteTicker initial connect failed: {}", e.getMessage());
            disconnectTickerIfCurrent(ticker);
        }
    }

    void handleTickerException(
            KiteTicker ticker,
            KiteConnect client,
            Exception exception,
            AtomicBoolean authFailureHandled
    ) {
        Optional<Integer> authStatus = extractAuthRejectionStatusCode(exception);
        if (authStatus.isEmpty()) {
            log.warn("KiteTicker exception: {}", exception != null ? exception.getMessage() : "unknown");
            return;
        }

        // Disable reconnection and tear down this ticker synchronously before KiteTicker schedules retries
        disconnectTickerIfCurrent(ticker);
        if (authFailureHandled != null && !authFailureHandled.compareAndSet(false, true)) {
            return;
        }

        int statusCode = authStatus.get();
        log.warn("KiteTicker WebSocket handshake rejected with HTTP {}; stopped ticker reconnection attempts", statusCode);
        Thread.ofVirtual().name("kite-ticker-auth-check")
                .start(() -> verifySessionAfterTickerAuthRejection(client, statusCode));
    }

    void verifySessionAfterTickerAuthRejection(KiteConnect client, int statusCode) {
        if (client == null || this.kiteConnect != client) {
            return;
        }
        Instant expiry = this.expiresAt;
        if (expiry != null && !clock.instant().isBefore(expiry)) {
            handleSessionExpired(
                    client,
                    "Kite WebSocket rejected (HTTP " + statusCode + ") after session expiry; please re-authenticate Kite Connect"
            );
            return;
        }
        try {
            client.getProfile();
            String msg = "Kite live ticker disconnected (HTTP " + statusCode
                    + ") while REST session remains valid; reconnects paused (check active Kite WebSocket connections or re-authenticate)";
            log.warn(msg);
            logAudit(AuditSeverity.WARN, "BROKER_AUTH", msg);
        } catch (TokenException e) {
            handleSessionExpired(
                    client,
                    "Kite access token invalidated (WebSocket HTTP " + statusCode
                            + "); disconnected live ticker and cleared session — please re-authenticate"
            );
        } catch (KiteException e) {
            if (e.code == 401 || e.code == 403) {
                handleSessionExpired(
                        client,
                        "Kite access token invalidated (WebSocket HTTP " + statusCode
                                + "); disconnected live ticker and cleared session — please re-authenticate"
                );
            } else {
                log.warn("KiteTicker received HTTP {} and profile verification failed transiently ({}); ticker reconnects remain stopped",
                        statusCode, e.message);
                logAudit(AuditSeverity.WARN, "BROKER_AUTH",
                        "Kite live ticker stopped after HTTP " + statusCode + " handshake error");
            }
        } catch (Exception e) {
            log.warn("KiteTicker received HTTP {} and profile verification failed transiently ({}); ticker reconnects remain stopped",
                    statusCode, e.getMessage());
            logAudit(AuditSeverity.WARN, "BROKER_AUTH",
                    "Kite live ticker stopped after HTTP " + statusCode + " handshake error");
        }
    }

    static Optional<Integer> extractAuthRejectionStatusCode(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof OpeningHandshakeException ohe) {
                StatusLine statusLine = ohe.getStatusLine();
                if (statusLine != null) {
                    int code = statusLine.getStatusCode();
                    if (code == 401 || code == 403) {
                        return Optional.of(code);
                    }
                }
                String msg = ohe.getMessage();
                if (msg != null) {
                    if (msg.contains("403 Forbidden")) {
                        return Optional.of(403);
                    }
                    if (msg.contains("401 Unauthorized")) {
                        return Optional.of(401);
                    }
                }
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return Optional.empty();
    }

    private synchronized void disconnectTicker() {
        KiteTicker existing = this.kiteTicker;
        this.kiteTicker = null;
        stopTickerSafely(existing);
    }

    private synchronized void disconnectTickerIfCurrent(KiteTicker target) {
        if (target != null && this.kiteTicker == target) {
            this.kiteTicker = null;
        }
        stopTickerSafely(target);
    }

    private void stopTickerSafely(KiteTicker target) {
        if (target == null) {
            return;
        }
        try {
            target.setTryReconnection(false);
        } catch (Exception e) {
            log.debug("Error disabling KiteTicker reconnection: {}", e.getMessage());
        }
        try {
            target.setOnConnectedListener(null);
        } catch (Exception e) {
            log.debug("Error clearing KiteTicker connected listener: {}", e.getMessage());
        }
        try {
            target.setOnDisconnectedListener(null);
        } catch (Exception e) {
            log.debug("Error clearing KiteTicker disconnected listener: {}", e.getMessage());
        }
        try {
            target.setOnErrorListener(null);
        } catch (Exception e) {
            log.debug("Error clearing KiteTicker error listener: {}", e.getMessage());
        }
        try {
            target.setOnTickerArrivalListener(null);
        } catch (Exception e) {
            log.debug("Error clearing KiteTicker arrival listener: {}", e.getMessage());
        }
        try {
            target.setOnOrderUpdateListener(null);
        } catch (Exception e) {
            log.debug("Error clearing KiteTicker order update listener: {}", e.getMessage());
        }
        try {
            target.disconnect();
        } catch (Exception e) {
            log.debug("Error disconnecting KiteTicker: {}", e.getMessage());
        }
    }

    private KiteConnect requireClient() {
        KiteConnect client = this.kiteConnect;
        if (!isConnected() || client == null) {
            throw new IllegalStateException("Kite Connect is not authenticated or session expired");
        }
        return client;
    }

    private Instrument resolveInstrument(String symbol, String exchangeStr, long token) {
        return catalog.resolveOrRegisterFallback(symbol, exchangeStr, token).orElse(null);
    }

    private static long parseToken(String tokenStr) {
        try {
            return tokenStr != null && !tokenStr.isBlank() ? Long.parseLong(tokenStr.trim()) : 0L;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static BigDecimal parseBigDecimal(String val) {
        try {
            return val != null && !val.isBlank() ? new BigDecimal(val.trim()) : BigDecimal.ZERO;
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    static BigDecimal resolveRealisedPnl(Position p) {
        if (p == null) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        if (p.realised != null && Math.abs(p.realised) > 1e-6) {
            return BigDecimal.valueOf(p.realised).setScale(2, RoundingMode.HALF_UP);
        }
        if (p.netQuantity == 0) {
            if (p.pnl != null && Math.abs(p.pnl) > 1e-6) {
                return BigDecimal.valueOf(p.pnl).setScale(2, RoundingMode.HALF_UP);
            }
            if (p.sellValue != null && p.buyValue != null && (p.buyQuantity > 0 || p.sellQuantity > 0)) {
                return BigDecimal.valueOf(p.sellValue - p.buyValue).setScale(2, RoundingMode.HALF_UP);
            }
            if (p.buyQuantity > 0 && p.sellQuantity > 0 && p.buyPrice != null && p.sellPrice != null) {
                int closedQty = Math.min(p.buyQuantity, p.sellQuantity);
                return BigDecimal.valueOf(p.sellPrice - p.buyPrice)
                        .multiply(BigDecimal.valueOf(closedQty))
                        .setScale(2, RoundingMode.HALF_UP);
            }
        } else if (p.buyQuantity > 0 && p.sellQuantity > 0 && p.buyPrice != null && p.sellPrice != null) {
            int closedQty = Math.min(p.buyQuantity, p.sellQuantity);
            return BigDecimal.valueOf(p.sellPrice - p.buyPrice)
                    .multiply(BigDecimal.valueOf(closedQty))
                    .setScale(2, RoundingMode.HALF_UP);
        }
        return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }

    private BrokerOrder mapSdkOrder(Order o) {
        if (o == null || o.orderId == null || o.orderId.isBlank()) {
            return null;
        }
        if ((!"NFO".equals(o.exchange) && !"BFO".equals(o.exchange))
                || (!"NRML".equals(o.product) && !"MIS".equals(o.product))
                || (!"BUY".equals(o.transactionType) && !"SELL".equals(o.transactionType))) {
            return null;
        }
        OrderStatus mappedStatus = switch (o.status != null ? o.status.trim().toUpperCase(Locale.ROOT) : "") {
            case "COMPLETE" -> OrderStatus.COMPLETE;
            case "CANCELLED" -> OrderStatus.CANCELLED;
            case "REJECTED" -> OrderStatus.REJECTED;
            default -> OrderStatus.OPEN;
        };
        BigDecimal price = parseBigDecimal(o.price);
        if (price.compareTo(BigDecimal.ZERO) <= 0) {
            price = parseBigDecimal(o.averagePrice);
        }
        return new BrokerOrder(
                o.orderId,
                o.tradingSymbol,
                Exchange.valueOf(o.exchange),
                ProductType.valueOf(o.product),
                OrderSide.valueOf(o.transactionType),
                OrderType.LIMIT,
                price,
                parseInt(o.quantity),
                parseInt(o.filledQuantity),
                mappedStatus,
                o.statusMessage,
                o.orderTimestamp != null ? o.orderTimestamp.toInstant() : clock.instant()
        );
    }

    private static boolean isWorkingKiteOrderStatus(String status) {
        if (status == null) {
            return false;
        }
        return switch (status.trim().toUpperCase()) {
            case "OPEN", "TRIGGER PENDING", "OPEN PENDING", "VALIDATION PENDING",
                 "PUT ORDER REQ RECEIVED", "MODIFY PENDING", "MODIFY VALIDATION PENDING", "UPDATE" -> true;
            default -> false;
        };
    }

    private static int parseInt(String val) {
        try {
            return val != null && !val.isBlank() ? Integer.parseInt(val.trim()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
