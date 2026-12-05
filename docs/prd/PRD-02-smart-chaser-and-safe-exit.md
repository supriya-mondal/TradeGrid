# PRD-02 (Vertical Slice 2): Anti-Slippage Smart Limit Chaser & Safe Exit Sequence

- **Vertical Slice:** 2 of 4
- **Depends On:** [PRD-01](./PRD-01-broker-adapter-and-real-mtm-dashboard.md)
- **Related ADRs:** [ADR-004](../adr/ADR-004-position-exclusion-and-safe-exit-sequence.md), [ADR-005](../adr/ADR-005-smart-limit-chaser-and-persistence.md)
- **Status:** Ready for Implementation

---

## 1. Objective
Deliver reliable, zero-naked-short automated liquidation triggered manually via the big red **`[EXIT ALL (Safe Mode)]`** button, powered by the **Anti-Slippage Smart Limit Chaser** and the **Safe Exit State Machine**.

---

## 2. In-Scope User Stories
1. **Manual Safe Exit Trigger:** As a trader, I can click **`[EXIT ALL (Safe Mode)]`** (with optional fast confirmation or 1-click toggle) to safely liquidate all eligible open index option positions without raw `MARKET` orders.
2. **Anti-Flip Order Cancellation:** Before placing any exit orders, the system cancels all open working SL/Target orders on eligible symbols, waits for cancel confirmation, and reconciles exact remaining net quantities from the broker so a racing SL fill never flips my position.
3. **Strict Shorts-First Sequencing (and Optional Interleaved Batching):**
   - Default (`ALL_SHORTS_THEN_ALL_LONGS`): Close 100% of eligible Shorts first (auto-sliced by freeze quantity / configured batch size), confirm all Shorts are flat, then close all eligible Longs.
   - Optional (`INTERLEAVED_BATCHES`): User-selectable toggle + configurable batch size (e.g., `5 lots`) to close `N` Short lots → confirm → close `N` Long lots → repeat.
4. **Smart Limit Chaser (Shorts vs Longs):**
   - **Shorts:** Start at `Best Ask + bufferTicks` (default `1–2 ticks`), re-price every `500ms`, escalate after `3s` (or immediately in `EMERGENCY` mode) to `Short Safety Cap = max(Best Ask * (1 + 2%), Best Ask + ₹2.00)` rounded to `₹0.05` and clamped to exchange circuit/LPP band.
   - **Longs:** Start at `Best Bid` (or Mid-Price), step strictly `1 tick (₹0.05)` downward from the current limit every `1.5s`, floored at `₹0.05`. Provide a manual **"Aggressive Fill"** button per active Long chase.
5. **Broker 25-Modification Cap Protection:** At `20` modifications on any broker order, the chaser automatically cancels, reconciles filled qty, and places a fresh order for the remaining qty (no double fills).
6. **Zero-Naked-Short Stuck-Order Safety:** If any Short leg is rejected or fails to fill past its Safety Cap, the engine **halts ALL Long exits completely** and triggers a loud visual + audio alarm for manual intervention.

---

## 3. Technical Specification (End-to-End)

### 3.1 Backend (Java / Spring Boot)
- **Smart Limit Chaser (`com.tradegrid.execution.chaser`):**
  - `ChaserConfig`: `shortBufferTicks` (default 2), `shortRepriceMs` (500), `shortEscalationMs` (3000), `shortSafetyCapPct` (0.02), `shortSafetyCapMinRupees` (2.00), `longStartMode` (`BEST_BID` | `MID_PRICE`), `longStepIntervalMs` (1500), `longStepTicks` (1), `maxModsBeforeReplace` (20), `tickSize` (0.05).
  - `ChaserTask` state machine: `PLACING` → `CHASING` → `CANCEL_REPLACING` → `ESCALATED_SAFETY_CAP` → `FILLED` | `FAILED_STUCK` | `CANCELLED`.
  - Respects broker rate-limit token bucket (e.g., Kite max 10 orders/sec) to avoid `429 Too Many Requests` rejections.
  - Paper Adapter simulation supports configurable partial fills, moving order book, delayed fills, and forced rejections to deterministically test every branch.
