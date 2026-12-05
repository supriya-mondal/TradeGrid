package com.tradegrid.broker.kite;

import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.persistence.KiteSessionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class KiteOrderUpdateSyncTest {

    @Mock
    private KiteSessionRepository sessionRepository;

    @Test
    void notifiesRegisteredOrderUpdateListeners() {
        TradeGridProperties props = new TradeGridProperties(
                null,
                new TradeGridProperties.KiteProperties("", "", "http://localhost:5173", ""),
                null,
                null,
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                null
        );
        KiteBrokerAdapter adapter = new KiteBrokerAdapter(
                new DefaultInstrumentCatalog(),
                new ScopeFilter(Set.of("NIFTY")),
                props,
                sessionRepository,
                new TokenEncryptor(),
                Clock.systemUTC()
        );

        AtomicInteger calls = new AtomicInteger(0);
        adapter.addOrderUpdateListener(calls::incrementAndGet);
        adapter.notifyOrderUpdateListeners();

        assertThat(calls.get()).isEqualTo(1);
    }
}
