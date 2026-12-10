package com.tradegrid.execution.bucket;

import java.math.BigDecimal;
import java.math.RoundingMode;

public record BucketPriceTrigger(
        String underlying,
        TriggerConditionType condition,
        BigDecimal thresholdPrice,
        BigDecimal rangeMin,
        BigDecimal rangeMax,
        long sustainDurationMs
) {

    public boolean matches(BigDecimal price) {
        if (price == null || condition == null) {
            return false;
        }
        return switch (condition) {
            case ABOVE_OR_EQUAL -> thresholdPrice != null && price.compareTo(thresholdPrice) >= 0;
            case BELOW_OR_EQUAL -> thresholdPrice != null && price.compareTo(thresholdPrice) <= 0;
            case IN_RANGE -> rangeMin != null && rangeMax != null
                    && price.compareTo(rangeMin) >= 0
                    && price.compareTo(rangeMax) <= 0;
        };
    }

    public String describe() {
        String name = underlying != null ? underlying : "";
        String condPart = switch (condition) {
            case ABOVE_OR_EQUAL -> name + " ≥ " + formatPrice(thresholdPrice);
            case BELOW_OR_EQUAL -> name + " ≤ " + formatPrice(thresholdPrice);
            case IN_RANGE -> name + " " + formatPrice(rangeMin) + " – " + formatPrice(rangeMax);
        };
        if (sustainDurationMs <= 0) {
            return condPart + " (instant)";
        }
        return condPart + " for " + formatDuration(sustainDurationMs);
    }

    public static String formatDuration(long ms) {
        if (ms <= 0) {
            return "0s";
        }
        if (ms < 1000) {
            return ms + "ms";
        }
        long totalSeconds = ms / 1000;
        long minutes = totalSeconds / 60;
        long seconds = totalSeconds % 60;
        if (minutes > 0 && seconds > 0) {
            return minutes + "m " + seconds + "s";
        }
        if (minutes > 0) {
            return minutes + "m";
        }
        return seconds + "s";
    }

    private static String formatPrice(BigDecimal price) {
        return price != null ? price.setScale(2, RoundingMode.HALF_UP).toPlainString() : "0.00";
    }
}
