package com.tradegrid.broker;

import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.Month;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class DefaultInstrumentCatalog {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final List<String> UNDERLYING_PREFIXES =
            List.of("MIDCPNIFTY", "BANKNIFTY", "FINNIFTY", "NIFTY", "SENSEX", "BANKEX");
    private static final Pattern WEEKLY_OPTION_PATTERN =
            Pattern.compile("^(\\d{2})([1-9OND])(\\d{2})(\\d{3,})$");
    private static final Pattern MONTHLY_OPTION_PATTERN =
            Pattern.compile("^(\\d{2})(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)(\\d+)$");
    private static final Pattern SYNTHETIC_STRIKE_PATTERN =
            Pattern.compile("^(\\d+)$");

    private final Map<String, Instrument> bySymbol = new ConcurrentHashMap<>();
    private final Map<Long, Instrument> byToken = new ConcurrentHashMap<>();
    private final Map<String, Instrument> fallbackBySymbol = new ConcurrentHashMap<>();
    private final Map<Long, Instrument> fallbackByToken = new ConcurrentHashMap<>();
    private final Set<String> defaultSymbols = ConcurrentHashMap.newKeySet();
    private final Set<String> liveSymbols = ConcurrentHashMap.newKeySet();

    public DefaultInstrumentCatalog() {
        LocalDate niftyExpiry = LocalDate.of(2026, 12, 10);
        LocalDate bankNiftyExpiry = LocalDate.of(2026, 12, 30);
        LocalDate sensexExpiry = LocalDate.of(2026, 12, 11);

        List<Instrument> defaults = List.of(
                inst(100001L, "NIFTY26000CE", Exchange.NFO, "NIFTY", 26000, niftyExpiry, OptionType.CE),
                inst(100002L, "NIFTY27000CE", Exchange.NFO, "NIFTY", 27000, niftyExpiry, OptionType.CE),
                inst(100003L, "NIFTY25500PE", Exchange.NFO, "NIFTY", 25500, niftyExpiry, OptionType.PE),
                inst(100004L, "NIFTY24500PE", Exchange.NFO, "NIFTY", 24500, niftyExpiry, OptionType.PE),
                inst(100005L, "NIFTY26500CE", Exchange.NFO, "NIFTY", 26500, niftyExpiry, OptionType.CE),
                inst(100006L, "NIFTY25000PE", Exchange.NFO, "NIFTY", 25000, niftyExpiry, OptionType.PE),
                inst(200001L, "BANKNIFTY54000CE", Exchange.NFO, "BANKNIFTY", 54000, bankNiftyExpiry, OptionType.CE),
                inst(200002L, "BANKNIFTY55000CE", Exchange.NFO, "BANKNIFTY", 55000, bankNiftyExpiry, OptionType.CE),
                inst(200003L, "BANKNIFTY53000PE", Exchange.NFO, "BANKNIFTY", 53000, bankNiftyExpiry, OptionType.PE),
                inst(300001L, "FINNIFTY25000CE", Exchange.NFO, "FINNIFTY", 25000, bankNiftyExpiry, OptionType.CE),
                inst(400001L, "MIDCPNIFTY13000CE", Exchange.NFO, "MIDCPNIFTY", 13000, bankNiftyExpiry, OptionType.CE),
                inst(500001L, "SENSEX82000CE", Exchange.BFO, "SENSEX", 82000, sensexExpiry, OptionType.CE),
                inst(500002L, "SENSEX83000CE", Exchange.BFO, "SENSEX", 83000, sensexExpiry, OptionType.CE),
                inst(600001L, "BANKEX60000CE", Exchange.BFO, "BANKEX", 60000, bankNiftyExpiry, OptionType.CE)
        );
        defaults.forEach(this::register);

        // Pre-populate +-20 strike paper option chains around ATM using TradeGridConstants chart
        int window = TradeGridConstants.DEFAULT_STRIKES_AROUND_ATM;
        registerChain(110000L, TradeGridConstants.specFor("NIFTY"), niftyExpiry, window);
        registerChain(210000L, TradeGridConstants.specFor("BANKNIFTY"), bankNiftyExpiry, window);
        registerChain(510000L, TradeGridConstants.specFor("SENSEX"), sensexExpiry, window);
        defaultSymbols.addAll(bySymbol.keySet());
    }

    private void registerChain(
            long tokenBase,
            TradeGridConstants.IndexDerivativeSpec spec,
            LocalDate expiry,
            int count
    ) {
        if (spec == null) {
            return;
        }
        long nextToken = tokenBase;
        for (int i = -count; i <= count; i++) {
            int strike = spec.defaultPaperAtm() + i * spec.strikeStep();
            for (OptionType type : OptionType.values()) {
                String symbol = spec.underlying() + strike + type.name();
                if (!bySymbol.containsKey(symbol)) {
                    register(inst(
                            nextToken++, symbol, spec.exchange(), spec.underlying(),
                            strike, expiry, type, spec.lotSize(), spec.freezeLimit()
                    ));
                }
            }
        }
    }

    private static Instrument inst(
            long token,
            String symbol,
            Exchange exchange,
            String underlying,
            int strike,
            LocalDate expiry,
            OptionType optionType
    ) {
        return inst(
                token,
                symbol,
                exchange,
                underlying,
                strike,
                expiry,
                optionType,
                TradeGridConstants.lotSizeFor(underlying),
                TradeGridConstants.freezeLimitFor(underlying)
        );
    }

    private static Instrument inst(
            long token,
            String symbol,
            Exchange exchange,
            String underlying,
            int strike,
            LocalDate expiry,
            OptionType optionType,
            int lotSize,
            int freezeQty
    ) {
        return new Instrument(
                token,
                symbol,
                exchange,
                underlying,
                BigDecimal.valueOf(strike),
                expiry,
                optionType,
                lotSize,
                freezeQty,
                TradeGridConstants.TICK_SIZE,
                TradeGridConstants.DEFAULT_UPPER_CIRCUIT,
                TradeGridConstants.DEFAULT_LOWER_CIRCUIT
        );
    }

    public void register(Instrument instrument) {
        if (instrument == null) {
            return;
        }
        Instrument oldFallback = fallbackBySymbol.remove(instrument.tradingSymbol());
        if (oldFallback != null) {
            fallbackByToken.remove(oldFallback.token(), oldFallback);
        }
        Instrument oldPrimary = bySymbol.put(instrument.tradingSymbol(), instrument);
        if (oldPrimary != null && oldPrimary.token() != instrument.token()) {
            byToken.remove(oldPrimary.token(), oldPrimary);
        }
        byToken.put(instrument.token(), instrument);
    }

    public void registerLive(Instrument instrument) {
        if (instrument == null) {
            return;
        }
        register(instrument);
        liveSymbols.add(instrument.tradingSymbol());
    }

    public void clearLiveInstruments() {
        liveSymbols.clear();
        for (Map.Entry<String, Instrument> entry : List.copyOf(bySymbol.entrySet())) {
            if (!defaultSymbols.contains(entry.getKey())) {
                bySymbol.remove(entry.getKey(), entry.getValue());
                byToken.remove(entry.getValue().token(), entry.getValue());
            }
        }
    }

    public boolean hasLiveInstruments(String underlying, Exchange expectedExchange) {
        if (underlying == null || underlying.isBlank() || liveSymbols.isEmpty()) {
            return false;
        }
        for (String sym : liveSymbols) {
            Instrument inst = bySymbol.get(sym);
            if (inst != null
                    && underlying.equalsIgnoreCase(inst.underlying())
                    && (expectedExchange == null || inst.exchange() == expectedExchange)) {
                return true;
            }
        }
        return false;
    }

    public List<Instrument> instrumentsForUnderlying(String underlying, Exchange expectedExchange, boolean preferLive) {
        if (underlying == null || underlying.isBlank()) {
            return List.of();
        }
        boolean useLiveOnly = preferLive && hasLiveInstruments(underlying, expectedExchange);
        return bySymbol.values().stream()
                .filter(inst -> underlying.equalsIgnoreCase(inst.underlying()))
                .filter(inst -> expectedExchange == null || inst.exchange() == expectedExchange)
                .filter(inst -> !useLiveOnly || liveSymbols.contains(inst.tradingSymbol()))
                .toList();
    }

    public Optional<Instrument> findBySymbol(String symbol) {
        if (symbol == null) {
            return Optional.empty();
        }
        Instrument primary = bySymbol.get(symbol);
        return primary != null ? Optional.of(primary) : Optional.ofNullable(fallbackBySymbol.get(symbol));
    }

    public Optional<Instrument> findByToken(long token) {
        Instrument primary = byToken.get(token);
        return primary != null ? Optional.of(primary) : Optional.ofNullable(fallbackByToken.get(token));
    }

    public Optional<Instrument> resolveOrRegisterFallback(String symbol, String exchangeStr, long token) {
        if (symbol == null || symbol.isBlank()) {
            return Optional.empty();
        }
        Instrument primary = bySymbol.get(symbol);
        if (primary != null) {
            return Optional.of(primary);
        }
        Instrument existingFallback = fallbackBySymbol.get(symbol);
        if (existingFallback != null) {
            if (token > 0 && existingFallback.token() != token) {
                Instrument updated = new Instrument(
                        token,
                        existingFallback.tradingSymbol(),
                        existingFallback.exchange(),
                        existingFallback.underlying(),
                        existingFallback.strike(),
                        existingFallback.expiry(),
                        existingFallback.optionType(),
                        existingFallback.lotSize(),
                        existingFallback.freezeQty(),
                        existingFallback.tickSize(),
                        existingFallback.upperCircuit(),
                        existingFallback.lowerCircuit()
                );
                fallbackByToken.remove(existingFallback.token(), existingFallback);
                fallbackBySymbol.put(updated.tradingSymbol(), updated);
                fallbackByToken.put(updated.token(), updated);
                return Optional.of(updated);
            }
            return Optional.of(existingFallback);
        }

        String upperSymbol = symbol.trim().toUpperCase(Locale.ROOT);
        String upperExchange = exchangeStr != null ? exchangeStr.trim().toUpperCase(Locale.ROOT) : "";
        if ((!"NFO".equals(upperExchange) && !"BFO".equals(upperExchange))
                || (!upperSymbol.endsWith("CE") && !upperSymbol.endsWith("PE"))) {
            return Optional.empty();
        }

        String underlying = extractUnderlying(upperSymbol);
        if (underlying == null) {
            return Optional.empty();
        }

        OptionType optionType = upperSymbol.endsWith("CE") ? OptionType.CE : OptionType.PE;
        String middle = upperSymbol.substring(underlying.length(), upperSymbol.length() - 2);
        ParsedContract parsed = parseContract(middle);
        long effectiveToken = token > 0
                ? token
                : 900_000_000L + (Math.abs((long) upperSymbol.hashCode()) % 99_999_999L);

        Instrument dynamic = inst(
                effectiveToken,
                upperSymbol,
                Exchange.valueOf(upperExchange),
                underlying,
                parsed.strike(),
                parsed.expiry(),
                optionType,
                TradeGridConstants.lotSizeFor(underlying),
                TradeGridConstants.freezeLimitFor(underlying)
        );
        fallbackBySymbol.put(dynamic.tradingSymbol(), dynamic);
        fallbackByToken.put(dynamic.token(), dynamic);
        return Optional.of(dynamic);
    }

    private static Instrument inst(
            long token,
            String symbol,
            Exchange exchange,
            String underlying,
            BigDecimal strike,
            LocalDate expiry,
            OptionType optionType,
            int lotSize,
            int freezeQty
    ) {
        return new Instrument(
                token,
                symbol,
                exchange,
                underlying,
                strike,
                expiry,
                optionType,
                lotSize,
                freezeQty,
                TradeGridConstants.TICK_SIZE,
                TradeGridConstants.DEFAULT_UPPER_CIRCUIT,
                TradeGridConstants.DEFAULT_LOWER_CIRCUIT
        );
    }

    private static String extractUnderlying(String upperSymbol) {
        for (String prefix : UNDERLYING_PREFIXES) {
            if (upperSymbol.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    private static ParsedContract parseContract(String middle) {
        LocalDate fallbackExpiry = LocalDate.now(IST).plusDays(7);
        Matcher weekly = WEEKLY_OPTION_PATTERN.matcher(middle);
        if (weekly.matches()) {
            int year = 2000 + Integer.parseInt(weekly.group(1));
            int month = parseWeeklyMonth(weekly.group(2));
            int day = Integer.parseInt(weekly.group(3));
            BigDecimal strike = new BigDecimal(weekly.group(4));
            try {
                return new ParsedContract(strike, LocalDate.of(year, month, day));
            } catch (DateTimeException ignored) {
                return new ParsedContract(strike, fallbackExpiry);
            }
        }

        Matcher monthly = MONTHLY_OPTION_PATTERN.matcher(middle);
        if (monthly.matches()) {
            int year = 2000 + Integer.parseInt(monthly.group(1));
            int month = parseMonthlyCode(monthly.group(2));
            BigDecimal strike = new BigDecimal(monthly.group(3));
            return new ParsedContract(strike, YearMonth.of(year, month).atEndOfMonth());
        }

        Matcher synthetic = SYNTHETIC_STRIKE_PATTERN.matcher(middle);
        if (synthetic.matches()) {
            return new ParsedContract(new BigDecimal(synthetic.group(1)), fallbackExpiry);
        }

        return new ParsedContract(BigDecimal.ZERO, fallbackExpiry);
    }

    private static int parseWeeklyMonth(String code) {
        return switch (code) {
            case "O" -> 10;
            case "N" -> 11;
            case "D" -> 12;
            default -> Integer.parseInt(code);
        };
    }

    private static int parseMonthlyCode(String code) {
        return switch (code) {
            case "JAN" -> Month.JANUARY.getValue();
            case "FEB" -> Month.FEBRUARY.getValue();
            case "MAR" -> Month.MARCH.getValue();
            case "APR" -> Month.APRIL.getValue();
            case "MAY" -> Month.MAY.getValue();
            case "JUN" -> Month.JUNE.getValue();
            case "JUL" -> Month.JULY.getValue();
            case "AUG" -> Month.AUGUST.getValue();
            case "SEP" -> Month.SEPTEMBER.getValue();
            case "OCT" -> Month.OCTOBER.getValue();
            case "NOV" -> Month.NOVEMBER.getValue();
            case "DEC" -> Month.DECEMBER.getValue();
            default -> 1;
        };
    }

    private record ParsedContract(BigDecimal strike, LocalDate expiry) {
    }

    public Collection<Instrument> all() {
        return List.copyOf(bySymbol.values());
    }
}
