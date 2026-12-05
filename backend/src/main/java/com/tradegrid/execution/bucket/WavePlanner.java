package com.tradegrid.execution.bucket;

import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Component
public class WavePlanner {

    public record PlannedLeg(
            String legId,
            Instrument instrument,
            BucketLegRequest request,
            BigDecimal roundedLimitPrice,
            int maxLotsPerOrder
    ) {
    }

    public record PlannedBucket(
            List<PlannedLeg> legs,
            List<ExecutionWaveSnapshot> waves,
            String summary
    ) {
    }

    private final ScopeFilter scopeFilter;
    private final ChaserPriceCalculator priceCalculator;

    public WavePlanner(ScopeFilter scopeFilter, ChaserPriceCalculator priceCalculator) {
        this.scopeFilter = scopeFilter;
        this.priceCalculator = priceCalculator;
    }

    public PlannedBucket plan(String bucketId, CreateBucketRequest request, BrokerAdapter broker) {
        if (request == null || request.legs() == null || request.legs().isEmpty()) {
            throw new IllegalArgumentException("Entry bucket must contain at least one leg");
        }

        List<PlannedLeg> plannedLegs = new ArrayList<>();
        int totalWaves = 1;
        int maxRequestedLots = 0;

        for (int i = 0; i < request.legs().size(); i++) {
            BucketLegRequest leg = request.legs().get(i);
            if (leg == null || leg.tradingSymbol() == null || leg.tradingSymbol().isBlank()) {
                throw new IllegalArgumentException("Leg tradingSymbol is required");
            }
            if (leg.product() == null || leg.side() == null) {
                throw new IllegalArgumentException("Leg product and side are required for " + leg.tradingSymbol());
            }
            if (leg.lots() <= 0) {
                throw new IllegalArgumentException("Lots must be > 0 for " + leg.tradingSymbol());
            }
            if (leg.desiredLimitPrice() == null || leg.desiredLimitPrice().compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("Desired limit price must be > 0 for " + leg.tradingSymbol());
            }

            Instrument inst = broker.findInstrument(leg.tradingSymbol())
                    .orElseThrow(() -> new IllegalArgumentException("Unknown instrument: " + leg.tradingSymbol()));
            if (!scopeFilter.isManagedInstrument(
                    inst.exchange() != null ? inst.exchange().name() : null,
                    leg.product().name(),
                    inst.underlying(),
                    inst.optionType() != null ? inst.optionType().name() : null
            )) {
                throw new IllegalArgumentException("Unsupported non-index-option instrument: " + leg.tradingSymbol());
            }

            int lotSize = Math.max(1, inst.lotSize());
            int maxLotsPerOrder = Math.max(1, inst.freezeQty() / lotSize);
            int wavesForLeg = (leg.lots() + maxLotsPerOrder - 1) / maxLotsPerOrder;
            totalWaves = Math.max(totalWaves, wavesForLeg);
            maxRequestedLots = Math.max(maxRequestedLots, leg.lots());

            BigDecimal roundedPrice = priceCalculator.roundToTick(leg.desiredLimitPrice(), inst.tickSize());
            String legId = "LEG-" + (i + 1) + "-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
            plannedLegs.add(new PlannedLeg(legId, inst, leg, roundedPrice, maxLotsPerOrder));
        }

        int[] remainingLots = new int[plannedLegs.size()];
        for (int i = 0; i < plannedLegs.size(); i++) {
            remainingLots[i] = plannedLegs.get(i).request().lots();
        }

        List<ExecutionWaveSnapshot> waves = new ArrayList<>();
        for (int w = 0; w < totalWaves; w++) {
            List<WaveLegSlice> slices = new ArrayList<>();
            for (int i = 0; i < plannedLegs.size(); i++) {
                if (remainingLots[i] <= 0) {
                    continue;
                }
                PlannedLeg pl = plannedLegs.get(i);
                int sliceLots = Math.min(remainingLots[i], pl.maxLotsPerOrder());
                remainingLots[i] -= sliceLots;

                int sliceQty = sliceLots * Math.max(1, pl.instrument().lotSize());
                String waveLegId = "WL-" + (w + 1) + "-" + (i + 1) + "-"
                        + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
                slices.add(new WaveLegSlice(
                        waveLegId,
                        pl.legId(),
                        pl.instrument().tradingSymbol(),
                        pl.instrument().optionType(),
                        pl.request().product(),
                        pl.request().side(),
                        sliceLots,
                        sliceQty,
                        0,
                        pl.roundedLimitPrice(),
                        pl.request().useChaser(),
                        null,
                        null,
                        WaveLegStatus.PENDING,
                        0,
                        "Queued for Wave " + (w + 1)
                ));
            }
            waves.add(new ExecutionWaveSnapshot(
                    bucketId + "-W" + (w + 1),
                    w + 1,
                    WaveStatus.PENDING,
                    List.copyOf(slices)
            ));
        }

        String splitSummary = waves.stream()
                .map(wave -> wave.legs().stream()
                        .mapToInt(WaveLegSlice::lots)
                        .max()
                        .orElse(0) + "L")
                .reduce((a, b) -> a + " + " + b)
                .orElse("0L");

        String summary = maxRequestedLots + " lots -> " + totalWaves + " Interleaved Wave(s): " + splitSummary;
        return new PlannedBucket(List.copyOf(plannedLegs), List.copyOf(waves), summary);
    }
}
