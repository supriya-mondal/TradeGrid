package com.tradegrid.broker;

import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.OrderBookSnapshot;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Component
public class BrokerRouter {

    private final PaperBrokerAdapter paperBrokerAdapter;
    private final KiteBrokerAdapter kiteBrokerAdapter;
    private final AtomicReference<ExecutionMode> activeMode;
    private final AtomicReference<FeedSource> activeFeedSource;

    public BrokerRouter(
            PaperBrokerAdapter paperBrokerAdapter,
            KiteBrokerAdapter kiteBrokerAdapter,
            TradeGridProperties properties
    ) {
        this.paperBrokerAdapter = paperBrokerAdapter;
        this.kiteBrokerAdapter = kiteBrokerAdapter;
        ExecutionMode initial = properties.mode() != null ? properties.mode() : TradeGridConstants.DEFAULT_EXECUTION_MODE;
        this.activeMode = new AtomicReference<>(initial);
        FeedSource initialFeed = initial == ExecutionMode.LIVE ? FeedSource.LIVE_FEED : FeedSource.SIMULATOR;
        this.activeFeedSource = new AtomicReference<>(initialFeed);
        this.paperBrokerAdapter.setUseSimulatorFeed(initialFeed == FeedSource.SIMULATOR);
    }

    public ExecutionMode getMode() {
        return activeMode.get();
    }

    public FeedSource getFeedSource() {
        return activeFeedSource.get();
    }

    public void setFeedSource(FeedSource feedSource) {
        if (feedSource == null) {
            throw new IllegalArgumentException("feedSource is required");
        }
        if (feedSource == FeedSource.SIMULATOR && activeMode.get() == ExecutionMode.LIVE) {
            throw new IllegalStateException("Live Trade requires Live Feed ON. Switch to Paper Trade before turning Simulator ON.");
        }
        activeFeedSource.set(feedSource);
        paperBrokerAdapter.setUseSimulatorFeed(feedSource == FeedSource.SIMULATOR);
    }

    public void setMode(ExecutionMode mode) {
        if (mode == ExecutionMode.LIVE) {
            if (activeFeedSource.get() != FeedSource.LIVE_FEED) {
                throw new IllegalStateException("Live Trade requires Simulator OFF and Live Feed ON. Switch to Live Feed first.");
            }
            if (!kiteBrokerAdapter.isConnected()) {
                throw new IllegalStateException("Cannot switch to Live Trade before authenticating with Kite Connect");
            }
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
