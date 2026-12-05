package com.tradegrid.api;

import org.junit.jupiter.api.Test;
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

import static org.assertj.core.api.Assertions.assertThat;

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
