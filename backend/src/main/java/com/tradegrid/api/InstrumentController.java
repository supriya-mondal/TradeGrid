package com.tradegrid.api;

import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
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

    private final DefaultInstrumentCatalog catalog;
    private final TradeGridProperties properties;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final Clock clock;

    public InstrumentController(
            DefaultInstrumentCatalog catalog,
            TradeGridProperties properties,
            KiteBrokerAdapter kiteBrokerAdapter,
            Clock clock
    ) {
        this.catalog = catalog;
        this.properties = properties;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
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
        LocalDate targetExpiry = expiry != null
                ? expiry
                : (!availableExpiries.isEmpty() ? availableExpiries.get(0) : null);

        BigDecimal atmStrike = (atmOverride != null && atmOverride.compareTo(BigDecimal.ZERO) > 0)
                ? roundToStep(atmOverride, step)
                : resolveAtmStrike(u, targetExpiry, step);

        BigDecimal halfRange = BigDecimal.valueOf((long) window * step);
        BigDecimal minStrike = atmStrike.subtract(halfRange);
        BigDecimal maxStrike = atmStrike.add(halfRange);

        List<Instrument> filtered = catalog.all().stream()
                .filter(inst -> u.equalsIgnoreCase(inst.underlying()))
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

    private List<LocalDate> availableExpiriesFor(String underlying, LocalDate today) {
        List<LocalDate> allExpiries = catalog.all().stream()
                .filter(inst -> underlying.equalsIgnoreCase(inst.underlying()) && inst.expiry() != null)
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
        List<BigDecimal> strikes = catalog.all().stream()
                .filter(inst -> underlying.equalsIgnoreCase(inst.underlying()))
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
