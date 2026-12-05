package com.tradegrid.execution.bucket;

import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WavePlannerTest {

    @Mock
    private BrokerAdapter broker;

    @Test
    void slicesThirtyLotNiftySpreadIntoTwentySevenAndThreeLotWaves() {
        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        when(broker.findInstrument(anyString())).thenAnswer(inv -> catalog.findBySymbol(inv.getArgument(0)));

        WavePlanner planner = new WavePlanner(new ScopeFilter(Set.of("NIFTY")), new ChaserPriceCalculator());
        CreateBucketRequest req = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 30, new BigDecimal("42.03"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 30, new BigDecimal("128.50"), false)
                )
        );

        WavePlanner.PlannedBucket planned = planner.plan("BKT-TEST", req, broker);

        assertThat(planned.waves()).hasSize(2);

        // NIFTY: Lot 65, Freeze 1800 -> Max 27 lots (1755 qty)
        ExecutionWaveSnapshot w1 = planned.waves().get(0);
        assertThat(w1.waveIndex()).isEqualTo(1);
        assertThat(w1.legs()).hasSize(2);
        assertThat(w1.legs().get(0).lots()).isEqualTo(27);
        assertThat(w1.legs().get(0).quantity()).isEqualTo(1755);
        assertThat(w1.legs().get(0).limitPrice()).isEqualByComparingTo("42.05");
        assertThat(w1.legs().get(1).lots()).isEqualTo(27);
        assertThat(w1.legs().get(1).quantity()).isEqualTo(1755);

        ExecutionWaveSnapshot w2 = planned.waves().get(1);
        assertThat(w2.waveIndex()).isEqualTo(2);
        assertThat(w2.legs()).hasSize(2);
        assertThat(w2.legs().get(0).lots()).isEqualTo(3);
        assertThat(w2.legs().get(0).quantity()).isEqualTo(195);
        assertThat(w2.legs().get(1).lots()).isEqualTo(3);
        assertThat(w2.legs().get(1).quantity()).isEqualTo(195);

        int totalBuyLots = planned.waves().stream()
                .flatMap(w -> w.legs().stream())
                .filter(l -> l.side() == OrderSide.BUY)
                .mapToInt(WaveLegSlice::lots)
                .sum();
        int totalSellLots = planned.waves().stream()
                .flatMap(w -> w.legs().stream())
                .filter(l -> l.side() == OrderSide.SELL)
                .mapToInt(WaveLegSlice::lots)
                .sum();

        assertThat(totalBuyLots).isEqualTo(30);
        assertThat(totalSellLots).isEqualTo(30);
    }

    @Test
    void slicesBankNiftyAndSensexAccordingToFreezeLimitChart() {
        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        when(broker.findInstrument(anyString())).thenAnswer(inv -> catalog.findBySymbol(inv.getArgument(0)));

        WavePlanner planner = new WavePlanner(
                new ScopeFilter(Set.of("NIFTY", "BANKNIFTY", "SENSEX")),
                new ChaserPriceCalculator()
        );

        // BANKNIFTY: Lot 30, Freeze 600 -> Max 20 lots (600 qty)
        var bankNiftyPlan = planner.plan("BKT-BN", new CreateBucketRequest(
                true, BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("BANKNIFTY54000CE", ProductType.NRML, OrderSide.BUY, 25, new BigDecimal("100.00"), false))
        ), broker);
        assertThat(bankNiftyPlan.waves()).hasSize(2);
        assertThat(bankNiftyPlan.waves().get(0).legs().get(0).lots()).isEqualTo(20);
        assertThat(bankNiftyPlan.waves().get(0).legs().get(0).quantity()).isEqualTo(600);
        assertThat(bankNiftyPlan.waves().get(1).legs().get(0).lots()).isEqualTo(5);
        assertThat(bankNiftyPlan.waves().get(1).legs().get(0).quantity()).isEqualTo(150);

        // SENSEX: Lot 20, Freeze 1000 -> Max 50 lots (1000 qty)
        var sensexPlan = planner.plan("BKT-SX", new CreateBucketRequest(
                true, BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("SENSEX82000CE", ProductType.NRML, OrderSide.BUY, 55, new BigDecimal("150.00"), false))
        ), broker);
        assertThat(sensexPlan.waves()).hasSize(2);
        assertThat(sensexPlan.waves().get(0).legs().get(0).lots()).isEqualTo(50);
        assertThat(sensexPlan.waves().get(0).legs().get(0).quantity()).isEqualTo(1000);
        assertThat(sensexPlan.waves().get(1).legs().get(0).lots()).isEqualTo(5);
        assertThat(sensexPlan.waves().get(1).legs().get(0).quantity()).isEqualTo(100);
    }
}
