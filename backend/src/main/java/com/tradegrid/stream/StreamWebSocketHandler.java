package com.tradegrid.stream;

import tools.jackson.databind.ObjectMapper;
import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.AuditEvent;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.bucket.EntryBucketOrchestrator;
import com.tradegrid.execution.bucket.EntryBucketSnapshot;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.mtm.IndexQuote;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.risk.GlobalRiskEvaluator;
import com.tradegrid.risk.RiskStatusSnapshot;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class StreamWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(StreamWebSocketHandler.class);

    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();
    private final RealMtmEngine realMtmEngine;
    private final AuditService auditService;
    private final SafeExitOrchestrator safeExitOrchestrator;
    private final GlobalRiskEvaluator riskEvaluator;
    private final EntryBucketOrchestrator bucketOrchestrator;
    private final MarketIndexService marketIndexService;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final PaperBrokerAdapter paperBrokerAdapter;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean ordersDirty = new AtomicBoolean(false);

    public StreamWebSocketHandler(
            RealMtmEngine realMtmEngine,
            AuditService auditService,
            SafeExitOrchestrator safeExitOrchestrator,
            GlobalRiskEvaluator riskEvaluator,
            EntryBucketOrchestrator bucketOrchestrator,
            MarketIndexService marketIndexService,
            KiteBrokerAdapter kiteBrokerAdapter,
            PaperBrokerAdapter paperBrokerAdapter,
            ObjectMapper objectMapper
    ) {
        this.realMtmEngine = realMtmEngine;
        this.auditService = auditService;
        this.safeExitOrchestrator = safeExitOrchestrator;
        this.riskEvaluator = riskEvaluator;
        this.bucketOrchestrator = bucketOrchestrator;
        this.marketIndexService = marketIndexService;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        this.paperBrokerAdapter = paperBrokerAdapter;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        auditService.addListener(this::broadcastAuditEvent);
        auditService.addClearListener(this::broadcastAuditCleared);
        safeExitOrchestrator.addListener(this::broadcastSafeExit);
        safeExitOrchestrator.addClearListener(this::broadcastSafeExitCleared);
        riskEvaluator.addListener(this::broadcastRiskStatus);
        bucketOrchestrator.addListener(this::broadcastBucketUpdate);
        bucketOrchestrator.addSyncListener(this::broadcastBucketsSync);
        marketIndexService.addListener(this::broadcastIndexQuotes);
        kiteBrokerAdapter.addOrderUpdateListener(this::markOrdersDirty);
        paperBrokerAdapter.addOrderUpdateListener(this::markOrdersDirty);
    }

    public void markOrdersDirty() {
        ordersDirty.set(true);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.add(session);
        sendToSession(session, new StreamMessage<>("MTM_SNAPSHOT", realMtmEngine.evaluateSnapshot()));
        SafeExitRunSnapshot latest = safeExitOrchestrator.getLatestRun();
        if (latest != null) {
            sendToSession(session, new StreamMessage<>("SAFE_EXIT_UPDATE", latest));
        }
        RiskStatusSnapshot riskStatus = riskEvaluator.getLatestStatus();
        if (riskStatus != null) {
            sendToSession(session, new StreamMessage<>("RISK_UPDATE", riskStatus));
        }
        for (EntryBucketSnapshot bucket : bucketOrchestrator.listBuckets()) {
            sendToSession(session, new StreamMessage<>("BUCKET_UPDATE", bucket));
        }
        List<IndexQuote> indices = marketIndexService.getQuotes();
        if (!indices.isEmpty()) {
            sendToSession(session, new StreamMessage<>("INDEX_QUOTES", indices));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
    }

    @Scheduled(fixedDelayString = "${tradegrid.stream.coalesce-interval-ms:50}")
    public void pushCoalescedMtm() {
        if (sessions.isEmpty()) {
            return;
        }
        if (realMtmEngine.consumeDirty()) {
            MtmSnapshot snapshot = realMtmEngine.evaluateSnapshot();
            broadcast(new StreamMessage<>("MTM_SNAPSHOT", snapshot));
        }
        List<OrderBookSnapshot> depthUpdates = realMtmEngine.consumeDirtyDepthSnapshots();
        if (!depthUpdates.isEmpty()) {
            broadcast(new StreamMessage<>("DEPTH_UPDATES", depthUpdates));
        }
        if (ordersDirty.getAndSet(false)) {
            broadcast(new StreamMessage<>("ORDERS_CHANGED", Map.of("ts", System.currentTimeMillis())));
        }
    }

    private void broadcastAuditEvent(AuditEvent event) {
        if (sessions.isEmpty()) {
            return;
        }
        broadcast(new StreamMessage<>("AUDIT_EVENT", event));
    }

    private void broadcastSafeExit(SafeExitRunSnapshot snapshot) {
        if (sessions.isEmpty() || snapshot == null) {
            return;
        }
        broadcast(new StreamMessage<>("SAFE_EXIT_UPDATE", snapshot));
    }

    private void broadcastRiskStatus(RiskStatusSnapshot status) {
        if (sessions.isEmpty() || status == null) {
            return;
        }
        broadcast(new StreamMessage<>("RISK_UPDATE", status));
    }

    private void broadcastBucketUpdate(EntryBucketSnapshot bucket) {
        if (sessions.isEmpty() || bucket == null) {
            return;
        }
        broadcast(new StreamMessage<>("BUCKET_UPDATE", bucket));
    }

    private void broadcastBucketsSync(List<EntryBucketSnapshot> buckets) {
        if (sessions.isEmpty() || buckets == null) {
            return;
        }
        broadcast(new StreamMessage<>("BUCKETS_SYNC", buckets));
    }

    private void broadcastIndexQuotes(List<IndexQuote> quotes) {
        if (sessions.isEmpty() || quotes == null) {
            return;
        }
        broadcast(new StreamMessage<>("INDEX_QUOTES", quotes));
    }

    private void broadcastAuditCleared() {
        if (sessions.isEmpty()) {
            return;
        }
        broadcast(new StreamMessage<>("AUDIT_CLEARED", java.util.Map.of("cleared", true)));
    }

    private void broadcastSafeExitCleared() {
        if (sessions.isEmpty()) {
            return;
        }
        broadcast(new StreamMessage<>("SAFE_EXIT_CLEARED", java.util.Map.of("cleared", true)));
    }

    private void broadcast(StreamMessage<?> message) {
        for (WebSocketSession session : sessions) {
            if (session.isOpen()) {
                sendToSession(session, message);
            } else {
                sessions.remove(session);
            }
        }
    }

    private void sendToSession(WebSocketSession session, StreamMessage<?> message) {
        try {
            String json = objectMapper.writeValueAsString(message);
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(json));
                }
            }
        } catch (IOException e) {
            log.debug("Failed to send WebSocket message to {}: {}", session.getId(), e.getMessage());
            sessions.remove(session);
        }
    }
}
