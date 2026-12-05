# ADR-001: Runtime Architecture, Broker Abstraction & Tech Stack

- **Status:** Accepted
- **Date:** 2026-12-04
- **Deciders:** Project Owner

## Context
The Smart Options Execution & Risk Manager executes multi-leg index option entries, monitors real-time realizable MTM, and performs automated safety exits during high-volatility sessions. Broker APIs impose strict operational constraints (rate limits, order modification caps, daily token expiry, exchange freeze quantities), and execution state cannot safely live in a browser tab that can sleep, disconnect, or crash mid-exit.

## Decisions
1. **Backend-Owned Risk & Execution Engine (Local-First, VPS-Ready):**
   - All order orchestration, market-depth ingestion, MTM evaluation, chaser loops, and kill-switch state run in a headless backend service.
   - The web UI is a reactive client connected via REST + WebSocket; closing the browser never interrupts an in-flight entry bucket or safe exit.
   - Deployment targets localhost first, with zero architectural assumptions preventing deployment to a static-IP cloud VPS later (e.g., for SEBI algo compliance and uptime).
2. **Broker-Agnostic Adapter Pattern (Zerodha Kite Connect First):**
   - Core domain logic interacts strictly with an internal `BrokerAdapter` interface (`OrderGateway`, `MarketDataFeed`, `PositionFeed`, `MarginService`).
   - First production implementation targets **Zerodha Kite Connect** (REST + `KiteTicker` `MODE_FULL` 5-level market depth + order postbacks/WebSocket updates, using `javakiteconnect` or direct HTTP/WebSocket client behind the adapter).
3. **First-Class Paper / Simulation Mode:**
   - A `PaperBrokerAdapter` consumes the **live market depth feed** (or recorded depth replay) while simulating order placement, partial fills, rejections, and slippage locally against real order-book liquidity.
   - All execution workflows (Sequential Bucket, Real MTM, Smart Chaser, Safe Exit) run identically against Live and Paper adapters.
4. **Market & Product Scope:**
   - Strictly **Indian Index Options** on **NFO** (e.g., NIFTY, BANKNIFTY, FINNIFTY, MIDCPNIFTY) and **BFO** (e.g., SENSEX, BANKEX).
   - Supports both **NRML** and **MIS** products. Non-index-option instruments in the same broker account are out of scope unless explicitly changed in a future ADR.
5. **Tech Stack:**
   - **Backend:** **Java (Spring Boot)** — strong typing for financial domain modeling, concurrency control, state machines, and WebSocket/REST streaming.
   - **Frontend:** **React + Vite (TypeScript)** for a crisp, low-latency trading dashboard.

## Consequences
- **Positive:** Survives browser disconnects; safe live-feed paper testing before risking capital; strongly typed Java domain model for order/position/risk invariants; clean swap/addition of brokers (Dhan, Fyers, Upstox) without touching risk logic.
- **Constraints Accepted (Kite Connect):**
  - 5-level market depth from `KiteTicker` `MODE_FULL`.
  - Daily access-token authentication flow.
  - Broker API rate limits (order placement/modification throttling) and per-order modification caps must be explicitly modeled by the execution engine.
  - Exchange freeze-quantity limits on large lot sizes must be handled by the order slicer.
