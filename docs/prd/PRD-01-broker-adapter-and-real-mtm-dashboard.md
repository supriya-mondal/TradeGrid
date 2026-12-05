# PRD-01 (Vertical Slice 1): Broker/Paper Adapter & Realizable MTM Dashboard

- **Vertical Slice:** 1 of 4
- **Related ADRs:** [ADR-001](../adr/ADR-001-runtime-broker-and-stack-architecture.md), [ADR-003](../adr/ADR-003-realizable-mtm-and-global-risk-triggers.md), [ADR-005](../adr/ADR-005-smart-limit-chaser-and-persistence.md)
- **Status:** Ready for Implementation

---

## 1. Objective
Deliver the end-to-end foundation of the Smart Options Execution & Risk Manager: a Java Spring Boot backend connected to Zerodha Kite Connect (and a first-class live-feed Paper Mode adapter), streaming 5-level market depth into a Depth-Weighted **Realizable MTM (Real MTM)** engine, backed by SQLite persistence and rendered in a fast, clean React/Vite dashboard.

---

## 2. In-Scope User Stories
1. **Execution Mode & Broker Auth:** As a trader, I can run in `PAPER` mode (consuming live Kite market depth or mock replay with simulated positions) or `LIVE` mode (authenticated with my daily Kite Connect access token), with a clear mode badge in the Top Bar.
2. **Managed Position Discovery:** As a trader, I automatically see all my open **NFO & BFO index option** positions (`NRML` & `MIS`) — including manually placed Kite trades and overnight carry-forward positions — while non-index-option holdings/positions are ignored.
3. **Depth-Weighted Real MTM:** As a trader, I see each position's **Live Real Price** and **Real P&L** calculated by sweeping the 5-level Order Book (Ask side for Shorts, Bid side for Longs) for my full net quantity, alongside total open Unrealized Real MTM (Gross) in large green/red text.
4. **Liquidity & Feed Health Indicators:**
   - If 5-level cumulative depth is less than my position quantity, the row displays a **`THIN_BOOK`** badge (overflow valued at Level-5 price).
   - If any open leg receives no tick for `> 3s` or a Short leg has `Ask = 0`, the Top Bar displays a prominent **`FEED STALE`** banner.
   - If a Long leg has `Bid = 0`, it is valued conservatively at `₹0.00` with an `ILLIQUID` tag.
5. **Realized Day P&L Visibility:** Realized intraday P&L from closed index option trades is displayed separately as an informational metric and never mixed into the open Unrealized Real MTM total.
6. **Live Status Log & Crash-Safe Startup:** All connection, sync, and feed-health events are persisted in SQLite and streamed in real time to the UI Live Status Log. If the backend restarts with persisted session state, it reconciles broker positions and surfaces a `RECOVERY_PAUSED` status banner.

---

## 3. Technical Specification (End-to-End)

### 3.1 Backend (Java / Spring Boot)
- **Broker Abstraction (`com.tradegrid.broker`):**
  - `BrokerAdapter` interface: `fetchOpenPositions()`, `fetchOpenOrders()`, `subscribeDepth(Set<InstrumentToken>)`, `placeOrder(...)`, `modifyOrder(...)`, `cancelOrder(...)`, `getInstrumentMaster()`.
  - `KiteBrokerAdapter`: Integrates Kite Connect REST + `KiteTicker` `MODE_FULL` (5-level depth) + order updates. Filters strictly to NFO/BFO index options (`CE`/`PE` on configured index underlyings).
  - `PaperBrokerAdapter`: Uses live `KiteTicker` depth feed (or built-in synthetic depth generator when offline/after-hours) + SQLite-backed simulated positions & order book matching engine. Includes a Paper Position Seed API for easy testing.
- **Real MTM Engine (`com.tradegrid.mtm`):**
  - Pure deterministic `DepthSweepCalculator` using `BigDecimal`:
    - Given `netQty` and 5-level `OrderBookSnapshot`, consumes depth level-by-level until `|netQty|` is satisfied.
    - Overflow beyond Level 5 priced at Level-5 price + `thinBook = true`.
    - Short (`netQty < 0`): `realPnl = (averagePrice - sweepAskPrice) * |netQty|`.
    - Long (`netQty > 0`): `realPnl = (sweepBidPrice - averagePrice) * netQty`.
  - Feed watchdog scheduled check detecting stale instruments (`now - lastTickAt > staleThresholdMs`, default `3000ms`) or Short `Ask == 0`.
- **Persistence (`SQLite`):**
  - Tables: `audit_events`, `session_state`, `paper_positions`, `paper_orders`.
  - Startup reconciler verifies open positions vs saved state and initializes `RECOVERY_PAUSED` if prior armed/active state existed.
- **APIs & Streaming:**
  - `GET /api/v1/dashboard/snapshot` — current mode, feed health, positions with Real MTM, realized P&L, recent audit logs.
  - `POST /api/v1/broker/auth/kite` — supply daily Kite request/access token.
  - `POST /api/v1/paper/positions` — seed/reset simulated positions in Paper Mode.
  - `WS /ws/stream` — throttled (e.g., 100–250ms coalesced) real-time pushes for MTM ticks, position updates, feed health, and `AuditEvent` log lines.

### 3.2 Frontend (React + Vite + TypeScript)
- **Top Bar:**
  - Large **Realizable MTM** display (green/red) + smaller separate **Realized Today** readout.
  - Mode pill (`PAPER` vs `LIVE`), Broker connection status, Feed Health indicator (`LIVE` / `FEED STALE`).
  - `RECOVERY_PAUSED` banner with **"Resume Monitoring / Automation"** button when applicable.
- **Positions Table:**
  - Columns: `Symbol`, `Product (NRML/MIS)`, `Type (SHORT/LONG)`, `Qty (Lots)`, `Entry Price`, `Live Real Price`, `Real P&L`, `Status Badges (THIN_BOOK / STALE / ILLIQUID)`.
- **Live Status Log Panel:**
  - Scrollable real-time feed of backend `AuditEvent` messages with timestamps and severity color coding.

---

## 4. Acceptance Criteria & Verification Tests
1. **Unit Tests (`DepthSweepCalculatorTest`):**
   - Exact VWAP sweep across multiple Ask levels for a 27-lot Short position.
   - Exact VWAP sweep across multiple Bid levels for a 27-lot Long position.
   - Overflow beyond 5 levels sets `thinBook = true` and prices remainder at Level 5.
   - Short with `Ask = 0` flags unhealthy/indeterminate; Long with `Bid = 0` values at `₹0.00` without failing.
   - Non-index-option positions (equity, futures, stock options) are excluded by scope filter.
2. **Integration Test (`PaperModeStreamTest`):**
   - Seed 27L Short NIFTY 26000 CE + 27L Long NIFTY 27000 CE in `PAPER` mode, stream depth updates, verify WebSocket pushes accurate Real MTM and `STALE_FEED` transitions after >3s silence.
3. **UI Verification:**
   - Dashboard updates live without flicker, displays `PAPER` badge, Real MTM, Positions Table, and Live Status Log.
