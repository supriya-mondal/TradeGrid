# TradeGrid User Guide — Smart Options Execution & Risk Manager

TradeGrid is an automated execution and risk management terminal for **NSE (`NFO`) and BSE (`BFO`) index options** (`NRML` & `MIS`). It replaces fragile `MARKET` orders and LTP-based MTM with **5-level order-book Realizable MTM**, **freeze-safe interleaved entry buckets**, **global profit/loss/lock-and-trail triggers**, and a **Shorts-first Smart Limit Chaser exit engine**.

---

## 1. Quick Start (5-Minute Paper Mode Walkthrough)

You can test every feature risk-free in **PAPER** mode (the default startup mode) before connecting a live Zerodha Kite account.

1. **Start Backend & Frontend:**
   - Backend (`http://localhost:8080`): run `cd backend && mvn spring-boot:run`
   - Frontend (`http://localhost:5173`): run `cd frontend && npm run dev`
2. **Load a Sample 27-Lot Position:**
   - Click **`Paper Sim`** in the Top Bar (or **`Load 27L NIFTY Preset`** in the empty Positions Table).
   - This seeds a `27L NIFTY26000CE Short` + `27L NIFTY27000CE Long` hedge pair and starts live synthetic 5-level depth ticks.
3. **Watch Live Realizable MTM:**
   - Look at the **KPI Strip** and **Positions Table**: P&L is computed by sweeping live 5-level Bids/Asks for your full quantity—not just LTP.
4. **Test Safe Exit:**
   - Click **`EXIT ALL (Safe Mode)`** in the Top Bar (and confirm if `1-Click` is unchecked).
   - Watch the **Safe Exit Progress Banner** cancel working orders, close all Short slices first, confirm flat, and then close Long slices smoothly—never using raw `MARKET` orders.

---

## 2. Dashboard Tour

### A. Top Bar
- **Mode Chip (`PAPER` / `LIVE`):** Shows whether orders route to the local Paper Simulator or Zerodha Kite Connect.
- **Feed Status Dot (`LIVE` / `FEED STALE`):** Green when WebSocket is connected and every open leg has received depth within `3s`; red if any leg is stale or has `Ask = 0`.
- **Safe Exit Controls:**
  - **Sequence Dropdown:** Choose **`All Shorts → Longs`** (default) or **`Interleaved Batches`** (closes `N` lots of Shorts then `N` lots of Longs repeatedly).
  - **`1-Click` Checkbox:** Unchecked = asks for confirmation before exiting; Checked = fires immediately on click.
  - **`EXIT ALL (Safe Mode)` Button:** Liquidates all **eligible** (non-excluded) open positions via the Smart Limit Chaser.
  - **`Chaser Settings` Button:** Opens the Smart Limit Chaser configuration drawer (intervals, buffer ticks, Safety Cap %, Long start mode, cancel-replace threshold, and batch lot size).
- **`Paper Sim` / `Kite Auth` / `Dark|Light`:** Seed test positions/depth anomalies (`THIN_BOOK`, `STALE_FEED`, `ZERO_ASK`, `ZERO_BID`), authenticate Zerodha Kite, or toggle theme.

### B. Global Risk Triggers Bar
Automates exits based on your **Open Unrealized Real MTM** (excluding already-realized closed P&L).
- **Status Pill:** `DISARMED`, `ARMED`, `LOCKED`, `TRIGGERED (DISARMED)`, `PAUSED — STALE FEED`, or `RECOVERY PAUSED`.
- **Profit Target (₹):** Triggers a **Graceful Safe Exit** when Real MTM stays at or above target for the debounce window.
- **Loss Limit (₹):** Negative rupee threshold (e.g. `-15000`). Triggers an **Emergency Safe Exit** (Shorts jump immediately to Safety Cap) when breached past debounce.
- **Lock & Trail (`Configure Trail`):**
  - **Activation Profit:** Profit level where the lock engages (e.g. `+30,000`).
  - **Initial Lock Floor:** Initial minimum profit protected once activated (e.g. `+27,500`).
  - **Trail Step Gain / Trail Floor Raise:** Every `+X` gain above activation raises the active floor by `+Y`.
  - When active, a live **`Active Floor: +₹...`** badge appears.
