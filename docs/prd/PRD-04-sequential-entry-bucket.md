# PRD-04 (Vertical Slice 4): Sequential Entry Bucket (Freeze-Safe Interleaved Waves)

- **Vertical Slice:** 4 of 4
- **Depends On:** [PRD-01](./PRD-01-broker-adapter-and-real-mtm-dashboard.md), [PRD-02](./PRD-02-smart-chaser-and-safe-exit.md), [PRD-03](./PRD-03-global-risk-triggers-and-exclusion.md)
- **Related ADRs:** [ADR-002](../adr/ADR-002-sequential-entry-bucket-execution.md), [ADR-005](../adr/ADR-005-smart-limit-chaser-and-persistence.md)
- **Status:** Ready for Implementation

---

## 1. Objective
Deliver the **Sequential Entry Bucket** end-to-end so traders can enter large multi-leg hedged index option structures (e.g., 27 lots NIFTY 27000 CE Buy → 27 lots NIFTY 26000 CE Sell) safely in **freeze-quantity-safe interleaved waves** at exact desired limit prices (or with optional Smart Limit Chaser), capturing full exchange margin benefit without manual juggling.

---

## 2. In-Scope User Stories
1. **Build Multi-Leg Entry Bucket:** As a trader, I can add Buy (Long) and Sell (Sell/Short) index option legs (`Symbol`, `NRML/MIS`, `Buy/Sell`, `Lots`, `Desired Limit Price`, optional `Use Smart Chaser` toggle) into a single Entry Bucket.
2. **Select Execution Sequence & Barrier Mode:**
   - Toggle **`[Execute Sequentially: Longs First → Shorts Next]`** (default ON).
   - Multi-leg barrier selector: **`Bucket Barrier (All Buys → All Sells)`** (default) or **`Pair by Option Type (CE→CE, PE→PE)`** for Iron Condors / Strangles.
