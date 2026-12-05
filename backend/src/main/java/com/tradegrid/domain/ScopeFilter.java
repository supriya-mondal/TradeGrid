package com.tradegrid.domain;

import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ScopeFilter {

    private static final Set<String> ALLOWED_EXCHANGES = Set.of("NFO", "BFO");
    private static final Set<String> ALLOWED_PRODUCTS = Set.of("NRML", "MIS");
    private static final Set<String> ALLOWED_OPTION_TYPES = Set.of("CE", "PE");

    private final Set<String> allowedUnderlyings;

    @Autowired
    public ScopeFilter(TradeGridProperties properties) {
        this(properties.scope() != null && properties.scope().allowedUnderlyings() != null
                ? Set.copyOf(properties.scope().allowedUnderlyings())
                : Set.copyOf(TradeGridConstants.ALLOWED_UNDERLYINGS));
    }

    public ScopeFilter(Set<String> allowedUnderlyings) {
        this.allowedUnderlyings = allowedUnderlyings.stream()
                .map(s -> s.toUpperCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean isManagedInstrument(String exchange, String product, String underlying, String instrumentType) {
        if (exchange == null || product == null || underlying == null || instrumentType == null) {
            return false;
        }
        return ALLOWED_EXCHANGES.contains(exchange.toUpperCase(Locale.ROOT))
                && ALLOWED_PRODUCTS.contains(product.toUpperCase(Locale.ROOT))
                && ALLOWED_OPTION_TYPES.contains(instrumentType.toUpperCase(Locale.ROOT))
                && allowedUnderlyings.contains(underlying.toUpperCase(Locale.ROOT));
    }

    public boolean isManagedPosition(BrokerPosition position) {
        if (position == null || position.instrument() == null) {
            return false;
        }
        Instrument inst = position.instrument();
        return isManagedInstrument(
                position.exchange(),
                position.product(),
                inst.underlying(),
                inst.optionType() != null ? inst.optionType().name() : null
        );
    }
}
