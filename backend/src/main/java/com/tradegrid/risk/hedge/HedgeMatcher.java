package com.tradegrid.risk.hedge;

import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.ManagedPosition;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

@Component
public class HedgeMatcher {

    public List<BrokerPosition> findMatchingLongHedges(BrokerPosition shortPos, List<BrokerPosition> openPositions) {
        if (shortPos == null || shortPos.netQty() >= 0 || shortPos.instrument() == null || openPositions == null) {
            return List.of();
        }
        Instrument shortInst = shortPos.instrument();
        return openPositions.stream()
                .filter(p -> p.netQty() > 0 && p.instrument() != null)
                .filter(p -> isMatchingHedge(
                        shortInst.underlying(),
                        shortInst.optionType(),
                        shortInst.expiry(),
                        p.instrument().underlying(),
                        p.instrument().optionType(),
                        p.instrument().expiry()
                ))
                .toList();
    }

    public List<ManagedPosition> findMatchingLongHedges(ManagedPosition shortPos, List<ManagedPosition> openPositions) {
        if (shortPos == null || shortPos.netQty() >= 0 || openPositions == null) {
            return List.of();
        }
        return openPositions.stream()
                .filter(p -> p.netQty() > 0)
                .filter(p -> isMatchingHedge(
                        shortPos.underlying(),
                        shortPos.optionType(),
                        shortPos.expiry(),
                        p.underlying(),
                        p.optionType(),
                        p.expiry()
                ))
                .toList();
    }

    private static boolean isMatchingHedge(
            String shortUnderlying,
            Object shortOptionType,
            LocalDate shortExpiry,
            String longUnderlying,
            Object longOptionType,
            LocalDate longExpiry
    ) {
        if (shortUnderlying == null || longUnderlying == null || !shortUnderlying.equals(longUnderlying)) {
            return false;
        }
        if (shortOptionType == null || !shortOptionType.equals(longOptionType)) {
            return false;
        }
        if (shortExpiry == null || longExpiry == null) {
            return false;
        }
        return !longExpiry.isBefore(shortExpiry);
    }
}