3. **Automatic Interleaved Freeze-Safe Waves:**
   - If any leg exceeds the exchange freeze quantity (e.g., 27 lots NIFTY with 24-lot freeze), the engine automatically splits the bucket into proportional waves (Wave 1: 24 lots, Wave 2: 3 lots).
   - For each wave: submit Wave Buy order(s) → wait for **100% Buy fill** → immediately submit Wave Sell order(s) → wait for Wave Sell completion → start next Wave.
   - *(MVP intentionally waits for 100% of each wave's Buy order to fill — no Match-Partial mode).*
4. **Margin-Lag Rejection Resilience:** If the broker rejects a Wave Sell order right after the Wave Buy fills (e.g., 200–500ms Kite RMS margin propagation lag), the engine retries up to **3 times (~500ms backoff, ~1.5s total)**. If still rejected, the bucket transitions to **`HALTED_NEEDS_ATTENTION`**, alerts me loudly, and **keeps the filled Long hedge open**.
5. **Leg-In Unfilled Sell Controls:** If a Wave Buy fills and the Wave Sell rests unfilled at my desired limit price, the order stays live at my limit while the UI highlights the leg-in state with 1-click **`[Chase Now]`** and **`[Cancel Wave/Bucket]`** actions.
6. **Automatic Bucket-to-Hedge Linking:** Filled Buy and Sell legs from the same Entry Bucket are recorded as linked hedges so Slice 3's Hedge Margin Safety Guard recognizes them immediately.

---

## 3. Technical Specification (End-to-End)

### 3.1 Backend (Java / Spring Boot)
- **Wave Planner (`com.tradegrid.execution.bucket.WavePlanner`):**
  - Looks up each leg's exchange freeze quantity from `InstrumentMaster` (fallback to configurable index freeze table).
  - Decomposes bucket legs into `K` ordered `ExecutionWave`s such that every leg slice in every wave is `<= freezeQty` and exact lot totals sum to user-requested lots.
- **Sequential Bucket State Machine (`com.tradegrid.execution.bucket`):**
  - States per `EntryBucket`: `DRAFT` → `RUNNING` → `COMPLETED` | `HALTED_NEEDS_ATTENTION` | `CANCELLED` | `RECOVERY_PAUSED`.
  - States per `ExecutionWave`: `PENDING` → `BUY_SUBMITTED` → `BUY_FILLED` → `SELL_SUBMITTED` → `COMPLETED` | `HALTED_NEEDS_ATTENTION` | `CANCELLED`.
  - **Barrier Logic:**
    - `BUCKET_BARRIER`: All Buy legs in Wave `i` reach `COMPLETE` → trigger all Sell legs in Wave `i`.
    - `PAIRED_BY_OPTION_TYPE`: CE Buy leg(s) in Wave `i` reach `COMPLETE` → immediately trigger CE Sell leg(s) in Wave `i`; PE Buy leg(s) independently unlock PE Sell leg(s).
  - **Entry Order Pricing:**
    - Default: `LIMIT` order at user's exact `desiredLimitPrice` (rounded to `₹0.05` tick).
    - Optional per-leg `useChaser = true`: delegates that leg to `ChaserTask` (with user-specified max buy ceiling / min sell floor if desired).
  - **Retry Logic on Sell Rejection:**
    - Classify retryable RMS/margin rejections vs hard non-retryable rejections (e.g., invalid symbol, market closed).
    - Retry retryable Sell rejections up to `3` attempts with `500ms` delay; log each retry to `AuditEvent`.
    - On exhausted retries, set `HALTED_NEEDS_ATTENTION`, keep Long hedge untouched, emit high-priority UI alert.
  - **Persistence:** SQLite tables `entry_buckets`, `entry_bucket_legs`, `execution_waves`, `bucket_hedge_links`.
- **APIs:**
  - `POST /api/v1/buckets` — validate & execute Entry Bucket (returns computed Wave preview / bucket ID).
  - `POST /api/v1/buckets/preview` — dry-run wave breakdown (shows exact Wave 1 / Wave 2 lot splits before submitting).
  - `POST /api/v1/buckets/{bucketId}/legs/{legId}/chase` — 1-click **"Chase Now"** on a resting Buy or Sell leg.
  - `POST /api/v1/buckets/{bucketId}/cancel` — cancel pending/unfilled waves (keeps already-filled positions untouched).
  - `POST /api/v1/buckets/{bucketId}/retry-sell` — manually retry a `HALTED_NEEDS_ATTENTION` Sell leg after trader adds funds/adjusts price.

### 3.2 Frontend (React + Vite + TypeScript)
- **Entry Bucket Builder Panel:**
  - Symbol search/picker (filtered to NFO/BFO index options, showing live Best Bid / Best Ask next to the price box).
  - Add/remove legs: `Symbol`, `NRML/MIS`, `Buy/Sell`, `Lots`, `Desired Limit Price`, `[Chaser]` toggle.
  - Toggle: **`[Execute Sequentially: Longs First → Shorts Next]`** + Barrier dropdown (`All Buys → All Sells` vs `Pair CE / PE`).
  - Live **Wave Preview** badge (e.g., *"27 lots → 2 Interleaved Waves: 24L + 3L"*).
  - **`[Place Bucket Order]`** button.
- **Active Buckets Monitor:**
  - Real-time wave progress tracker (e.g., *"Wave 1/2: Buy 24L 27000 CE Filled → Selling 24L 26000 CE @ ₹145.00 (Resting)"*).
  - Prominent **Leg-In Alert** highlight whenever Buy is filled and Sell is resting or halted, with 1-click **`[Chase Now]`**, **`[Retry Sell]`**, and **`[Cancel]`** buttons.

---

## 4. Acceptance Criteria & Verification Tests
1. **Unit Tests:**
   - `WavePlannerTest`: 27L NIFTY (24L freeze) → Wave 1 (`24L Buy / 24L Sell`), Wave 2 (`3L Buy / 3L Sell`); verifies sums match exactly and no slice exceeds freeze limit.
   - `BucketBarrierTest`: Iron Condor in `BUCKET_BARRIER` waits for both CE & PE Buys before any Sell; in `PAIRED_BY_OPTION_TYPE`, CE Buy fill immediately unlocks CE Sell while PE Buy is still resting.
   - `SellRejectionRetryTest`: Broker rejects Sell twice for margin lag then accepts on attempt 3 → Wave succeeds; rejects 3 times → transitions to `HALTED_NEEDS_ATTENTION` and Long hedge remains open.
   - `LegInChaseTest`: Buy fills, Sell rests unfilled → clicking `Chase Now` delegates remaining qty to `ChaserTask` and completes Wave 1 before advancing to Wave 2.
2. **End-to-End Paper Test:**
   - Submit 27-lot NIFTY Bull Put / Bear Call spread via React UI in Paper Mode; observe Wave 1 Buy → Fill → Sell → Fill → Wave 2 Buy → Fill → Sell → Fill, verify positions appear in Positions Table with live Real MTM and linked hedge metadata.
