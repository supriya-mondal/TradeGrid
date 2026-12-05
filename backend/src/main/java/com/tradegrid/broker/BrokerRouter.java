package com.tradegrid.broker;

import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.OrderBookSnapshot;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Component
public class BrokerRouter {

    private final PaperBrokerAdapter paperBrokerAdapter;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final AtomicReference<ExecutionMode> activeMode;

    public BrokerRouter(
            PaperBrokerAdapter paperBrokerAdapter,
            KiteBrokerAdapter kiteBrokerAdapter,
            TradeGridProperties properties
    ) {
        this.paperBrokerAdapter = paperBrokerAdapter;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        ExecutionMode initial = properties.mode() != null ? properties.mode() : TradeGridConstants.DEFAULT_EXECUTION_MODE;
        this.activeMode = new AtomicReference<>(initial);
    }

    public ExecutionMode getMode() {
        return activeMode.get();
    }

    public void setMode(ExecutionMode mode) {
        if (mode == ExecutionMode.LIVE && !kiteBrokerAdapter.isConnected()) {
            throw new IllegalStateException("Cannot switch to LIVE mode before authenticating with Kite Connect");
        }
        activeMode.set(mode);
    }

    public BrokerAdapter activeAdapter() {
        return activeMode.get() == ExecutionMode.LIVE ? kiteBrokerAdapter : paperBrokerAdapter;
    }

    public boolean isKiteConnected() {
        return kiteBrokerAdapter.isConnected();
    }

    public void registerDepthListener(Consumer<OrderBookSnapshot> listener) {
        paperBrokerAdapter.addDepthListener(snapshot -> {
            if (activeMode.get() == ExecutionMode.PAPER) {
                listener.accept(snapshot);
            }
        });
        kiteBrokerAdapter.addDepthListener(snapshot -> {
            if (activeMode.get() == ExecutionMode.LIVE) {
                listener.accept(snapshot);
            }
        });
    }
}
