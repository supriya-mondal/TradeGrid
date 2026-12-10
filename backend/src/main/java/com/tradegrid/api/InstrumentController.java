package com.tradegrid.api;

import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

@RestController
@RequestMapping("/api/v1/instruments")
public class InstrumentController {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    public record UnderlyingInfo(
            String underlying,
            int strikeStep,
            BigDecimal atmStrike,
            List<LocalDate> expiries
    ) {
    }

    public record InstrumentChainResponse(
            String underlying,
            LocalDate expiry,
            int strikeStep,
            BigDecimal atmStrike,
            List<LocalDate> availableExpiries,
            List<Instrument> instruments
    ) {
    }

    public record InstrumentQuoteItem(
            String tradingSymbol,
            BigDecimal bestBid,
            BigDecimal bestAsk,
            BigDecimal ltp,
            String source,
            String underlying,
            BigDecimal strike,
            LocalDate expiry,
            String optionType,
            int lotSize
    ) {
    }

    private final DefaultInstrumentCatalog catalog;
    private final TradeGridProperties properties;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final RealMtmEngine realMtmEngine;
    private final BrokerRouter brokerRouter;
    private final PaperBrokerAdapter paperBrokerAdapter;
    private final Clock clock;

    public InstrumentController(
            DefaultInstrumentCatalog catalog,
            TradeGridProperties properties,
            KiteBrokerAdapter kiteBrokerAdapter,
            RealMtmEngine realMtmEngine,
            BrokerRouter brokerRouter,
            PaperBrokerAdapter paperBrokerAdapter,
            Clock clock
    ) {
        this.catalog = catalog;
        this.properties = properties;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.realMtmEngine = realMtmEngine;
        this.brokerRouter = brokerRouter;
        this.paperBrokerAdapter = paperBrokerAdapter;
        this.clock = clock;
    }

    @GetMapping("/underlyings")
    public List<UnderlyingInfo> underlyings() {
        List<String> configured = (properties.scope() != null && properties.scope().allowedUnderlyings() != null
                && !properties.scope().allowedUnderlyings().isEmpty())
                ? properties.scope().allowedUnderlyings()
                : TradeGridConstants.ALLOWED_UNDERLYINGS;

        LocalDate today = LocalDate.now(clock.withZone(IST));

        return configured.stream()
                .map(u -> u.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .map(u -> {
                    int step = strikeStepFor(u);
                    List<LocalDate> expiries = availableExpiriesFor(u, today);
                    LocalDate defaultExpiry = expiries.isEmpty() ? null : expiries.get(0);
                    BigDecimal atm = resolveAtmStrike(u, defaultExpiry, step);
                    return new UnderlyingInfo(u, step, atm, expiries);
                })
                .toList();
    }

    @GetMapping("/chain")
    public InstrumentChainResponse chain(
            @RequestParam String underlying,
            @RequestParam(required = false) LocalDate expiry,
            @RequestParam(defaultValue = "20") int strikesAroundAtm,
            @RequestParam(required = false) BigDecimal atmOverride
    ) {
        if (underlying == null || underlying.isBlank()) {
            throw new IllegalArgumentException("underlying query parameter is required");
        }
        String u = underlying.trim().toUpperCase(Locale.ROOT);
        int window = Math.max(1, Math.min(TradeGridConstants.MAX_STRIKES_AROUND_ATM, strikesAroundAtm));
        int step = strikeStepFor(u);
        LocalDate today = LocalDate.now(clock.withZone(IST));

        List<LocalDate> availableExpiries = availableExpiriesFor(u, today);
        LocalDate targetExpiry = (expiry != null && (availableExpiries.isEmpty() || availableExpiries.contains(expiry)))
                ? expiry
                : (!availableExpiries.isEmpty() ? availableExpiries.get(0) : null);

        BigDecimal atmStrike = (atmOverride != null && atmOverride.compareTo(BigDecimal.ZERO) > 0)
                ? roundToStep(atmOverride, step)
                : resolveAtmStrike(u, targetExpiry, step);

        BigDecimal halfRange = BigDecimal.valueOf((long) window * step);
        BigDecimal minStrike = atmStrike.subtract(halfRange);
        BigDecimal maxStrike = atmStrike.add(halfRange);

        List<Instrument> filtered = instrumentsForUnderlying(u).stream()
                .filter(inst -> targetExpiry == null || targetExpiry.equals(inst.expiry()))
                .filter(inst -> inst.strike() != null
                        && inst.strike().compareTo(minStrike) >= 0
                        && inst.strike().compareTo(maxStrike) <= 0)
                .sorted(Comparator
                        .comparing(Instrument::strike)
                        .thenComparing(inst -> inst.optionType() == OptionType.CE ? 0 : 1))
                .toList();

        return new InstrumentChainResponse(
                u,
                targetExpiry,
                step,
                atmStrike,
                availableExpiries,
                filtered
        );
    }

    @GetMapping("/quotes")
    public List<InstrumentQuoteItem> quotes(@RequestParam List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return List.of();
        }
        String mode = brokerRouter.getMode().name();
        List<Instrument> resolved = symbols.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .map(sym -> catalog.findBySymbol(sym).orElse(null))
                .filter(Objects::nonNull)
                .toList();
        if (brokerRouter.getFeedSource() == FeedSource.LIVE_FEED && kiteBrokerAdapter.isConnected() && !resolved.isEmpty()) {
            java.util.Set<Long> tokens = resolved.stream()
                    .map(Instrument::token)
                    .collect(java.util.stream.Collectors.toSet());
            kiteBrokerAdapter.subscribeDepth(tokens);

            List<Instrument> missing = resolved.stream()
                    .filter(inst -> realMtmEngine.getLatestDepth(inst.token()).isEmpty())
                    .toList();
            if (!missing.isEmpty()) {
                java.util.Map<String, OrderBookSnapshot> fetched = kiteBrokerAdapter.fetchLiveOptionQuotes(missing);
                fetched.values().forEach(realMtmEngine::onDepthUpdate);
            }
        } else if (brokerRouter.getFeedSource() == FeedSource.SIMULATOR && !resolved.isEmpty()) {
            java.util.Set<Long> tokens = resolved.stream()
                    .map(Instrument::token)
                    .collect(java.util.stream.Collectors.toSet());
            paperBrokerAdapter.subscribeDepth(tokens);
        }
        return resolved.stream()
                .map(inst -> {
                    OrderBookSnapshot depth = realMtmEngine.getLatestDepth(inst.token()).orElse(null);
                    if (depth == null && brokerRouter.getFeedSource() == FeedSource.SIMULATOR) {
                        depth = paperBrokerAdapter.getOrInitQuote(inst);
                    }
                    BigDecimal bestBid = firstValidPrice(depth != null ? depth.bids() : null);
                    BigDecimal bestAsk = firstValidPrice(depth != null ? depth.asks() : null);
                    BigDecimal ltp = depth != null ? depth.ltp() : null;
                    return new InstrumentQuoteItem(
                            inst.tradingSymbol(),
                            bestBid,
                            bestAsk,
                            ltp,
                            mode,
                            inst.underlying(),
                            inst.strike(),
                            inst.expiry(),
                            inst.optionType() != null ? inst.optionType().name() : null,
                            Math.max(1, inst.lotSize())
                    );
                })
                .toList();
    }

