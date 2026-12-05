package com.tradegrid.api;

import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.config.MarketHours;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FeedAndTradingModeTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-feed-mode-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private BrokerRouter brokerRouter;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetModes() {
        brokerRouter.setMode(ExecutionMode.PAPER);
        brokerRouter.setFeedSource(FeedSource.SIMULATOR);
    }

    @Test
    void enforcesWeekdayNineFifteenToThreeFortyFiveIstMarketHours() {
        // Mon 09:15 IST -> OPEN
        assertThat(MarketHours.isMarketOpen(
                ZonedDateTime.of(2026, 12, 7, 9, 15, 0, 0, MarketHours.IST).toInstant())).isTrue();
        // Fri 15:45 IST -> OPEN
        assertThat(MarketHours.isMarketOpen(
                ZonedDateTime.of(2026, 12, 11, 15, 45, 0, 0, MarketHours.IST).toInstant())).isTrue();
        // Mon 09:14 IST -> CLOSED
        assertThat(MarketHours.isMarketOpen(
                ZonedDateTime.of(2026, 12, 7, 9, 14, 59, 0, MarketHours.IST).toInstant())).isFalse();
        // Fri 15:46 IST -> CLOSED
        assertThat(MarketHours.isMarketOpen(
                ZonedDateTime.of(2026, 12, 11, 15, 46, 0, 0, MarketHours.IST).toInstant())).isFalse();
        // Sat 12:00 IST -> CLOSED
        assertThat(MarketHours.isMarketOpen(
                ZonedDateTime.of(2026, 12, 5, 12, 0, 0, 0, MarketHours.IST).toInstant())).isFalse();
        // Sun 12:00 IST -> CLOSED
        assertThat(MarketHours.isMarketOpen(
                ZonedDateTime.of(2026, 12, 6, 12, 0, 0, 0, MarketHours.IST).toInstant())).isFalse();
    }

    @Test
    void allowsPaperWithBothFeedsAndBlocksLiveTradeWhenSimulatorOn() throws Exception {
        // Live Trade rejected while Simulator is ON
        HttpResponse<String> liveRejected = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/session/mode"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"LIVE\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(liveRejected.statusCode()).isGreaterThanOrEqualTo(400);

        // Paper Trade + Live Feed allowed
        HttpResponse<String> feedResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/session/feed"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"feedSource\":\"LIVE_FEED\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(feedResp.statusCode()).isEqualTo(200);
        JsonNode feedJson = objectMapper.readTree(feedResp.body());
        assertThat(feedJson.path("feedSource").asText()).isEqualTo("LIVE_FEED");
        assertThat(feedJson.path("mode").asText()).isEqualTo("PAPER");

        // Update Simulator speed & movement settings live
        HttpResponse<String> simResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/paper/sim-settings"))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"tickIntervalMs\":2000,\"maxTickStep\":1}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(simResp.statusCode()).isEqualTo(200);
        JsonNode simJson = objectMapper.readTree(simResp.body());
        assertThat(simJson.path("tickIntervalMs").asLong()).isEqualTo(2000L);
        assertThat(simJson.path("maxTickStep").asInt()).isEqualTo(1);
    }
}
