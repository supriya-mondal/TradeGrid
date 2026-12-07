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
import java.util.Map;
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