    private static BigDecimal firstValidPrice(List<DepthLevel> levels) {
        if (levels == null) {
            return null;
        }
        for (DepthLevel level : levels) {
            if (level != null && level.quantity() > 0 && level.price() != null
                    && level.price().compareTo(BigDecimal.ZERO) > 0) {
                return level.price();
            }
        }
        return null;
    }

    private List<Instrument> instrumentsForUnderlying(String underlying) {
        TradeGridConstants.IndexDerivativeSpec spec = TradeGridConstants.specFor(underlying);
        return catalog.instrumentsForUnderlying(
                underlying,
                spec != null ? spec.exchange() : null,
                kiteBrokerAdapter.isConnected()
        );
    }

    private List<LocalDate> availableExpiriesFor(String underlying, LocalDate today) {
        List<LocalDate> allExpiries = instrumentsForUnderlying(underlying).stream()
                .filter(inst -> inst.expiry() != null)
                .map(Instrument::expiry)
                .distinct()
                .sorted()
                .toList();
        List<LocalDate> upcoming = allExpiries.stream()
                .filter(d -> !d.isBefore(today))
                .toList();
        return upcoming.isEmpty() ? allExpiries : upcoming;
    }

    private BigDecimal resolveAtmStrike(String underlying, LocalDate expiry, int step) {
        BigDecimal spot = kiteBrokerAdapter.fetchUnderlyingSpotLtp(underlying).orElse(null);
        if (spot != null && spot.compareTo(BigDecimal.ZERO) > 0) {
            return roundToStep(spot, step);
        }
        List<BigDecimal> strikes = instrumentsForUnderlying(underlying).stream()
                .filter(inst -> expiry == null || expiry.equals(inst.expiry()))
                .map(Instrument::strike)
                .filter(s -> s != null && s.compareTo(BigDecimal.ZERO) > 0)
                .distinct()
                .sorted()
                .toList();
        if (strikes.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal median = strikes.get(strikes.size() / 2);
        return roundToStep(median, step);
    }

    private static BigDecimal roundToStep(BigDecimal value, int step) {
        BigDecimal stepBd = BigDecimal.valueOf(step);
        return value.divide(stepBd, 0, RoundingMode.HALF_UP).multiply(stepBd);
    }

    private static int strikeStepFor(String underlying) {
        return TradeGridConstants.strikeStepFor(underlying);
    }
}
