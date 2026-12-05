package com.tradegrid.domain;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ScopeFilterTest {

    private final ScopeFilter filter = new ScopeFilter(
            Set.of("NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "SENSEX", "BANKEX")
    );

    @Test
    void allowsNfoAndBfoIndexOptionsInNrmlAndMis() {
        assertThat(filter.isManagedInstrument("NFO", "NRML", "NIFTY", "CE")).isTrue();
        assertThat(filter.isManagedInstrument("NFO", "MIS", "BANKNIFTY", "PE")).isTrue();
        assertThat(filter.isManagedInstrument("BFO", "NRML", "SENSEX", "CE")).isTrue();
        assertThat(filter.isManagedInstrument("BFO", "MIS", "BANKEX", "PE")).isTrue();
    }

    @Test
    void excludesEquitiesFuturesStockOptionsAndUnsupportedProducts() {
        assertThat(filter.isManagedInstrument("NSE", "CNC", "RELIANCE", "EQ")).isFalse();
        assertThat(filter.isManagedInstrument("NFO", "NRML", "NIFTY", "FUT")).isFalse();
        assertThat(filter.isManagedInstrument("NFO", "NRML", "RELIANCE", "CE")).isFalse();
        assertThat(filter.isManagedInstrument("NFO", "CNC", "NIFTY", "CE")).isFalse();
    }
}
