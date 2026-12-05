package com.tradegrid.broker.paper;

import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class PaperSimulatorRealismTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-paper-realism-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @BeforeEach
    void setUp() {
        paperBrokerAdapter.clearPositions();
    }

    @Test
    void freshBasketFillAnchorsDepthAtFillPriceAndTracksWeightedAverageAndReentry() {
        // Wave 1: Buy 27L @ 43.00 (crosses default bestAsk 42.55 and fills at 42.55)
        paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY27000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.BUY, OrderType.LIMIT, new BigDecimal("43.00"), 1755, "BKT-1"
        ));

        OrderBookSnapshot quote = paperBrokerAdapter.getOrInitQuote(
                paperBrokerAdapter.findInstrument("NIFTY27000CE").orElseThrow()
        );
        assertThat(quote.ltp()).isEqualByComparingTo("42.50");

        // Wave 2: Buy 3L @ 44.00
        paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY27000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.BUY, OrderType.LIMIT, new BigDecimal("44.00"), 195, "BKT-1"
        ));

        List<BrokerPosition> positions = paperBrokerAdapter.fetchOpenPositions();
        assertThat(positions).hasSize(1);
        BrokerPosition open = positions.get(0);
        assertThat(open.netQty()).isEqualTo(1950);
        assertThat(open.buyQty()).isEqualTo(1950);
        assertThat(open.sellQty()).isEqualTo(0);
        assertThat(open.averagePrice()).isEqualByComparingTo("42.55");

        // Close full 1950 qty at bid (sell limit 1.00 crosses bid)
        paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY27000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.SELL, OrderType.LIMIT, new BigDecimal("1.00"), 1950, "EXIT-1"
        ));
        BrokerPosition closed = paperBrokerAdapter.fetchOpenPositions().get(0);
        assertThat(closed.netQty()).isEqualTo(0);
        assertThat(closed.buyQty()).isEqualTo(1950);
        assertThat(closed.sellQty()).isEqualTo(1950);
        assertThat(closed.buyAvg()).isGreaterThan(BigDecimal.ZERO);
        assertThat(closed.sellAvg()).isGreaterThan(BigDecimal.ZERO);

        // Re-enter from flat at 50.00 -> averagePrice resets to fillPrice, not old closed averagePrice
        paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY27000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.BUY, OrderType.LIMIT, new BigDecimal("50.00"), 65, "BKT-2"
        ));
        BrokerPosition reentered = paperBrokerAdapter.fetchOpenPositions().get(0);
        assertThat(reentered.netQty()).isEqualTo(65);
        assertThat(reentered.averagePrice()).isLessThan(new BigDecimal("45.00")); // filled at bestAsk near 42.00, not old 42.0x
    }

    @Test
    void clearPositionsWipesCachedScenariosAndAnchors() {
        paperBrokerAdapter.setScenario(null, PaperScenario.THIN_BOOK);
        paperBrokerAdapter.setForceReject("NIFTY26000CE", true);
        paperBrokerAdapter.seedPosition("NIFTY27000CE", "NRML", 1, false, new BigDecimal("88.00"), BigDecimal.ZERO);

        paperBrokerAdapter.clearPositions();

        assertThat(paperBrokerAdapter.getGlobalScenario()).isEqualTo(PaperScenario.NORMAL);
        assertThat(paperBrokerAdapter.getForceRejectSymbols()).isEmpty();
        assertThat(paperBrokerAdapter.fetchOpenPositions()).isEmpty();
        OrderBookSnapshot defaultQuote = paperBrokerAdapter.getOrInitQuote(
                paperBrokerAdapter.findInstrument("NIFTY27000CE").orElseThrow()
        );
        // Should return strike-based default anchor (42.50), not stale 88.00
        assertThat(defaultQuote.ltp()).isEqualByComparingTo("42.50");
    }
}
