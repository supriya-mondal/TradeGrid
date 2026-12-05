package com.tradegrid.execution.chaser;

import com.tradegrid.execution.ChaserConfig;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class ShortSafetyCapTest {

    private final ChaserPriceCalculator calculator = new ChaserPriceCalculator();
    private final ChaserConfig config = ChaserConfig.defaults();

    @Test
    void cheapOptionUsesTwoRupeeFloor() {
        // ₹10.00 * 1.02 = ₹10.20, vs ₹10.00 + ₹2.00 = ₹12.00 -> ₹12.00
        BigDecimal cap = calculator.computeShortSafetyCap(
                new BigDecimal("10.00"),
                config,
                new BigDecimal("5000.00")
        );
        assertThat(cap).isEqualByComparingTo("12.00");
    }

    @Test
    void expensiveOptionUsesTwoPercentCap() {
        // ₹300.00 * 1.02 = ₹306.00, vs ₹300.00 + ₹2.00 = ₹302.00 -> ₹306.00
        BigDecimal cap = calculator.computeShortSafetyCap(
                new BigDecimal("300.00"),
                config,
                new BigDecimal("5000.00")
        );
        assertThat(cap).isEqualByComparingTo("306.00");
    }

    @Test
    void roundsToFivePaiseTickSize() {
        // ₹143.10 * 1.02 = ₹145.962 -> rounded to ₹0.05 tick -> ₹145.95
        BigDecimal cap = calculator.computeShortSafetyCap(
                new BigDecimal("143.10"),
                config,
                new BigDecimal("5000.00")
        );
        assertThat(cap).isEqualByComparingTo("145.95");
    }

    @Test
    void clampsToUpperCircuitLimit() {
        // ₹300.00 -> ₹306.00, clamped to upperCircuit ₹304.25
        BigDecimal cap = calculator.computeShortSafetyCap(
                new BigDecimal("300.00"),
                config,
                new BigDecimal("304.25")
        );
        assertThat(cap).isEqualByComparingTo("304.25");
    }
}
