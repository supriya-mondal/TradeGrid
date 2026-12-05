package com.tradegrid.broker;

import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

public interface BrokerAdapter {

    ExecutionMode getMode();

    boolean isConnected();

    List<BrokerPosition> fetchOpenPositions();

    List<BrokerOrder> fetchOpenOrders();

    Optional<BrokerOrder> fetchOrder(String orderId);

    void subscribeDepth(Set<Long> instrumentTokens);

    void addDepthListener(Consumer<OrderBookSnapshot> listener);

    String placeOrder(OrderRequest request);

    void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity);

    void cancelOrder(String orderId);

    Collection<Instrument> getInstrumentMaster();

    Optional<Instrument> findInstrument(String tradingSymbol);
}