- **Debounce (ms):** Continuous hold time required before a trigger fires (default `500ms`) so 100ms freak ticks never stop you out.
- **`Include Excluded in Global MTM` Toggle:** Default **ON** (excluded positions still count toward global MTM). Toggle **OFF** to evaluate triggers only on **Eligible MTM**, with Eligible and Excluded MTM displayed separately in the KPI strip.

### C. Sequential Entry Bucket (Freeze-Safe Waves)
Click **`+ New Entry Bucket`** to build multi-leg hedged spreads without hitting exchange freeze limits or naked-short margin rejections:
- **Underlying / Expiry / ATM Strike (±20) Picker:** Select the index first (`NIFTY`, `BANKNIFTY`, `SENSEX`, etc.). TradeGrid automatically pre-loads only **20 strikes above and 20 strikes below the ATM strike** (50-point steps for NIFTY, 100-point steps for BANKNIFTY/SENSEX) so the dropdown stays instant.
- **Sequential & Barrier Modes:**
  - **`Execute Sequentially: Longs First → Shorts Next`** (default ON).
  - **`Bucket Barrier`:** Waits for **all** Buy legs in Wave `i` to fill 100% before submitting **any** Sell leg in Wave `i`.
  - **`Pair by Option Type (CE→CE, PE→PE)`:** Useful for Iron Condors/Strangles—CE Buy fills immediately unlock CE Sell without waiting for PE Buy.
- **Wave Preview Badge:** Live breakdown before placing orders (e.g., `27 lots -> 2 Interleaved Wave(s): 24L + 3L`).
- **Active Buckets Monitor:** Shows per-wave progress, resting Sell **Leg-In Alerts**, and 1-click **`Chase Now`**, **`Retry Sell`**, and **`Cancel`** buttons.

### D. Positions Table & KPI Strip
- **Realizable MTM (Open):** Live 5-level depth-weighted unrealized P&L.
- **Realized Today:** Closed intraday P&L (shown separately; never shifts open risk triggers).
- **Row Checkboxes (`Exclude`):** Check any row to exclude that whole instrument from Global Profit/Loss/Lock triggers and manual `EXIT ALL`.
- **Status Badges:**
  - `EXCLUDED`: Skipped by all global & manual Safe Exits.
  - `HEDGE PROTECTED`: An unexcluded Long leg automatically protected because it hedges an excluded Short.
  - `THIN_BOOK`: Position size exceeds top 5 depth levels; overflow is valued at Level 5.
  - `STALE` / `NO ASK` / `ILLIQUID`: Depth > 3s old, empty Short Ask book, or zero Long Bid book.

### E. Live Status Log
Streams every order placement, chaser re-price tick, cancel-and-replace at modification #20, risk trigger, and recovery event in real time from SQLite + WebSocket.

---

## 3. Common Trading Workflows

### Workflow 1: Entering a 27-Lot Hedged Spread Safely
1. Click **`+ New Entry Bucket`**.
2. Choose **Underlying** (`NIFTY`), verify **Expiry** and **ATM Strike** (adjust ATM manually if desired).
3. Click **`Load 27L NIFTY Spread`** (or configure your own `BUY` and `SELL` legs, `Lots`, `Desired Limit Price`, and optional `Chaser`).
4. Confirm the **Wave Preview** reads `27 lots -> 2 Interleaved Wave(s): 24L + 3L`.
5. Click **`Place Bucket Order`**.
   - Wave 1 submits `24L Buy` → waits for 100% fill → submits `24L Sell`.
   - If the Sell order is rejected due to broker RMS margin propagation lag, TradeGrid automatically retries up to **3 times** (~500ms apart).
   - If a Sell order rests unfilled at your limit price, a **Leg-In Alert** highlights it—click **`Chase Now`** to hand it to the Smart Limit Chaser, or **`Cancel`** to stop remaining waves while keeping filled Long hedges open.

### Workflow 2: Arming Global Profit, Loss & Lock-and-Trail Protection
1. In the **Global Risk Triggers** bar, check **`Profit Target (₹)`** and/or **`Loss Limit (₹)`** and/or **`Lock & Trail`**.
2. If using Lock & Trail, click **`Configure Trail`** and set `Activation Profit`, `Initial Lock Floor`, `Trail Step Gain`, and `Trail Floor Raise`.
3. Click **`Arm Triggers`**. The status pill turns green (`ARMED`).
4. Once any trigger fires, TradeGrid automatically latches to **`TRIGGERED (DISARMED)`** so it never fires in a loop. Re-arm explicitly when starting your next trade cycle.

