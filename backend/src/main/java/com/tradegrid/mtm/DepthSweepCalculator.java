package com.tradegrid.mtm;

import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

@Component
public class DepthSweepCalculator {

    private static final int MAX_DEPTH_LEVELS = 5;

    /**
     * Computes depth-weighted liquidation price and unrealized Real P&L using 5-level market depth.
     * Short positions sweep the Ask side (buyback cost); Long positions sweep the Bid side (sell proceeds).
     */
    public DepthSweepResult calculate(int netQty, BigDecimal averagePrice, OrderBookSnapshot depth) {
        if (netQty == 0) {
            return new DepthSweepResult(
                    BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                    false,
                    false,
                    false
            );
        }

        boolean isShort = netQty < 0;
        int absQty = Math.abs(netQty);

        if (depth == null) {
            if (isShort) {
                return new DepthSweepResult(null, null, false, false, true);
            }
            BigDecimal zeroPrice = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            BigDecimal loss = zeroPrice.subtract(averagePrice)
                    .multiply(BigDecimal.valueOf(absQty))
                    .setScale(2, RoundingMode.HALF_UP);
            return new DepthSweepResult(zeroPrice, loss, false, true, false);
        }

        List<DepthLevel> levels = isShort ? depth.asks() : depth.bids();
        List<DepthLevel> validLevels = levels == null ? List.of() : levels.stream()
                .limit(MAX_DEPTH_LEVELS)
                .filter(l -> l != null && l.quantity() > 0 && l.price() != null && l.price().compareTo(BigDecimal.ZERO) > 0)
                .toList();

        if (validLevels.isEmpty()) {
            if (isShort) {
                return new DepthSweepResult(null, null, false, false, true);
            }
            BigDecimal zeroPrice = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            BigDecimal loss = zeroPrice.subtract(averagePrice)
                    .multiply(BigDecimal.valueOf(absQty))
                    .setScale(2, RoundingMode.HALF_UP);
            return new DepthSweepResult(zeroPrice, loss, false, true, false);
        }

        int remaining = absQty;
        BigDecimal totalValue = BigDecimal.ZERO;
        DepthLevel lastValidLevel = validLevels.get(validLevels.size() - 1);

        for (DepthLevel level : validLevels) {
            if (remaining <= 0) {
                break;
            }
            int take = Math.min(remaining, level.quantity());
            totalValue = totalValue.add(level.price().multiply(BigDecimal.valueOf(take)));
            remaining -= take;
        }

        boolean thinBook = false;
        if (remaining > 0) {
            thinBook = true;
            totalValue = totalValue.add(lastValidLevel.price().multiply(BigDecimal.valueOf(remaining)));
        }

        BigDecimal sweepPrice = totalValue.divide(BigDecimal.valueOf(absQty), 4, RoundingMode.HALF_UP);
        BigDecimal realPnl = isShort
                ? averagePrice.subtract(sweepPrice).multiply(BigDecimal.valueOf(absQty)).setScale(2, RoundingMode.HALF_UP)
                : sweepPrice.subtract(averagePrice).multiply(BigDecimal.valueOf(absQty)).setScale(2, RoundingMode.HALF_UP);

        return new DepthSweepResult(sweepPrice, realPnl, thinBook, false, false);
    }
}
