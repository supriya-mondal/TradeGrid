package com.tradegrid.broker.kite;

import com.neovisionaries.ws.client.OpeningHandshakeException;
import com.neovisionaries.ws.client.StatusLine;
import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.persistence.KiteSessionRepository;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.SessionExpiryHook;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.TokenException;
import com.zerodhatech.models.Profile;
import com.zerodhatech.ticker.KiteTicker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KiteTickerErrorHandlingTest {

    @Mock
    private KiteSessionRepository sessionRepository;

    @Mock
    private AuditService auditService;

    private AtomicReference<Instant> nowRef;
    private KiteBrokerAdapter adapter;

    @BeforeEach
    void setUp() {
        nowRef = new AtomicReference<>(Instant.parse("2026-12-11T05:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };
        TradeGridProperties props = new TradeGridProperties(
                ExecutionMode.LIVE,
                new TradeGridProperties.KiteProperties("api-key", "api-secret", "http://localhost:5173", "enc"),
                new TradeGridProperties.MtmProperties(3000L, 500L),
                new TradeGridProperties.StreamProperties(50L),
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                new TradeGridProperties.PaperProperties(500L)
        );
        adapter = new KiteBrokerAdapter(
                new DefaultInstrumentCatalog(),
                new ScopeFilter(props),
                props,
                sessionRepository,
                new TokenEncryptor(),
                mutableClock,
                auditService
        );
    }

    private static OpeningHandshakeException mockHandshakeException(int statusCode) {
        OpeningHandshakeException ex = mock(OpeningHandshakeException.class);
        StatusLine statusLine = mock(StatusLine.class);
        when(statusLine.getStatusCode()).thenReturn(statusCode);
        when(ex.getStatusLine()).thenReturn(statusLine);
        return ex;
    }

    @Test
    void stopsReconnectionAndDisconnectsOn403HandshakeException() {
        KiteTicker ticker = mock(KiteTicker.class);
        KiteConnect client = mock(KiteConnect.class);
        ReflectionTestUtils.setField(adapter, "kiteTicker", ticker);
        ReflectionTestUtils.setField(adapter, "kiteConnect", client);
        ReflectionTestUtils.setField(adapter, "connected", true);

        OpeningHandshakeException ex403 = mockHandshakeException(403);
        adapter.handleTickerException(ticker, client, ex403, new AtomicBoolean(false));

        InOrder order = inOrder(ticker);
        order.verify(ticker).setTryReconnection(false);
        order.verify(ticker).disconnect();
        assertThat(ReflectionTestUtils.getField(adapter, "kiteTicker")).isNull();
    }

    @Test
    void clearsSessionAndDisconnectsWhenProfileThrowsTokenExceptionAfter403() throws Throwable {
        KiteTicker ticker = mock(KiteTicker.class);
        KiteConnect client = mock(KiteConnect.class);
        when(client.getProfile()).thenThrow(new TokenException("Invalid token", 403));

        ReflectionTestUtils.setField(adapter, "kiteTicker", ticker);
        ReflectionTestUtils.setField(adapter, "kiteConnect", client);
        ReflectionTestUtils.setField(adapter, "expiresAt", nowRef.get().plusSeconds(3600));
        ReflectionTestUtils.setField(adapter, "connected", true);

        adapter.verifySessionAfterTickerAuthRejection(client, 403);

        InOrder order = inOrder(ticker);
        order.verify(ticker).setTryReconnection(false);
        order.verify(ticker).disconnect();
        verify(sessionRepository).deleteAll();
        assertThat(adapter.isConnected()).isFalse();
        assertThat(ReflectionTestUtils.getField(adapter, "kiteTicker")).isNull();
        verify(auditService).log(eq(AuditSeverity.WARN), eq("BROKER_AUTH"), anyString());
    }

    @Test
    void preservesRestSessionWhenProfileSucceedsAfterTicker403() throws Throwable {
        KiteConnect client = mock(KiteConnect.class);
        when(client.getProfile()).thenReturn(new Profile());

        ReflectionTestUtils.setField(adapter, "kiteConnect", client);
        ReflectionTestUtils.setField(adapter, "expiresAt", nowRef.get().plusSeconds(3600));
        ReflectionTestUtils.setField(adapter, "connected", true);

        adapter.verifySessionAfterTickerAuthRejection(client, 403);

        assertThat(adapter.isConnected()).isTrue();
        verify(sessionRepository, never()).deleteAll();
        verify(auditService).log(eq(AuditSeverity.WARN), eq("BROKER_AUTH"), anyString());
    }

    @Test
    void leavesTickerAndSessionIntactOnTransientNonAuthException() {
        KiteTicker ticker = mock(KiteTicker.class);
        KiteConnect client = mock(KiteConnect.class);
        ReflectionTestUtils.setField(adapter, "kiteTicker", ticker);
        ReflectionTestUtils.setField(adapter, "kiteConnect", client);
        ReflectionTestUtils.setField(adapter, "connected", true);

        adapter.handleTickerException(ticker, client, new IOException("Connection reset"), new AtomicBoolean(false));
        OpeningHandshakeException ex503 = mockHandshakeException(503);
        adapter.handleTickerException(ticker, client, ex503, new AtomicBoolean(false));

        verify(ticker, never()).setTryReconnection(false);
        verify(ticker, never()).disconnect();
        assertThat(adapter.isConnected()).isTrue();
        assertThat(ReflectionTestUtils.getField(adapter, "kiteTicker")).isSameAs(ticker);
    }

    @Test
    void staleTicker403DoesNotTouchNewerTickerOrConnectionState() {
        KiteTicker oldTicker = mock(KiteTicker.class);
        KiteTicker newTicker = mock(KiteTicker.class);
        KiteConnect oldClient = mock(KiteConnect.class);
        KiteConnect newClient = mock(KiteConnect.class);

        ReflectionTestUtils.setField(adapter, "kiteTicker", newTicker);
        ReflectionTestUtils.setField(adapter, "kiteConnect", newClient);
        ReflectionTestUtils.setField(adapter, "connected", true);

        OpeningHandshakeException ex403 = mockHandshakeException(403);
        adapter.handleTickerException(oldTicker, oldClient, ex403, new AtomicBoolean(false));

        verify(oldTicker).setTryReconnection(false);
        verify(oldTicker).disconnect();
        verify(newTicker, never()).setTryReconnection(false);
        verify(newTicker, never()).disconnect();
        assertThat(ReflectionTestUtils.getField(adapter, "kiteTicker")).isSameAs(newTicker);
        assertThat(adapter.isConnected()).isTrue();
    }

    @Test
    void disconnectsTickerAndClearsSessionWhenDailyExpiryPasses() {
        KiteTicker ticker = mock(KiteTicker.class);
        KiteConnect client = mock(KiteConnect.class);
        Instant expiry = nowRef.get().plusSeconds(60);

        ReflectionTestUtils.setField(adapter, "kiteTicker", ticker);
        ReflectionTestUtils.setField(adapter, "kiteConnect", client);
        ReflectionTestUtils.setField(adapter, "expiresAt", expiry);
        ReflectionTestUtils.setField(adapter, "connected", true);

        nowRef.set(expiry.plusSeconds(1));
        adapter.disconnectExpiredSessionIfNeeded();

        InOrder order = inOrder(ticker);
        order.verify(ticker).setTryReconnection(false);
        order.verify(ticker).disconnect();
        verify(sessionRepository).deleteAll();
        assertThat(adapter.isConnected()).isFalse();
        assertThat(ReflectionTestUtils.getField(adapter, "kiteTicker")).isNull();
    }

    @Test
    void sessionExpiryHookDisconnectsTickerAndClearsSession() {
        KiteTicker ticker = mock(KiteTicker.class);
        KiteConnect client = mock(KiteConnect.class);
        ReflectionTestUtils.setField(adapter, "kiteTicker", ticker);
        ReflectionTestUtils.setField(adapter, "kiteConnect", client);
        ReflectionTestUtils.setField(adapter, "connected", true);

        ReflectionTestUtils.invokeMethod(adapter, "configureSessionExpiryHook", client);

        ArgumentCaptor<SessionExpiryHook> hookCaptor = ArgumentCaptor.forClass(SessionExpiryHook.class);
        verify(client).setSessionExpiryHook(hookCaptor.capture());
        hookCaptor.getValue().sessionExpired();

        InOrder order = inOrder(ticker);
        order.verify(ticker).setTryReconnection(false);
        order.verify(ticker).disconnect();
        verify(sessionRepository).deleteAll();
        assertThat(adapter.isConnected()).isFalse();
        assertThat(ReflectionTestUtils.getField(adapter, "kiteTicker")).isNull();
    }
}
