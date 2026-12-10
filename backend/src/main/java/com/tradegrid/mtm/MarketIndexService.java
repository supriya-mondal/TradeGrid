package com.tradegrid.mtm;

import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.config.MarketHours;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.FeedSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

@Service
public class MarketIndexService {

    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final BrokerRouter brokerRouter;
    private final Clock clock;
    private final Map<String, BigDecimal> paperPrices = new ConcurrentHashMap<>();
    private final Map<String, BigDecimal> pinnedPaperPrices = new ConcurrentHashMap<>();
    private final List<Consumer<List<IndexQuote>>> listeners = new CopyOnWriteArrayList<>();
    private volatile List<IndexQuote> latestQuotes = List.of();
    private volatile boolean closedHoursLiveFetched = false;

    public MarketIndexService(KiteBrokerAdapter kiteBrokerAdapter, Clock clock) {
        this(kiteBrokerAdapter, null, clock);
    }

    @Autowired
    public MarketIndexService(KiteBrokerAdapter kiteBrokerAdapter, BrokerRouter brokerRouter, Clock clock) {
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.brokerRouter = brokerRouter;
        this.clock = clock;
        for (TradeGridConstants.IndexTickerSpec spec : TradeGridConstants.INDEX_TICKERS) {
            paperPrices.put(spec.spotSymbol(), spec.basePrice());
        }
        refreshQuotes();
    }

    public void addListener(Consumer<List<IndexQuote>> listener) {
        listeners.add(listener);
    }

    public List<IndexQuote> getQuotes() {
        return latestQuotes;
    }

    public static String resolveSpotSymbol(String underlyingOrSymbol) {
        if (underlyingOrSymbol == null || underlyingOrSymbol.isBlank()) {
            return null;
        }
        return switch (underlyingOrSymbol.trim().toUpperCase(Locale.ROOT)) {
            case "NIFTY", "NIFTY 50", "NSE:NIFTY 50" -> "NSE:NIFTY 50";
            case "SENSEX", "BSE:SENSEX" -> "BSE:SENSEX";
            case "BANKNIFTY", "NIFTY BANK", "NSE:NIFTY BANK" -> "NSE:NIFTY BANK";
            case "INDIA VIX", "VIX", "NSE:INDIA VIX" -> "NSE:INDIA VIX";
            default -> null;
        };
    }

    public static String normalizeUnderlyingName(String underlyingOrSymbol) {
        String spot = resolveSpotSymbol(underlyingOrSymbol);
        if (spot == null) {
            return null;
        }
        return switch (spot) {
            case "NSE:NIFTY 50" -> "NIFTY";
            case "BSE:SENSEX" -> "SENSEX";
            case "NSE:NIFTY BANK" -> "BANKNIFTY";
            case "NSE:INDIA VIX" -> "INDIA VIX";
            default -> null;
        };
    }

    public Optional<IndexQuote> getQuoteForUnderlying(String underlying) {
        String spotSymbol = resolveSpotSymbol(underlying);
        if (spotSymbol == null) {
            return Optional.empty();
        }
        return latestQuotes.stream()
                .filter(q -> spotSymbol.equals(q.symbol()))
                .findFirst();
    }

