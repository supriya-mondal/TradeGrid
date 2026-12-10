package com.tradegrid.api;

import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.mtm.RealMtmEngine;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InstrumentChainTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-chain-test-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void returnsConfiguredUnderlyingsWithStrikeSteps() throws Exception {
        JsonNode underlyings = getJson("/api/v1/instruments/underlyings");
        assertThat(underlyings.isArray()).isTrue();
        assertThat(underlyings.size()).isGreaterThanOrEqualTo(3);

        JsonNode nifty = findByUnderlying(underlyings, "NIFTY");
        assertThat(nifty.path("strikeStep").asInt()).isEqualTo(50);
        assertThat(nifty.path("expiries").size()).isGreaterThanOrEqualTo(1);

        JsonNode bankNifty = findByUnderlying(underlyings, "BANKNIFTY");
        assertThat(bankNifty.path("strikeStep").asInt()).isEqualTo(100);

        JsonNode sensex = findByUnderlying(underlyings, "SENSEX");
        assertThat(sensex.path("strikeStep").asInt()).isEqualTo(100);
    }

    @Test
    void filtersNiftyChainToTwentyStrikesUpAndDownFromAtm() throws Exception {
        JsonNode chain = getJson("/api/v1/instruments/chain?underlying=NIFTY&strikesAroundAtm=20&atmOverride=26000");
        assertThat(chain.path("underlying").asText()).isEqualTo("NIFTY");
        assertThat(chain.path("strikeStep").asInt()).isEqualTo(50);
        assertThat(new BigDecimal(chain.path("atmStrike").asText())).isEqualByComparingTo("26000");

        JsonNode instruments = chain.path("instruments");
        assertThat(instruments.size()).isEqualTo(82); // 41 strikes * (CE + PE)
        for (JsonNode inst : instruments) {
            assertThat(inst.path("underlying").asText()).isEqualTo("NIFTY");
            BigDecimal strike = new BigDecimal(inst.path("strike").asText());
            assertThat(strike).isBetween(new BigDecimal("25000"), new BigDecimal("27000"));
        }
    }

    @Test
    void filtersSensexChainToTwentyStrikesUpAndDownWithHundredPointStep() throws Exception {
        JsonNode chain = getJson("/api/v1/instruments/chain?underlying=SENSEX&strikesAroundAtm=20&atmOverride=82000");
        assertThat(chain.path("underlying").asText()).isEqualTo("SENSEX");
        assertThat(chain.path("strikeStep").asInt()).isEqualTo(100);

        JsonNode instruments = chain.path("instruments");
        assertThat(instruments.size()).isEqualTo(82);
        for (JsonNode inst : instruments) {
            assertThat(inst.path("underlying").asText()).isEqualTo("SENSEX");
            BigDecimal strike = new BigDecimal(inst.path("strike").asText());
            assertThat(strike).isBetween(new BigDecimal("80000"), new BigDecimal("84000"));
        }
    }

    @Test
    void mismatchedExpiryForUnderlyingFallsBackToValidExpiry() throws Exception {
        // 2026-12-11 is SENSEX expiry, not NIFTY's
        JsonNode chain = getJson("/api/v1/instruments/chain?underlying=NIFTY&expiry=2026-12-11&atmOverride=26000");
        assertThat(chain.path("underlying").asText()).isEqualTo("NIFTY");
        assertThat(chain.path("expiry").asText()).isEqualTo("2026-12-10");
        assertThat(chain.path("availableExpiries").toString()).contains("2026-12-10");
        assertThat(chain.path("availableExpiries").toString()).doesNotContain("2026-12-11");
        assertThat(chain.path("instruments").size()).isGreaterThan(0);
    }

    @Test
    void liveKiteInstrumentsExcludeSyntheticAndCrossExchangeExpiries() {
        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        KiteBrokerAdapter kite = Mockito.mock(KiteBrokerAdapter.class);
        when(kite.isConnected()).thenReturn(true);
        when(kite.fetchUnderlyingSpotLtp("NIFTY")).thenReturn(Optional.of(new BigDecimal("26000")));
        when(kite.fetchUnderlyingSpotLtp("SENSEX")).thenReturn(Optional.of(new BigDecimal("82000")));

        LocalDate niftyLiveExpiry = LocalDate.of(2026, 12, 15);
        LocalDate sensexLiveExpiry = LocalDate.of(2026, 12, 17);

        catalog.registerLive(new Instrument(
                900001L, "NIFTY26D1526000CE", Exchange.NFO, "NIFTY",
                new BigDecimal("26000"), niftyLiveExpiry, OptionType.CE, 65, 1800,
                TradeGridConstants.TICK_SIZE, TradeGridConstants.DEFAULT_UPPER_CIRCUIT, TradeGridConstants.DEFAULT_LOWER_CIRCUIT
        ));
        catalog.registerLive(new Instrument(
                900002L, "SENSEX26D1782000CE", Exchange.BFO, "SENSEX",
                new BigDecimal("82000"), sensexLiveExpiry, OptionType.CE, 20, 1000,
                TradeGridConstants.TICK_SIZE, TradeGridConstants.DEFAULT_UPPER_CIRCUIT, TradeGridConstants.DEFAULT_LOWER_CIRCUIT
        ));

        InstrumentController controller = new InstrumentController(
                catalog,
                new TradeGridProperties(null, null, null, null, null, null, null),
                kite,
                Mockito.mock(RealMtmEngine.class),
                Mockito.mock(BrokerRouter.class),
                Mockito.mock(PaperBrokerAdapter.class),
                Clock.fixed(Instant.parse("2026-12-10T04:00:00Z"), ZoneOffset.UTC)
        );

        List<InstrumentController.UnderlyingInfo> underlyings = controller.underlyings();
        InstrumentController.UnderlyingInfo nifty = underlyings.stream()
                .filter(u -> "NIFTY".equals(u.underlying()))
                .findFirst()
                .orElseThrow();
        InstrumentController.UnderlyingInfo sensex = underlyings.stream()
                .filter(u -> "SENSEX".equals(u.underlying()))
                .findFirst()
                .orElseThrow();

        assertThat(nifty.expiries()).containsExactly(niftyLiveExpiry);
        assertThat(sensex.expiries()).containsExactly(sensexLiveExpiry);

        catalog.clearLiveInstruments();
        when(kite.isConnected()).thenReturn(false);
        InstrumentController.UnderlyingInfo niftyAfterLogout = controller.underlyings().stream()
                .filter(u -> "NIFTY".equals(u.underlying()))
                .findFirst()
                .orElseThrow();
        assertThat(niftyAfterLogout.expiries()).contains(LocalDate.of(2026, 12, 10));
    }

    private JsonNode getJson(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readTree(resp.body());
    }

    private static JsonNode findByUnderlying(JsonNode array, String name) {
        for (JsonNode node : array) {
            if (name.equals(node.path("underlying").asText())) {
                return node;
            }
        }
        throw new AssertionError("Missing underlying: " + name);
    }
}