### Workflow 3: Excluding a Swing Leg Without Losing Margin Hedge Protection
1. Check the **`Exclude`** box on a **Short** position row (e.g., `NIFTY26000CE`).
2. If you have a matching Long hedge (same underlying, same `CE`/`PE`, same or later expiry, or linked via the same Entry Bucket) that is still unexcluded, TradeGrid displays a **Margin Safety Guard** warning directly under the Short row.
3. Choose one:
   - Click **`Auto-Lock Matching Long Hedge`** to check `Exclude` on the Long hedge as well, OR
   - Leave the Long hedge unchecked: TradeGrid automatically marks it `HEDGE PROTECTED` and skips it during exits anyway, OR
   - Check **`Override — Allow Naked`** only if you intentionally want Global Exit to liquidate the Long hedge while leaving the Short open.

### Workflow 4: Handling a Stuck Short Alarm
If a Short exit order is rejected or cannot fill past its **Short Safety Cap** (`max(BestAsk × 1.02, BestAsk + ₹2.00)`):
1. Safe Exit enters **`HALTED_STUCK_SHORT`** and triggers a critical modal + repeating audio alarm.
2. **All Long hedge exits are halted immediately** so you never incur naked-short margin penalties.
3. Resolve the stuck Short on your broker terminal (or clear simulated rejection in `Paper Sim`), acknowledge the alarm, and re-run **`EXIT ALL (Safe Mode)`**.

### Workflow 5: Going Live with Zerodha Kite Connect
1. Set environment variables before starting the backend:
   - `KITE_API_KEY`
   - `KITE_API_SECRET`
   - (Optional) `KITE_TOKEN_ENCRYPTION_SECRET` and `KITE_FRONTEND_REDIRECT_URL`
2. Click **`Kite Auth`** in the Top Bar, complete Zerodha login, and return to TradeGrid. Your daily access token is stored encrypted in SQLite (`backend/data/tradegrid.db`).
3. Click **`Switch to Live`** in the Top Bar when ready to trade live capital.
   - *Tip:* Stay in **`PAPER`** mode even while Kite is authenticated to test strategies against live Kite market depth ticks without placing real orders.

---

## 4. Built-In Safety Invariants

- **Zero Raw `MARKET` Orders:** Every automated entry chase and exit uses `LIMIT` orders rounded to `₹0.05` ticks and clamped to exchange circuit/LPP bands.
- **Anti-Flip Order Cancellation:** Before placing exit orders, Safe Exit cancels all working SL/Target orders on eligible symbols, waits for cancel confirmation, and re-reconciles net quantities so racing fills cannot flip your position.
- **20-Modification Cancel-and-Replace Guard:** At modification `#20` (below Kite's 25-mod cap), the chaser cancels, reconciles partial fills, and places a fresh order for only the remaining quantity.
- **Stale-Feed Circuit Breaker:** If any eligible open leg's depth feed stops for `> 3s` or a Short has `Ask = 0`, automated risk triggers pause (`PAUSED — STALE FEED`). Manual `EXIT ALL` remains available.
- **Crash / Restart `RECOVERY_PAUSED`:** If the backend restarts while automation or an entry bucket was active, live MTM resumes immediately while automated triggers and in-flight buckets pause in `RECOVERY_PAUSED` until you click **Resume**.

---

## 5. Troubleshooting & FAQ

- **Why are all automated triggers disabled right after an exit?**
  That is the **post-trigger latch** (`TRIGGERED_DISARMED`). Re-arm triggers in the Global Risk Triggers bar when you are ready for the next position.
- **Why does the Positions Table show `THIN_BOOK`?**
  Your net position size exceeds the total quantity across the top 5 levels of the order book. TradeGrid prices the overflow at Level 5 and alerts you to thin liquidity.
- **Why does `Switch to Live` not appear?**
  `Switch to Live` appears only after `Kite Auth` succeeds with a valid daily Zerodha Kite session.
- **Where is state stored?**
  All audit events, risk policy settings, chaser settings, position exclusions, entry buckets, and paper positions are persisted in `backend/data/tradegrid.db` (SQLite WAL mode).