    public IndexQuote setPaperIndexPrice(String underlying, BigDecimal price, boolean pin) {
        String spotSymbol = resolveSpotSymbol(underlying);
        if (spotSymbol == null) {
            throw new IllegalArgumentException("Unsupported underlying: " + underlying);
        }
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Index price must be > 0");
        }
        BigDecimal scaled = price.setScale(2, RoundingMode.HALF_UP);
        paperPrices.put(spotSymbol, scaled);
        if (pin) {
            pinnedPaperPrices.put(spotSymbol, scaled);
        } else {
            pinnedPaperPrices.remove(spotSymbol);
        }
        Instant now = clock.instant();
        List<IndexQuote> updated = new ArrayList<>(TradeGridConstants.INDEX_TICKERS.size());
        IndexQuote targetQuote = null;
        for (TradeGridConstants.IndexTickerSpec spec : TradeGridConstants.INDEX_TICKERS) {
            if (spotSymbol.equals(spec.spotSymbol())) {
                BigDecimal change = scaled.subtract(spec.basePrice()).setScale(2, RoundingMode.HALF_UP);
                BigDecimal changePct = spec.basePrice().compareTo(BigDecimal.ZERO) > 0
                        ? change.multiply(BigDecimal.valueOf(100)).divide(spec.basePrice(), 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                targetQuote = new IndexQuote(spec.spotSymbol(), spec.label(), scaled, change, changePct, now);
                updated.add(targetQuote);
            } else {
                Optional<IndexQuote> existing = latestQuotes.stream()
                        .filter(q -> spec.spotSymbol().equals(q.symbol()))
                        .findFirst();
                if (existing.isPresent()) {
                    updated.add(existing.get());
                } else {
                    BigDecimal cur = paperPrices.getOrDefault(spec.spotSymbol(), spec.basePrice()).setScale(2, RoundingMode.HALF_UP);
                    BigDecimal chg = cur.subtract(spec.basePrice()).setScale(2, RoundingMode.HALF_UP);
                    BigDecimal chgPct = spec.basePrice().compareTo(BigDecimal.ZERO) > 0
                            ? chg.multiply(BigDecimal.valueOf(100)).divide(spec.basePrice(), 2, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                    updated.add(new IndexQuote(spec.spotSymbol(), spec.label(), cur, chg, chgPct, now));
                }
            }
        }
        List<IndexQuote> snapshot = List.copyOf(updated);
        this.latestQuotes = snapshot;
        for (Consumer<List<IndexQuote>> listener : listeners) {
            listener.accept(snapshot);
        }
        return targetQuote;
    }

    public void refreshOnce() {
        this.closedHoursLiveFetched = false;
        refreshAndBroadcast();
    }

    @Scheduled(fixedDelayString = "${tradegrid.mtm.index-ticker-refresh-ms:1000}")
    public void refreshAndBroadcast() {
        boolean liveFeed = brokerRouter != null && brokerRouter.getFeedSource() == FeedSource.LIVE_FEED;
        boolean marketOpen = MarketHours.isMarketOpen(clock.instant());
        if (liveFeed && !marketOpen) {
            if (closedHoursLiveFetched) {
                return;
            }
            if (!kiteBrokerAdapter.isConnected() && !latestQuotes.isEmpty()) {
                return;
            }
        }
        List<IndexQuote> previous = this.latestQuotes;
        List<IndexQuote> next = refreshQuotes();
        if (quotesChanged(previous, next)) {
            for (Consumer<List<IndexQuote>> listener : listeners) {
                listener.accept(next);
            }
        }
    }

    private static boolean quotesChanged(List<IndexQuote> prev, List<IndexQuote> next) {
        if (prev == null || prev.size() != next.size()) {
            return true;
        }
        for (int i = 0; i < prev.size(); i++) {
            IndexQuote a = prev.get(i);
            IndexQuote b = next.get(i);
            if (!a.symbol().equals(b.symbol())
                    || a.lastPrice().compareTo(b.lastPrice()) != 0
                    || a.change().compareTo(b.change()) != 0
                    || a.changePct().compareTo(b.changePct()) != 0) {
                return true;
            }
        }
        return false;
    }

    private List<IndexQuote> refreshQuotes() {
        Instant now = clock.instant();
        boolean liveFeed = brokerRouter != null && brokerRouter.getFeedSource() == FeedSource.LIVE_FEED;
        boolean marketOpen = MarketHours.isMarketOpen(now);
        boolean shouldFetchLive = liveFeed && kiteBrokerAdapter.isConnected() && (marketOpen || !closedHoursLiveFetched);
        Map<String, IndexQuote> live = shouldFetchLive
                ? kiteBrokerAdapter.fetchLiveIndexQuotes(TradeGridConstants.INDEX_TICKERS)
                : Map.of();
        if (liveFeed && !marketOpen && kiteBrokerAdapter.isConnected() && !live.isEmpty()) {
            closedHoursLiveFetched = true;
        } else if (!liveFeed || marketOpen) {
            closedHoursLiveFetched = false;
        }

        List<IndexQuote> quotes = new ArrayList<>(TradeGridConstants.INDEX_TICKERS.size());
        for (TradeGridConstants.IndexTickerSpec spec : TradeGridConstants.INDEX_TICKERS) {
            IndexQuote liveQuote = live.get(spec.spotSymbol());
            if (liveQuote != null) {
                paperPrices.put(spec.spotSymbol(), liveQuote.lastPrice());
                quotes.add(liveQuote);
                continue;
            }
            BigDecimal current = paperPrices.getOrDefault(spec.spotSymbol(), spec.basePrice());
            BigDecimal nextPrice;
            if (liveFeed) {
                nextPrice = current.setScale(2, RoundingMode.HALF_UP);
            } else if (pinnedPaperPrices.containsKey(spec.spotSymbol())) {
                nextPrice = pinnedPaperPrices.get(spec.spotSymbol()).setScale(2, RoundingMode.HALF_UP);
            } else {
                double pctMove = (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.0008;
                BigDecimal delta = current.multiply(BigDecimal.valueOf(pctMove));
                nextPrice = current.add(delta).setScale(2, RoundingMode.HALF_UP);
                if (nextPrice.compareTo(BigDecimal.ONE) < 0) {
                    nextPrice = spec.basePrice();
                }
                paperPrices.put(spec.spotSymbol(), nextPrice);
            }

            BigDecimal change = nextPrice.subtract(spec.basePrice()).setScale(2, RoundingMode.HALF_UP);
            BigDecimal changePct = spec.basePrice().compareTo(BigDecimal.ZERO) > 0
                    ? change.multiply(BigDecimal.valueOf(100)).divide(spec.basePrice(), 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

            quotes.add(new IndexQuote(
                    spec.spotSymbol(),
                    spec.label(),
                    nextPrice,
                    change,
                    changePct,
                    now
            ));
        }
        List<IndexQuote> snapshot = List.copyOf(quotes);
        this.latestQuotes = snapshot;
        return snapshot;
    }
}
