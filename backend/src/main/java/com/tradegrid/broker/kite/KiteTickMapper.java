package com.tradegrid.broker.kite;

import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderBookSnapshot;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.Tick;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Maps official javakiteconnect SDK models into TradeGrid immutable domain records.
 */
public final class KiteTickMapper {

    private static final int MAX_DEPTH_LEVELS = TradeGridConstants.MAX_DEPTH_LEVELS;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private KiteTickMapper() {
    }

    public static OrderBookSnapshot toOrderBookSnapshot(
            Tick tick,
            Map<Long, String> tokenToSymbol,
            Instant receivedAt
    ) {
        long token = tick.getInstrumentToken();
        BigDecimal ltp = BigDecimal.valueOf(tick.getLastTradedPrice()).setScale(2, RoundingMode.HALF_UP);
        Map<String, ArrayList<Depth>> depthMap = tick.getMarketDepth();

        List<DepthLevel> bids = mapDepthSide(depthMap != null ? depthMap.get("buy") : null);
        List<DepthLevel> asks = mapDepthSide(depthMap != null ? depthMap.get("sell") : null);

        String symbol = tokenToSymbol.getOrDefault(token, "TOKEN-" + token);
        return new OrderBookSnapshot(token, symbol, bids, asks, ltp, receivedAt);
    }

    private static List<DepthLevel> mapDepthSide(List<Depth> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        int limit = Math.min(MAX_DEPTH_LEVELS, entries.size());
        List<DepthLevel> result = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Depth d = entries.get(i);
            if (d == null) {
                continue;
            }
            BigDecimal price = BigDecimal.valueOf(d.getPrice()).setScale(2, RoundingMode.HALF_UP);
            result.add(new DepthLevel(price, d.getQuantity(), d.getOrders()));
        }
        return List.copyOf(result);
    }

    public static Instrument toDomainInstrument(com.zerodhatech.models.Instrument kiteInst) {
        if (kiteInst == null) {
            return null;
        }
        String exchangeStr = kiteInst.getExchange();
        String instType = kiteInst.getInstrument_type();
        if ((!"NFO".equals(exchangeStr) && !"BFO".equals(exchangeStr))
                || (!"CE".equals(instType) && !"PE".equals(instType))) {
            return null;
        }
        String underlying = kiteInst.getName();
        if (underlying == null || underlying.isBlank()) {
            return null;
        }
        LocalDate expiry = kiteInst.getExpiry() != null
                ? kiteInst.getExpiry().toInstant().atZone(ZoneId.systemDefault()).toLocalDate()
                : LocalDate.now(IST);
        BigDecimal strike = kiteInst.getStrike() != null && !kiteInst.getStrike().isBlank()
                ? new BigDecimal(kiteInst.getStrike().trim())
                : BigDecimal.ZERO;
        BigDecimal tickSize = kiteInst.getTick_size() > 0
                ? BigDecimal.valueOf(kiteInst.getTick_size()).setScale(2, RoundingMode.HALF_UP)
                : new BigDecimal("0.05");

        return new Instrument(
                kiteInst.getInstrument_token(),
                kiteInst.getTradingsymbol(),
                Exchange.valueOf(exchangeStr),
                underlying,
                strike,
                expiry,
                OptionType.valueOf(instType),
                Math.max(1, kiteInst.getLot_size()),
                defaultFreezeQty(underlying),
                tickSize,
                TradeGridConstants.DEFAULT_UPPER_CIRCUIT,
                TradeGridConstants.DEFAULT_LOWER_CIRCUIT
        );
    }

    public static int defaultFreezeQty(String underlying) {
        return TradeGridConstants.freezeLimitFor(underlying);
    }
}
