package com.tradegrid.config;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

public final class MarketHours {

    public static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    public static final LocalTime MARKET_OPEN = LocalTime.of(9, 15);
    public static final LocalTime MARKET_CLOSE = LocalTime.of(15, 45);
    public static final String SCHEDULE_LABEL = "Mon–Fri, 9:15 AM – 3:45 PM IST";

    private MarketHours() {
    }

    public static boolean isMarketOpen(Instant now) {
        if (now == null) {
            return false;
        }
        ZonedDateTime istNow = now.atZone(IST);
        DayOfWeek day = istNow.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        LocalTime time = istNow.toLocalTime();
        return !time.isBefore(MARKET_OPEN) && !time.isAfter(MARKET_CLOSE);
    }
}
