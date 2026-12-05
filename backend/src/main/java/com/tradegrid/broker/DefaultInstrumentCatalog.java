package com.tradegrid.broker;

import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class DefaultInstrumentCatalog {

    private final Map<String, Instrument> bySymbol = new ConcurrentHashMap<>();
    private final Map<Long, Instrument> byToken = new ConcurrentHashMap<>();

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
        bySymbol.put(instrument.tradingSymbol(), instrument);
        byToken.put(instrument.token(), instrument);
    }

    public Optional<Instrument> findBySymbol(String symbol) {
        return Optional.ofNullable(bySymbol.get(symbol));
    }

    public Optional<Instrument> findByToken(long token) {
        return Optional.ofNullable(byToken.get(token));
    }

    public Collection<Instrument> all() {
        return List.copyOf(bySymbol.values());
    }
}
