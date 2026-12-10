package com.tradegrid.config;

import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Central non-secret operational constants and Index Derivatives Lot Size / Freeze Limit Chart.
 * Update this single file whenever NSE/BSE revises index lot sizes, freeze limits, or runtime timings.
 * Only environment-specific secrets (e.g. Kite API credentials) belong in application.yml / env vars.
 */
public final class TradeGridConstants {

    public record IndexDerivativeSpec(
            String underlying,
            Exchange exchange,
            int lotSize,
            int freezeLimit,
            int strikeStep,
            String kiteSpotSymbol,
            int defaultPaperAtm
    ) {
        /** Maximum whole lots permitted in a single API order call without exceeding the exchange freeze limit. */
        public int maxLotsPerOrder() {
            return Math.max(1, freezeLimit / Math.max(1, lotSize));
        }

        /** Maximum exact quantity (lot-multiple) permitted in a single API order call. */
        public int maxOrderQty() {
            return maxLotsPerOrder() * Math.max(1, lotSize);
        }
    }

    /**
     * INDEX DERIVATIVES LOT SIZE & FREEZE LIMIT CHART (As of Dec 2026)
     * ---------------------------------------------------------------------------
     * Index      | Exchange | Lot Size | Freeze Limit | Max Lots/Order | Max Qty
     * ---------------------------------------------------------------------------
     * NIFTY      | NFO/NSE  | 65       | 1,800        | 27 lots        | 1,755
     * BANKNIFTY  | NFO/NSE  | 30       | 600          | 20 lots        | 600
     * SENSEX     | BFO/BSE  | 20       | 1,000        | 50 lots        | 1,000
     * ---------------------------------------------------------------------------
     */
    public static final Map<String, IndexDerivativeSpec> INDEX_SPECS;

    static {
        Map<String, IndexDerivativeSpec> specs = new LinkedHashMap<>();
        specs.put("NIFTY", new IndexDerivativeSpec(
                "NIFTY", Exchange.NFO, 65, 1800, 50, "NSE:NIFTY 50", 26000
        ));
        specs.put("BANKNIFTY", new IndexDerivativeSpec(
                "BANKNIFTY", Exchange.NFO, 30, 600, 100, "NSE:NIFTY BANK", 54000
        ));
        specs.put("SENSEX", new IndexDerivativeSpec(
                "SENSEX", Exchange.BFO, 20, 1000, 100, "BSE:SENSEX", 82000
        ));
        INDEX_SPECS = Collections.unmodifiableMap(specs);
    }

    public record IndexTickerSpec(
            String spotSymbol,
            String label,
            BigDecimal basePrice
    ) {
    }

    public static final List<IndexTickerSpec> INDEX_TICKERS = List.of(
            new IndexTickerSpec("NSE:NIFTY 50", "NIFTY 50", new BigDecimal("26000.00")),
            new IndexTickerSpec("BSE:SENSEX", "SENSEX", new BigDecimal("82000.00")),
            new IndexTickerSpec("NSE:NIFTY BANK", "BANKNIFTY", new BigDecimal("54000.00")),
            new IndexTickerSpec("NSE:INDIA VIX", "INDIA VIX", new BigDecimal("14.20"))
    );

    public static final List<String> ALLOWED_UNDERLYINGS = List.copyOf(INDEX_SPECS.keySet());

    // Execution & Broker Defaults
    public static final ExecutionMode DEFAULT_EXECUTION_MODE = ExecutionMode.PAPER;
    public static final int BROKER_MAX_OPS_PER_SECOND = 10;
    public static final int MAX_DEPTH_LEVELS = 5;

    // Tick & Circuit Defaults
    public static final BigDecimal TICK_SIZE = new BigDecimal("0.05");
    public static final BigDecimal DEFAULT_UPPER_CIRCUIT = new BigDecimal("5000.00");
    public static final BigDecimal DEFAULT_LOWER_CIRCUIT = new BigDecimal("0.05");

