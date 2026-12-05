package com.tradegrid.risk.hedge;

import com.tradegrid.audit.AuditService;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.ManagedPosition;
import com.tradegrid.persistence.EntryBucketRepository;
import com.tradegrid.persistence.PositionExclusionRepository;
import com.tradegrid.persistence.PositionExclusionRepository.PositionExclusionRow;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
@DependsOn("sqliteSchemaInitializer")
public class PositionExclusionService {

    private final PositionExclusionRepository repository;
    private final HedgeMatcher hedgeMatcher;
    private final AuditService auditService;
    private final EntryBucketRepository entryBucketRepository;
    private final Map<String, PositionExclusionRow> stateBySymbol = new ConcurrentHashMap<>();

    public PositionExclusionService(
            PositionExclusionRepository repository,
            HedgeMatcher hedgeMatcher,
            AuditService auditService
    ) {
        this(repository, hedgeMatcher, auditService, null);
    }

    @Autowired
    public PositionExclusionService(
            PositionExclusionRepository repository,
            HedgeMatcher hedgeMatcher,
            AuditService auditService,
            EntryBucketRepository entryBucketRepository
    ) {
        this.repository = repository;
        this.hedgeMatcher = hedgeMatcher;
        this.auditService = auditService;
        this.entryBucketRepository = entryBucketRepository;
    }

    @PostConstruct
    public void loadFromPersistence() {
        stateBySymbol.clear();
        for (PositionExclusionRow row : repository.findAll()) {
            stateBySymbol.put(row.tradingSymbol(), row);
        }
    }

    public boolean isExcluded(String tradingSymbol) {
        PositionExclusionRow row = stateBySymbol.get(tradingSymbol);
        return row != null && row.excluded();
    }

    public boolean isAllowNakedOverride(String tradingSymbol) {
        PositionExclusionRow row = stateBySymbol.get(tradingSymbol);
        return row != null && row.allowNakedOverride();
    }

    public Map<String, Boolean> getExcludedMap() {
        Map<String, Boolean> map = new LinkedHashMap<>();
        stateBySymbol.forEach((sym, row) -> {
            if (row.excluded()) {
                map.put(sym, true);
            }
        });
        return Map.copyOf(map);
    }

    public Map<String, Boolean> getAllowNakedMap() {
        Map<String, Boolean> map = new LinkedHashMap<>();
        stateBySymbol.forEach((sym, row) -> {
            if (row.allowNakedOverride()) {
                map.put(sym, true);
            }
        });
        return Map.copyOf(map);
    }

    public synchronized ExclusionUpdateResult setExclusion(
            String tradingSymbol,
            boolean excluded,
            Boolean allowNakedOverride,
            List<BrokerPosition> openPositions
    ) {
        PositionExclusionRow existing = stateBySymbol.get(tradingSymbol);
        boolean override = allowNakedOverride != null
                ? allowNakedOverride
                : (existing != null && existing.allowNakedOverride());

        PositionExclusionRow updated = new PositionExclusionRow(tradingSymbol, excluded, override);
        stateBySymbol.put(tradingSymbol, updated);
        repository.upsert(updated);

        List<String> unexcludedLongs = List.of();
        String warning = null;
        if (excluded && openPositions != null) {
            BrokerPosition targetShort = openPositions.stream()
                    .filter(p -> tradingSymbol.equals(p.tradingSymbol()) && p.netQty() < 0)
                    .findFirst()
                    .orElse(null);
            if (targetShort != null) {
                unexcludedLongs = hedgeMatcher.findMatchingLongHedges(targetShort, openPositions).stream()
                        .map(BrokerPosition::tradingSymbol)
                        .filter(sym -> !isExcluded(sym))
                        .toList();
                if (!unexcludedLongs.isEmpty() && !override) {
                    warning = "Margin safety guard active: matching Long hedge(s) " + unexcludedLongs
                            + " will be auto-protected during Global Exit unless locked or overridden.";
                }
            }
        }

        auditService.log(
                warning != null ? AuditSeverity.WARN : AuditSeverity.INFO,
                "EXCLUSION",
                tradingSymbol + " exclusion=" + excluded + ", allowNakedOverride=" + override
                        + (warning != null ? " | " + warning : "")
        );

        return new ExclusionUpdateResult(tradingSymbol, excluded, override, unexcludedLongs, warning);
    }

