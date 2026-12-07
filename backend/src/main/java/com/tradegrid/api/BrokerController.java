package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.bucket.EntryBucketOrchestrator;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.RealMtmEngine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/broker")
public class BrokerController {

    private static final String CALLBACK_PATH = "/api/v1/broker/auth/kite/callback";

    public record ExchangeRequestTokenBody(
            @NotBlank String requestToken,
            Boolean switchToLive
    ) {
    }

    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final BrokerRouter brokerRouter;
    private final RealMtmEngine realMtmEngine;
    private final MarketIndexService marketIndexService;
    private final EntryBucketOrchestrator entryBucketOrchestrator;
    private final AuditService auditService;
    private final TradeGridProperties properties;
    private final ObjectMapper objectMapper;

    public BrokerController(
            KiteBrokerAdapter kiteBrokerAdapter,
            BrokerRouter brokerRouter,
            RealMtmEngine realMtmEngine,
            MarketIndexService marketIndexService,
            EntryBucketOrchestrator entryBucketOrchestrator,
            AuditService auditService,
            TradeGridProperties properties,
            ObjectMapper objectMapper
    ) {
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.brokerRouter = brokerRouter;
        this.realMtmEngine = realMtmEngine;
        this.marketIndexService = marketIndexService;
        this.entryBucketOrchestrator = entryBucketOrchestrator;
        this.auditService = auditService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/auth/kite/login-url")
    public Map<String, Object> loginUrl() {
        boolean configured = kiteBrokerAdapter.isConfigured();
        return Map.of(
                "configured", configured,
                "loginUrl", configured ? kiteBrokerAdapter.buildLoginUrl() : "",
                "callbackPath", CALLBACK_PATH
        );
    }

    @GetMapping("/auth/kite/callback")
    public ResponseEntity<Void> callback(
            @RequestParam(name = "request_token", required = false) String requestToken,
            @RequestParam(name = "status", required = false) String status
    ) {
        String frontendBase = frontendRedirectBase();
        if (!"success".equalsIgnoreCase(status) || requestToken == null || requestToken.isBlank()) {
            auditService.log(AuditSeverity.WARN, "BROKER_AUTH", "Kite login cancelled or failed (status=" + status + ")");
            URI errorUri = UriComponentsBuilder.fromUriString(frontendBase)
                    .queryParam("kite_auth", "error")
                    .queryParam("reason", status != null ? status : "missing_request_token")
                    .build()
                    .toUri();
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, errorUri.toString()).build();
        }

        try {
            String userId = kiteBrokerAdapter.completeLoginWithRequestToken(requestToken);
            auditService.log(AuditSeverity.INFO, "BROKER_AUTH", "Kite Connect authenticated for user " + userId);
            realMtmEngine.markDirty();
            marketIndexService.refreshOnce();

            URI successUri = UriComponentsBuilder.fromUriString(frontendBase)
                    .queryParam("kite_auth", "success")
                    .queryParam("user", userId)
                    .build()
                    .toUri();
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, successUri.toString()).build();
        } catch (Exception e) {
            auditService.log(AuditSeverity.ERROR, "BROKER_AUTH", "Kite callback exchange failed: " + e.getMessage());
            URI errorUri = UriComponentsBuilder.fromUriString(frontendBase)
                    .queryParam("kite_auth", "error")
                    .queryParam("reason", e.getMessage() != null ? e.getMessage() : "exchange_failed")
                    .build()
                    .toUri();
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, errorUri.toString()).build();
        }
    }

    @PostMapping("/auth/kite/exchange")
    public Map<String, Object> exchangeRequestToken(@Valid @RequestBody ExchangeRequestTokenBody body) {
        String userId = kiteBrokerAdapter.completeLoginWithRequestToken(body.requestToken());
        auditService.log(AuditSeverity.INFO, "BROKER_AUTH", "Kite Connect authenticated for user " + userId);

        if (Boolean.TRUE.equals(body.switchToLive())) {
            brokerRouter.setFeedSource(FeedSource.LIVE_FEED);
            brokerRouter.setMode(ExecutionMode.LIVE);
            realMtmEngine.refreshPositions();
            auditService.log(AuditSeverity.INFO, "MODE", "Switched to LIVE mode after Kite authentication");
        } else {
            realMtmEngine.markDirty();
        }
        marketIndexService.refreshOnce();

        return status();
    }

    @PostMapping("/auth/kite/logout")
    public Map<String, Object> logout() {
        kiteBrokerAdapter.logout();
        if (brokerRouter.getMode() == ExecutionMode.LIVE) {
            brokerRouter.setMode(ExecutionMode.PAPER);
            realMtmEngine.refreshPositions();
        } else {
            realMtmEngine.markDirty();
        }
        auditService.log(AuditSeverity.INFO, "BROKER_AUTH", "Kite Connect session logged out and cleared");
        return status();
    }

    @PostMapping(value = "/kite/postback", consumes = MediaType.ALL_VALUE)
    public ResponseEntity<Map<String, Object>> kitePostback(@RequestBody(required = false) String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Empty postback payload"));
        }
        final JsonNode payload;
        try {
            payload = objectMapper.readTree(rawBody);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Malformed postback JSON"));
        }
        if (payload == null || payload.isNull() || !payload.isObject()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Empty postback payload"));
        }
        String orderId = textField(payload, "order_id");
        String orderTimestamp = textField(payload, "order_timestamp");
        String checksum = textField(payload, "checksum");

        if (!kiteBrokerAdapter.verifyPostbackChecksum(orderId, orderTimestamp, checksum)) {
            auditService.log(
                    AuditSeverity.WARN,
                    "KITE_POSTBACK",
                    "Rejected Kite postback with invalid checksum for order " + orderId
            );
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Invalid postback checksum"));
        }

        String rawStatus = textField(payload, "status").trim().toUpperCase(Locale.ROOT);
        String symbol = textField(payload, "tradingsymbol");
        String exchange = textField(payload, "exchange").trim().toUpperCase(Locale.ROOT);
        String product = textField(payload, "product").trim().toUpperCase(Locale.ROOT);
        String side = textField(payload, "transaction_type").trim().toUpperCase(Locale.ROOT);

        OrderStatus mappedStatus = switch (rawStatus) {
            case "COMPLETE" -> OrderStatus.COMPLETE;
            case "CANCELLED", "CANCEL" -> OrderStatus.CANCELLED;
            case "REJECTED" -> OrderStatus.REJECTED;
            default -> OrderStatus.OPEN;
        };

        if (("NFO".equals(exchange) || "BFO".equals(exchange))
                && ("NRML".equals(product) || "MIS".equals(product))
                && ("BUY".equals(side) || "SELL".equals(side))) {
            BigDecimal price = parseJsonDecimal(payload.path("price"));
            if (price.compareTo(BigDecimal.ZERO) <= 0) {
                price = parseJsonDecimal(payload.path("average_price"));
            }
            int quantity = payload.path("quantity").asInt(0);
            int filledQty = payload.path("filled_quantity").asInt(0);
            String statusMsg = textField(payload, "status_message");
            String statusMessage = statusMsg.isEmpty() ? null : statusMsg;

            BrokerOrder order = new BrokerOrder(
                    orderId,
                    symbol,
                    Exchange.valueOf(exchange),
                    ProductType.valueOf(product),
                    OrderSide.valueOf(side),
                    OrderType.LIMIT,
                    price,
                    quantity,
                    filledQty,
                    mappedStatus,
                    statusMessage,
                    Instant.now()
            );
            kiteBrokerAdapter.ingestRealtimeOrderUpdate(order);
            if (mappedStatus == OrderStatus.CANCELLED) {
                Thread.ofVirtual().name("postback-bucket-cancel-" + orderId)
                        .start(() -> entryBucketOrchestrator.notifyOrderCancelled(orderId));
            }
        }

        if (mappedStatus != OrderStatus.OPEN) {
            auditService.log(
                    AuditSeverity.INFO,
                    "KITE_POSTBACK",
                    "Postback " + rawStatus + " for " + symbol + " (" + orderId + ")"
            );
        }
        return ResponseEntity.ok(Map.of("received", true, "orderId", orderId));
    }

    private static String textField(JsonNode payload, String name) {
        JsonNode node = payload.path(name);
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        return node.isString() ? node.asString() : node.asString("");
    }

    private static BigDecimal parseJsonDecimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return BigDecimal.ZERO;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        try {
            String txt = node.asString("").trim();
            return txt.isEmpty() ? BigDecimal.ZERO : new BigDecimal(txt);
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of(
                "mode", brokerRouter.getMode(),
                "feedSource", brokerRouter.getFeedSource(),
                "kiteConnected", kiteBrokerAdapter.isConnected(),
                "configured", kiteBrokerAdapter.isConfigured(),
                "userId", kiteBrokerAdapter.getUserId() != null ? kiteBrokerAdapter.getUserId() : "",
                "expiresAt", kiteBrokerAdapter.getExpiresAt() != null ? kiteBrokerAdapter.getExpiresAt().toString() : "",
                "callbackPath", CALLBACK_PATH
        );
    }

    private String frontendRedirectBase() {
        String configured = properties.kite() != null ? properties.kite().frontendRedirectUrl() : null;
        return (configured != null && !configured.isBlank()) ? configured.trim() : "http://localhost:5173";
    }
}
