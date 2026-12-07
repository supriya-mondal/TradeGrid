package com.tradegrid.broker.paper;

import com.tradegrid.api.InstrumentController;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.persistence.PaperPositionRepository;
import com.tradegrid.recovery.StartupReconciler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class PaperPersistedKiteSymbolStartupTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-persisted-kite-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private PaperPositionRepository positionRepository;

    @Autowired
    private StartupReconciler startupReconciler;

    @Autowired
    private InstrumentController instrumentController;

    @BeforeEach
    void setUp() {
        paperBrokerAdapter.clearPositions();
    }

    @Test
    void catalogResolvesWeeklyAndMonthlyFallbackSymbolsWithoutPollutingAll() {
        DefaultInstrumentCatalog isolated = new DefaultInstrumentCatalog();

        Instrument weekly = isolated.resolveOrRegisterFallback("NIFTY26D0825700CE", "NFO", 10944002L).orElseThrow();
        assertThat(weekly.underlying()).isEqualTo("NIFTY");
        assertThat(weekly.strike()).isEqualByComparingTo("25700");
        assertThat(weekly.expiry()).isEqualTo(LocalDate.of(2026, 12, 8));
        assertThat(weekly.optionType()).isEqualTo(OptionType.CE);
        assertThat(weekly.lotSize()).isEqualTo(65);
        assertThat(weekly.token()).isEqualTo(10944002L);
        assertThat(isolated.findBySymbol("NIFTY26D0825700CE")).contains(weekly);
        assertThat(isolated.findByToken(10944002L)).contains(weekly);
        assertThat(isolated.all()).noneMatch(inst -> inst.tradingSymbol().equals("NIFTY26D0825700CE"));

        Instrument monthly = isolated.resolveOrRegisterFallback("NIFTY26DEC26000PE", "NFO", 0L).orElseThrow();
        assertThat(monthly.strike()).isEqualByComparingTo("26000");
        assertThat(monthly.expiry()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(monthly.optionType()).isEqualTo(OptionType.PE);

        Instrument realInst = new Instrument(
                20944002L,
                "NIFTY26D0825700CE",
                Exchange.NFO,
                "NIFTY",
                new BigDecimal("25700"),
                LocalDate.of(2026, 12, 8),
                OptionType.CE,
                65,
                1800,
                new BigDecimal("0.05"),
                new BigDecimal("5000.00"),
                new BigDecimal("0.05")
        );
        isolated.register(realInst);

        assertThat(isolated.findBySymbol("NIFTY26D0825700CE")).contains(realInst);
        assertThat(isolated.findByToken(10944002L)).isEmpty();
        assertThat(isolated.findByToken(20944002L)).contains(realInst);
    }

    @Test
    void startupReconcileHandlesPersistedKitePositionAndSkipsUnresolvableRowWithoutPollutingChain() {
        Instant now = Instant.now();
        positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                "NIFTY26D0825700CE",
                "NFO",
                "NRML",
                10944002L,
                0,
                new BigDecimal("127.90"),
                BigDecimal.ZERO,
                1950,
                1950,
                new BigDecimal("127.90"),
                new BigDecimal("127.90"),
                now
        ));
        positionRepository.upsert(new PaperPositionRepository.PaperPositionRow(
                "RELIANCE",
                "NSE",
                "NRML",
                999999L,
                10,
                new BigDecimal("2500.00"),
                BigDecimal.ZERO,
                10,
                0,
                new BigDecimal("2500.00"),
                BigDecimal.ZERO,
                now
        ));

        startupReconciler.reconcileOnStartup();

        List<BrokerPosition> positions = paperBrokerAdapter.fetchOpenPositions();
        assertThat(positions).extracting(BrokerPosition::tradingSymbol).containsExactly("NIFTY26D0825700CE");

        InstrumentController.UnderlyingInfo nifty = instrumentController.underlyings().stream()
                .filter(u -> "NIFTY".equals(u.underlying()))
                .findFirst()
                .orElseThrow();
        assertThat(nifty.expiries()).isNotEmpty();
        assertThat(nifty.expiries().get(0)).isEqualTo(LocalDate.of(2026, 12, 10));
    }
}
