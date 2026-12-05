# Domain Glossary — Smart Options Execution & Risk Manager

This glossary defines the ubiquitous language for the domain model, ADRs, PRDs, and codebase. Terms are refined continuously as design decisions are finalized.

---

## Core Concepts

### Broker Adapter (`BrokerAdapter`)
An abstraction isolating the execution & risk engine from broker-specific APIs. Supports live adapters (starting with **Zerodha Kite Connect**) and a first-class **Paper/Sim Adapter** that consumes live order-book depth while simulating fills locally.

### Execution Mode (`LIVE` | `PAPER`)
Runtime mode determining whether orders route to the real broker exchange gateway (`LIVE`) or to the live-feed order-book simulator (`PAPER`).

### Managed Scope
The subset of broker account positions governed by the risk manager: **Indian Index Options** on **NFO** and **BFO** across **NRML** and **MIS** product types.

---

## Trading & Execution Terms *(Being Refined)*

### Sequential Entry Bucket
A user-defined multi-leg option order set split into **Long (Buy) legs** and **Short (Sell) legs**, optionally linked so that Long legs must fill first to activate exchange margin benefit before Short legs are submitted. Large buckets are decomposed into **Execution Waves** capped by exchange **Freeze Quantity**.

### Execution Wave
A freeze-quantity-safe slice of a Sequential Entry Bucket (e.g., Wave 1 = 24 lots, Wave 2 = 3 lots). Within each wave, 100% of prerequisite Buy legs must reach `COMPLETE` before that wave's Sell legs are submitted, and Wave `N` completes before Wave `N+1` starts.

### Exchange Freeze Quantity
The maximum quantity permitted by NSE/BSE in a single option order for a given underlying index. Quantities exceeding this limit are automatically sliced into Execution Waves by the Order Slicer.

### Trigger Barrier (`BUCKET_BARRIER` | `PAIRED_BY_OPTION_TYPE`)
The rule governing when Sell legs unlock inside an Execution Wave: either all Buy legs in the wave must fill (`BUCKET_BARRIER`, default) or CE Buy legs unlock CE Sell legs independently of PE Buy→PE Sell legs (`PAIRED_BY_OPTION_TYPE`).

### Leg-In State
A state where the Long (Buy) leg(s) of a wave have filled, but the corresponding Short (Sell) leg(s) are still resting unfilled or halted after rejection retries. Handled transparently via live alerts and explicit user action ("Chase Now" / "Cancel") rather than silent auto-unwind.

### Realizable MTM (Real MTM)
Gross unrealized mark-to-market P&L of currently open managed positions, calculated by walking the live 5-level **Order Book (Market Depth)** for each position's full quantity (**Depth-Weighted Sweep Price**: Ask side for Shorts, Bid side for Longs) rather than LTP. Realized day P&L is displayed separately and excluded from trigger math.

### Depth-Weighted Sweep Price
The volume-weighted average fill price obtained by sweeping available quantities across Levels 1–5 of the order book for a position's quantity `|Q|`. If 5-level depth is insufficient, overflow quantity is priced at Level 5 and flagged `THIN_BOOK`.

### Breach Debounce Window
The continuous duration (default `500ms`, configurable) a Global Profit Target, Lock Floor, or Global Loss Limit breach must hold before firing an exit, preventing false triggers from single-tick quote vacuums.

### Stale-Feed Circuit Breaker
A safety guard that pauses automated global triggers and alerts the user whenever any eligible open leg has had no depth tick for `> 3s` (configurable) or has an empty Ask side on a Short leg.

### Lock & Trail
An MVP profit-protection rule where reaching an **Activation Profit** arms a **Lock Floor** (minimum Real MTM exit level) that can optionally trail upward in configured increments as peak Real MTM climbs.

### Trigger Latch (`TRIGGERED_DISARMED`)
The post-firing state of the global risk controller: once an automated exit fires, triggers automatically disarm until explicitly re-enabled by the trader, preventing repeated exit loops.

### Excluded (Locked) Position
An open position row (whole strike quantity in MVP) flagged by the user with `[Exclude from Global Exit]` so automated Global Profit Target, Lock & Trail, Global Loss Limit, and manual "Exit All" routines skip closing it. By default, Excluded positions remain counted in Global MTM (toggleable to separate).

### Matching Margin Hedge
A Long option position paired with a Short option position by explicit Entry Bucket link or by matching **underlying index + option type (`CE`/`PE`) + same or later expiry**. Protected by the Hedge Margin Safety Guard whenever its Short leg is excluded.