    // MTM, Stream & Risk Evaluation Timings (ms)
    public static final long MTM_STALE_THRESHOLD_MS = 3000L;
    public static final long MTM_WATCHDOG_INTERVAL_MS = 500L;
    public static final long STREAM_COALESCE_INTERVAL_MS = 200L;
    public static final long PAPER_SYNTHETIC_TICK_INTERVAL_MS = 500L;
    public static final long RISK_EVAL_INTERVAL_MS = 100L;
    public static final long LIVE_POSITION_SYNC_INTERVAL_MS = 5000L;

    // Option Chain Picker & Spot Cache
    public static final int DEFAULT_STRIKES_AROUND_ATM = 20;
    public static final int MAX_STRIKES_AROUND_ATM = 50;
    public static final long SPOT_LTP_CACHE_SECONDS = 30L;
    public static final long INDEX_TICKER_REFRESH_MS = 2000L;

    // Audit Log Retention
    public static final long AUDIT_RETENTION_DAYS = 7L;

    // Sequential Entry Bucket Execution Defaults
    public static final int BUCKET_MAX_SELL_RETRIES = 3;
    public static final long BUCKET_SELL_RETRY_BACKOFF_MS = 500L;
    public static final long BUCKET_POLL_INTERVAL_MS = 50L;
    public static final long BUCKET_TRIGGER_EVAL_INTERVAL_MS = 200L;
    public static final long INDEX_TRIGGER_STALE_THRESHOLD_MS = 15_000L;
    public static final long MAX_TRIGGER_SUSTAIN_MS = 86_400_000L;

    private TradeGridConstants() {
    }

    public static IndexDerivativeSpec specFor(String underlying) {
        if (underlying == null || underlying.isBlank()) {
            return null;
        }
        return INDEX_SPECS.get(underlying.trim().toUpperCase(Locale.ROOT));
    }

    public static int lotSizeFor(String underlying) {
        IndexDerivativeSpec spec = specFor(underlying);
        if (spec != null) {
            return spec.lotSize();
        }
        return switch (normalize(underlying)) {
            case "FINNIFTY" -> 65;
            case "MIDCPNIFTY" -> 120;
            case "BANKEX" -> 30;
            default -> 1;
        };
    }

    public static int freezeLimitFor(String underlying) {
        IndexDerivativeSpec spec = specFor(underlying);
        if (spec != null) {
            return spec.freezeLimit();
        }
        return switch (normalize(underlying)) {
            case "FINNIFTY" -> 1800;
            case "MIDCPNIFTY" -> 2800;
            case "BANKEX" -> 900;
            default -> 600;
        };
    }

    public static int maxLotsPerOrderFor(String underlying) {
        int lotSize = Math.max(1, lotSizeFor(underlying));
        int freezeLimit = Math.max(lotSize, freezeLimitFor(underlying));
        return Math.max(1, freezeLimit / lotSize);
    }

    public static int maxOrderQtyFor(String underlying) {
        return maxLotsPerOrderFor(underlying) * Math.max(1, lotSizeFor(underlying));
    }

    public static int maxOrderQty(int lotSize, int freezeLimit) {
        int safeLot = Math.max(1, lotSize);
        int safeFreeze = Math.max(safeLot, freezeLimit);
        int maxLots = Math.max(1, safeFreeze / safeLot);
        return maxLots * safeLot;
    }

    public static int strikeStepFor(String underlying) {
        IndexDerivativeSpec spec = specFor(underlying);
        if (spec != null) {
            return spec.strikeStep();
        }
        return switch (normalize(underlying)) {
            case "BANKNIFTY", "SENSEX", "BANKEX" -> 100;
            case "MIDCPNIFTY" -> 25;
            default -> 50;
        };
    }

    public static String spotSymbolFor(String underlying) {
        IndexDerivativeSpec spec = specFor(underlying);
        if (spec != null) {
            return spec.kiteSpotSymbol();
        }
        return switch (normalize(underlying)) {
            case "FINNIFTY" -> "NSE:NIFTY FIN SERVICE";
            case "MIDCPNIFTY" -> "NSE:NIFTY MID SELECT";
            case "BANKEX" -> "BSE:BANKEX";
            default -> null;
        };
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }
}
