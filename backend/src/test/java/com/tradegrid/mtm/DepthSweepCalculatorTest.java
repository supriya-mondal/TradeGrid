package com.tradegrid.mtm;

import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DepthSweepCalculatorTest {

    private final DepthSweepCalculator calculator = new DepthSweepCalculator();

    @Test
    void shortSweepsMultipleAskLevelsFor27Lots() {
        // 27 lots NIFTY = 2025 qty
        // Level 1: 500 @ 100.00 = 50,000
        // Level 2: 1000 @ 100.50 = 100,500
        // Level 3: 525 @ 101.00 = 53,025
        // Total = 203,525 / 2025 = 100.5062
        // Entry = 110.00 => Real P&L = (110.00 - 100.5062) * 2025 = 19,224.95
        OrderBookSnapshot depth = new OrderBookSnapshot(
                100001L,
                "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("99.50"), 2500, 5)),
                List.of(
                        new DepthLevel(new BigDecimal("100.00"), 500, 2),
                        new DepthLevel(new BigDecimal("100.50"), 1000, 4),
                        new DepthLevel(new BigDecimal("101.00"), 1000, 3)
                ),
                new BigDecimal("100.00"),
                Instant.now()
        );

        DepthSweepResult result = calculator.calculate(-2025, new BigDecimal("110.00"), depth);

        assertThat(result.thinBook()).isFalse();
        assertThat(result.illiquid()).isFalse();
        assertThat(result.indeterminateAsk()).isFalse();
        assertThat(result.sweepPrice()).isEqualByComparingTo("100.5062");
        assertThat(result.realPnl()).isEqualByComparingTo("19224.95");
    }

    @Test
    void longSweepsMultipleBidLevelsFor27Lots() {
        // 27 lots = 2025 qty
        // Level 1: 600 @ 50.00 = 30,000
        // Level 2: 800 @ 49.50 = 39,600
        // Level 3: 625 @ 49.00 = 30,625
        // Total = 100,225 / 2025 = 49.4938
        // Entry = 40.00 => Real P&L = (49.4938 - 40.00) * 2025 = 19,224.95
        OrderBookSnapshot depth = new OrderBookSnapshot(
                100002L,
                "NIFTY27000CE",
                List.of(
                        new DepthLevel(new BigDecimal("50.00"), 600, 2),
                        new DepthLevel(new BigDecimal("49.50"), 800, 3),
                        new DepthLevel(new BigDecimal("49.00"), 1000, 4)
                ),
                List.of(new DepthLevel(new BigDecimal("50.50"), 2000, 5)),
                new BigDecimal("50.00"),
                Instant.now()
        );

        DepthSweepResult result = calculator.calculate(2025, new BigDecimal("40.00"), depth);

        assertThat(result.thinBook()).isFalse();
        assertThat(result.illiquid()).isFalse();
        assertThat(result.indeterminateAsk()).isFalse();
        assertThat(result.sweepPrice()).isEqualByComparingTo("49.4938");
        assertThat(result.realPnl()).isEqualByComparingTo("19224.95");
    }

    @Test
    void overflowBeyond5LevelsFlagsThinBookAndPricesRemainderAtLevel5() {
        // 1000 qty Short, 5 levels have 100 each (500 total), remaining 500 priced at Level 5 (104.00)
        // 100*100 + 100*101 + 100*102 + 100*103 + 100*104 + 500*104 = 103,000 / 1000 = 103.0000
        OrderBookSnapshot depth = new OrderBookSnapshot(
                100001L,
                "NIFTY26000CE",
                List.of(),
                List.of(
                        new DepthLevel(new BigDecimal("100.00"), 100, 1),
                        new DepthLevel(new BigDecimal("101.00"), 100, 1),
                        new DepthLevel(new BigDecimal("102.00"), 100, 1),
                        new DepthLevel(new BigDecimal("103.00"), 100, 1),
                        new DepthLevel(new BigDecimal("104.00"), 100, 1)
                ),
                new BigDecimal("100.00"),
                Instant.now()
        );

        DepthSweepResult result = calculator.calculate(-1000, new BigDecimal("105.00"), depth);

        assertThat(result.thinBook()).isTrue();
        assertThat(result.sweepPrice()).isEqualByComparingTo("103.0000");
        assertThat(result.realPnl()).isEqualByComparingTo("2000.00");
    }

    @Test
    void shortWithEmptyAskFlagsIndeterminateAsk() {
        OrderBookSnapshot depth = new OrderBookSnapshot(
                100001L,
                "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("99.00"), 500, 1)),
                List.of(),
                new BigDecimal("99.00"),
                Instant.now()
        );

        DepthSweepResult result = calculator.calculate(-75, new BigDecimal("100.00"), depth);

        assertThat(result.indeterminateAsk()).isTrue();
        assertThat(result.sweepPrice()).isNull();
        assertThat(result.realPnl()).isNull();
    }

    @Test
    void longWithEmptyBidValuesConservativelyAtZero() {
        OrderBookSnapshot depth = new OrderBookSnapshot(
                100002L,
                "NIFTY27000CE",
                List.of(),
                List.of(new DepthLevel(new BigDecimal("0.10"), 500, 1)),
                new BigDecimal("0.05"),
                Instant.now()
        );

        DepthSweepResult result = calculator.calculate(75, new BigDecimal("12.00"), depth);

        assertThat(result.illiquid()).isTrue();
        assertThat(result.indeterminateAsk()).isFalse();
        assertThat(result.sweepPrice()).isEqualByComparingTo("0.00");
        assertThat(result.realPnl()).isEqualByComparingTo("-900.00");
    }
}