### Safe Exit Sequence
A strict liquidation state machine supporting two user-selectable modes (`ALL_SHORTS_THEN_ALL_LONGS` default, or `INTERLEAVED_BATCHES`):
1. Cancel open working orders on eligible instruments and reconcile updated net broker positions (**Anti-Flip Invariant**).
2. Close eligible Short positions first via the Smart Limit Chaser.
3. Confirm Shorts are flat (**Zero-Naked-Short Invariant**: any stuck/rejected Short halts all Long exits with a loud alarm).
4. Close eligible Long positions via the Smart Limit Chaser.

### Smart Limit Chaser
An automated `LIMIT`-order execution loop (never raw `MARKET`) with two priority profiles:
- **Short Profile (High Priority):** Places at `Best Ask + 1–2 ticks`, re-prices every `500ms`, and escalates after `3s` (or immediately on Global Loss Limit) to the **Short Safety Cap**.
- **Long Profile (Low Priority):** Places at `Best Bid` (or Mid-Price) and steps strictly `1 tick (₹0.05)` downward from the current limit every `1.5s`, floored at `₹0.05`.

### Short Safety Cap
The bounded marketable-limit price ceiling used to guarantee fast Short liquidation without freak-trade exposure: `max(Best Ask × (1 + pct%), Best Ask + minRupees)` (defaults: `2%` and `₹2.00`), rounded to `₹0.05` tick and clamped to exchange circuit/LPP limits.

### Cancel-and-Replace Guard
A chaser lifecycle mechanism that monitors per-order broker modifications and, upon reaching `20` modifications (below Kite's 25-mod cap), cancels the order, reconciles exact cumulative filled quantity, and submits a fresh order for only the remaining unfilled quantity.

### Recovery Paused State (`RECOVERY_PAUSED`)
The safe startup state entered when the Spring Boot backend restarts mid-session with prior active buckets or armed risk triggers. Live Real MTM monitoring resumes automatically after broker reconciliation, while automated order execution stays paused until explicit trader confirmation.

---

## Domain Model Summary (Aggregates & Invariants)

| Aggregate / Entity | Key Responsibilities & Invariants |
|---|---|
| `Instrument` | Unique exchange token + trading symbol (`NFO`/`BFO` index options only), underlying index, strike, expiry, option type (`CE`/`PE`), lot size, freeze quantity, tick size (`₹0.05`), circuit bounds. |
| `OrderBookSnapshot` | Latest 5-level Bid/Ask depth for an `Instrument` with server receipt timestamp (`lastTickAt`) used to detect staleness (`>3s`) and compute `DepthWeightedPrice`. |
| `ManagedPosition` | Open broker net position (`NRML`/`MIS`), average entry price, net quantity (`<0` Short, `>0` Long), computed `RealMtm`, `thinBook` flag, `excluded` flag, and `matchingHedgeOverride` flag. |
| `GlobalRiskPolicy` | Singleton session policy holding Global Profit Target, Global Loss Limit, Lock & Trail parameters (`activationProfit`, `lockFloor`, `trailStep`, `currentFloor`), `includeExcludedInMtm` (default `true`), `debounceMs` (`500ms`), and latch state (`DISARMED` / `ARMED` / `LOCKED` / `TRIGGERED_DISARMED` / `PAUSED_STALE_FEED` / `RECOVERY_PAUSED`). |
| `SafeExitExecution` | State machine governing a triggered liquidation (`CANCELLING_OPEN_ORDERS` → `RECONCILING` → `CLOSING_SHORTS` → `CLOSING_LONGS` → `COMPLETED` | `HALTED_STUCK_SHORT`), enforcing both the **Anti-Flip Invariant** and the **Zero-Naked-Short Invariant**. |
| `EntryBucket` & `ExecutionWave` | Multi-leg entry aggregate decomposed into freeze-safe `ExecutionWave`s (`PENDING` → `BUY_IN_PROGRESS` → `SELL_IN_PROGRESS` → `COMPLETED` | `HALTED_NEEDS_ATTENTION` | `CANCELLED`), enforcing `BUCKET_BARRIER` or `PAIRED_BY_OPTION_TYPE` and RMS rejection retries. |
| `ChaserTask` | Active limit-order execution loop attached to a single child order chain, tracking target qty, cumulative filled qty, modification count (Cancel-and-Replace at 20), elapsed time, and safety-cap escalation. |
| `AuditEvent` | Immutable timestamped log record persisted in SQLite and broadcast via WebSocket to the UI Live Status Log. |