    public synchronized List<String> autoLockMatchingHedges(
            String shortSymbol,
            List<BrokerPosition> openPositions
    ) {
        if (openPositions == null) {
            return List.of();
        }
        BrokerPosition targetShort = openPositions.stream()
                .filter(p -> shortSymbol.equals(p.tradingSymbol()) && p.netQty() < 0)
                .findFirst()
                .orElse(null);
        if (targetShort == null) {
            return List.of();
        }

        List<String> locked = new ArrayList<>();
        for (BrokerPosition longHedge : hedgeMatcher.findMatchingLongHedges(targetShort, openPositions)) {
            PositionExclusionRow existing = stateBySymbol.get(longHedge.tradingSymbol());
            boolean override = existing != null && existing.allowNakedOverride();
            PositionExclusionRow row = new PositionExclusionRow(longHedge.tradingSymbol(), true, override);
            stateBySymbol.put(longHedge.tradingSymbol(), row);
            repository.upsert(row);
            locked.add(longHedge.tradingSymbol());
        }

        if (!locked.isEmpty()) {
            auditService.log(
                    AuditSeverity.INFO,
                    "HEDGE_LOCK",
                    "Auto-locked matching Long hedge(s) " + locked + " for excluded Short " + shortSymbol
            );
        }
        return List.copyOf(locked);
    }

    public Set<String> computeSkippedSymbolsForExit(List<BrokerPosition> openPositions) {
        Set<String> skipped = new LinkedHashSet<>();
        if (openPositions == null) {
            return skipped;
        }
        Set<String> openLongSymbols = new LinkedHashSet<>();
        for (BrokerPosition p : openPositions) {
            if (p.netQty() > 0) {
                openLongSymbols.add(p.tradingSymbol());
            }
        }
        for (BrokerPosition pos : openPositions) {
            if (pos.netQty() == 0) {
                continue;
            }
            if (isExcluded(pos.tradingSymbol())) {
                skipped.add(pos.tradingSymbol());
                if (pos.netQty() < 0 && !isAllowNakedOverride(pos.tradingSymbol())) {
                    for (BrokerPosition hedge : hedgeMatcher.findMatchingLongHedges(pos, openPositions)) {
                        skipped.add(hedge.tradingSymbol());
                    }
                    if (entryBucketRepository != null) {
                        for (String linkedLong : entryBucketRepository.findLinkedLongSymbols(pos.tradingSymbol())) {
                            if (openLongSymbols.contains(linkedLong)) {
                                skipped.add(linkedLong);
                            }
                        }
                    }
                }
            }
        }
        return skipped;
    }

    public Map<String, List<String>> computeUnexcludedHedgeWarnings(List<ManagedPosition> openPositions) {
        Map<String, List<String>> warnings = new LinkedHashMap<>();
        if (openPositions == null) {
            return warnings;
        }
        Set<String> openLongSymbols = new LinkedHashSet<>();
        for (ManagedPosition p : openPositions) {
            if (p.netQty() > 0) {
                openLongSymbols.add(p.tradingSymbol());
            }
        }
        for (ManagedPosition pos : openPositions) {
            if (pos.netQty() < 0 && isExcluded(pos.tradingSymbol())) {
                Set<String> unexcludedHedges = new LinkedHashSet<>();
                hedgeMatcher.findMatchingLongHedges(pos, openPositions).stream()
                        .map(ManagedPosition::tradingSymbol)
                        .filter(sym -> !isExcluded(sym))
                        .forEach(unexcludedHedges::add);
                if (entryBucketRepository != null) {
                    for (String linkedLong : entryBucketRepository.findLinkedLongSymbols(pos.tradingSymbol())) {
                        if (openLongSymbols.contains(linkedLong) && !isExcluded(linkedLong)) {
                            unexcludedHedges.add(linkedLong);
                        }
                    }
                }
                if (!unexcludedHedges.isEmpty()) {
                    warnings.put(pos.tradingSymbol(), List.copyOf(unexcludedHedges));
                }
            }
        }
        return Map.copyOf(warnings);
    }

    public Set<String> computeProtectedLongHedges(List<ManagedPosition> openPositions) {
        Set<String> protectedLongs = new LinkedHashSet<>();
        if (openPositions == null) {
            return protectedLongs;
        }
        Set<String> openLongSymbols = new LinkedHashSet<>();
        for (ManagedPosition p : openPositions) {
            if (p.netQty() > 0) {
                openLongSymbols.add(p.tradingSymbol());
            }
        }
        for (ManagedPosition pos : openPositions) {
            if (pos.netQty() < 0 && isExcluded(pos.tradingSymbol()) && !isAllowNakedOverride(pos.tradingSymbol())) {
                for (ManagedPosition hedge : hedgeMatcher.findMatchingLongHedges(pos, openPositions)) {
                    if (!isExcluded(hedge.tradingSymbol())) {
                        protectedLongs.add(hedge.tradingSymbol());
                    }
                }
                if (entryBucketRepository != null) {
                    for (String linkedLong : entryBucketRepository.findLinkedLongSymbols(pos.tradingSymbol())) {
                        if (openLongSymbols.contains(linkedLong) && !isExcluded(linkedLong)) {
                            protectedLongs.add(linkedLong);
                        }
                    }
                }
            }
        }
        return Set.copyOf(protectedLongs);
    }
}