- **Safe Exit Orchestrator (`com.tradegrid.execution.exit`):**
  - `SafeExitExecution` states:
    1. `CANCELLING_OPEN_ORDERS` — cancel open orders for eligible symbols; wait for terminal status (bounded timeout).
    2. `RECONCILING_POSITIONS` — re-fetch broker positions and recompute exact exit quantities (`Anti-Flip Invariant`).
    3. `CLOSING_SHORTS` — slice by exchange freeze qty / batch size; dispatch Short `ChaserTask`s in parallel (rate-limited).
    4. `HALTED_STUCK_SHORT` — entered if *any* Short fails/stalls past Safety Cap; **blocks transition to `CLOSING_LONGS`** and emits critical alarm event.
    5. `CLOSING_LONGS` — entered only after 100% of Shorts in current batch (or all Shorts in `ALL_SHORTS_THEN_ALL_LONGS` mode) are confirmed flat.
    6. `COMPLETED` — emit summary `AuditEvent` with realized slippage vs decision-time Real MTM.
  - Persists execution records and child order chains in SQLite (`safe_exit_runs`, `execution_orders`).
- **APIs:**
  - `POST /api/v1/exit/all` — triggers manual Safe Exit (`mode: GRACEFUL | EMERGENCY`, `sequenceMode: ALL_SHORTS_THEN_ALL_LONGS | INTERLEAVED_BATCHES`, `batchLots`).
  - `POST /api/v1/chaser/{chaserId}/aggressive-fill` — manual override for a slow Long chaser.
  - `GET /api/v1/settings/chaser` & `PUT /api/v1/settings/chaser` — configure chaser & batch settings.

### 3.2 Frontend (React + Vite + TypeScript)
- **Top Bar:** Big red **`[EXIT ALL (Safe Mode)]`** button + Exit Sequence mode selector (`All Shorts → All Longs` vs `Interleaved Batches`) + settings drawer for chaser parameters.
- **Active Exit Progress Banner:** Live step tracker (`Step 1: Cancelling Orders` → `Step 2: Closing Shorts (2/2)` → `Step 3: Closing Longs (1/2)`) with per-leg chaser price, modification count, and `Aggressive Fill` button for active Longs.
- **Stuck-Short Critical Alarm Modal + Audio Alert:** High-contrast alert when `HALTED_STUCK_SHORT` triggers, listing the stuck Short leg and confirming Long hedges remain safely open.
- **Live Status Log:** Streams every placement, re-price tick, cancel-and-replace, fill, and step transition.

---

## 4. Acceptance Criteria & Verification Tests
1. **Unit Tests:**
   - `ShortSafetyCapTest`: verifies `₹10` option uses `+₹2.00` floor (`₹12.00`), `₹300` option uses `+2%` (`₹306.00`), all rounded to `₹0.05` and clamped to upper circuit.
   - `LongChaserStepTest`: verifies strict 1-tick (`₹0.05`) step down every `1.5s` even if Best Bid drops `₹5.00`, floored at `₹0.05`.
   - `CancelAndReplaceTest`: verifies at modification #20, chaser cancels, reconciles partial fill (e.g., 10 of 27 filled), and places fresh order for exactly 17 lots (never 27).
   - `AntiFlipReconciliationTest`: simulates an open SL order filling while Step 1 cancel is in-flight; confirms exit qty drops to `0` and no reversal order is placed.
   - `ZeroNakedShortInvariantTest`: simulates 1 Short rejection while another Short fills; confirms state enters `HALTED_STUCK_SHORT` and **zero** Long exit orders are submitted.
2. **End-to-End Paper Test:**
   - Trigger `[EXIT ALL (Safe Mode)]` on 27L Short + 27L Long in both `ALL_SHORTS_THEN_ALL_LONGS` and `INTERLEAVED_BATCHES` (5 lots) modes; verify exact execution sequence and SQLite audit trail.
