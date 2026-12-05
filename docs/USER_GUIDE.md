# TradeGrid User Guide — Smart Options Execution & Risk Manager

TradeGrid is an automated execution and risk management terminal for **NSE (`NFO`) and BSE (`BFO`) index options** (`NRML` & `MIS`). It replaces fragile `MARKET` orders and LTP-based MTM with **5-level order-book Realizable MTM**, **freeze-safe hedged Order Baskets**, **global profit/loss/lock-and-trail triggers**, and a **Shorts-first Smart Limit Chaser exit engine**.

---

## 1. Quick Start & Modes (`PAPER` vs `LIVE`)

TradeGrid starts in **`PAPER`** mode by default so you can place simulated trades and verify risk rules safely before switching to real capital.

1. **Start Backend & Frontend:**
   - Backend (`http://localhost:9091`): run `cd backend && mvn spring-boot:run`
   - Frontend (`http://localhost:5173`): run `cd frontend && npm run dev`
2. **Paper Mode (Live Data + Simulated Trades):**
   - Orders placed from the **Order Basket** or exited via **Safe Exit** simulate fills, maintain simulated positions/closed trades in SQLite (`backend/data/tradegrid.db`), and compute P&L in real time using live market depth (when connected to your broker feed) or simulated ticks.
   - Use **`Clear Paper History`** in the **Positions** header (visible in `PAPER` mode whenever paper trades exist) to wipe temporary paper positions and closed history cleanly.
3. **Live Mode:**
   - Click **`Broker Auth`** in the Top Bar to authenticate your broker session (using `KITE_API_KEY` and `KITE_API_SECRET` configured on the backend).
   - Once connected (**`Broker Connected`**), click **`Switch to Live`** in the Top Bar to route real orders and track real-time broker positions and MTM.
   - Click **`Switch to Paper`** anytime to return to simulated execution.

---

## 2. Dashboard Tour

### A. Top Bar
- **Feed Source (`Sim` / `Live Feed`) & Trading Mode (`Paper` / `Live`) Toggles:**
  - **`Sim`:** Uses simulated strike/option prices (configurable speed & tick step in `Paper Sim`).
  - **`Live Feed`:** Uses live Zerodha Kite market ticks during market hours (**Mon–Fri, 9:15 AM – 3:45 PM IST**). Outside market hours, TradeGrid shows a **Market Closed** notification banner.
  - **`Paper`:** Simulated paper trading (works with either `Sim` or `Live Feed`, completely separate from real orders).
  - **`Live`:** Real broker execution—enabled **only** when `Sim` is OFF (`Live Feed` ON), `Paper` is OFF, and `Broker Connected`.
- **`Positions` & `Orders` Tabs:** Switch between your primary `Positions` workspace and the **`Orders`** page (auto-syncs both Order Basket and existing broker orders with live 5-level depth cards, `Chase Now`, manual Price/Lots editing, `↻` latest Bid sync, `Cancel Order`, and full **Order Basket** controls).
- **Feed Status (`LIVE` / `CONNECTING` / `FEED STALE`):** Green when WebSocket is connected and every open leg has received quotes within `3s`; red if depth is stale or a Short has an empty Ask book.
- **Safe Exit Controls:**
  - **Sequence Dropdown:** Choose **`All Shorts → Longs`** (default) or **`Interleaved Batches`**.
  - **`1-Click` Checkbox:** Unchecked = asks for **`Confirm Exit All`** before executing; Checked = fires immediately on click.
  - **`EXIT ALL (Safe Mode)` Button:** Closes all eligible (non-excluded) open positions via the Smart Limit Chaser.
  - **`Exit Settings` Button:** Opens the **Safe Exit Settings (MVP)** dialog (`Default Exit Sequence`, `Interleaved Batch Size (Lots)`, `Short Safety Cap (%)`, and `Long Step Interval (ms)`).
- **`Switch to Live` / `Switch to Paper`:** Toggles execution mode (Live switch appears once broker authentication succeeds).
- **`Paper Sim` (visible in `PAPER` mode):** Opens the **Paper Simulator** dialog to seed sample/custom positions, switch feed scenarios (`NORMAL`, `THIN_BOOK`, `STALE_FEED`, `ZERO_ASK`, `ZERO_BID`), or toggle simulated Short rejections.
- **`Broker Auth` / `Broker Connected`:** Opens the **TradeGrid Broker Session** dialog to log in, inspect expiry, or log out. Your encrypted daily token (AES-256-GCM) expires automatically at midnight IST.
- **`Dark` / `Light`:** Switches between dark and light themes.

### B. Live Index Ticker Strip
Directly beneath the Top Bar, TradeGrid displays live index prices and intraday change (`₹` and `%`) for:
- **NIFTY 50**
- **SENSEX**
- **BANKNIFTY**
- **INDIA VIX**

### C. Feed Stale Banner
When any open instrument stops receiving depth updates for `> 3s` or a Short position has an empty Ask book, a compact warning banner appears:
- **`Feed Stale — Auto-Exit Paused: Waiting for live quotes on <symbols>.`**
- Hover over the banner to inspect the full symbol list. Automated risk triggers pause until live quotes resume; manual `EXIT ALL` remains available.

### D. Global Risk Triggers Bar
Automates exits based on your **Open Realizable MTM** (excluding already-realized closed P&L).
- **Status Pill:** `DISARMED`, `ARMED`, `LOCKED`, `TRIGGERED (DISARMED)`, `PAUSED — STALE FEED`, or `RECOVERY PAUSED`.
- **Profit Target (₹):** Triggers a **Graceful Safe Exit** when Real MTM stays at or above target for the debounce window.
- **Loss Limit (₹):** Negative rupee threshold (e.g. `-15000`). Triggers an **Emergency Safe Exit** when breached past debounce.
- **Lock & Trail (`Configure Trail`):**
  - **Activation Profit (₹):** Profit level where the trailing floor activates (e.g. `+30000`).
  - **Initial Lock Floor (₹):** Minimum profit protected once activated (e.g. `+27500`).
  - **Trail Step Gain (+₹) / Trail Floor Raise (+₹):** Every `+X` gain above activation raises the active floor by `+Y`.
  - When active, a live **`Active Floor: +₹...`** badge appears.
- **Debounce (ms):** Continuous hold time required before a trigger fires (default `500ms`) so momentary spikes do not trigger false exits.
- **`Count excluded trades in P&L` Toggle:** Default **ON** (excluded positions still count toward global MTM). Toggle **OFF** to evaluate triggers only on **Eligible MTM**, with Eligible and Excluded MTM shown separately.
- **Actions:** Click **`Arm Triggers`** to enable monitoring, **`Apply & Keep Armed`** after editing armed thresholds, or **`Disarm`** to turn triggers off.

### E. Order Basket (Hedged Entry & Freeze-Limit Waves)
Click **`+ New Basket`** to build multi-leg option baskets cleanly without hitting exchange freeze limits or naked-short margin rejections:
- **Underlying / Expiry / ATM (±20 Strikes):** Select the underlying first (`NIFTY`, `BANKNIFTY`, `SENSEX`), choose the expiry, and adjust the ATM strike if needed. TradeGrid pre-loads **20 strikes above and 20 strikes below ATM** (50-point steps for NIFTY, 100-point steps for BANKNIFTY/SENSEX) for instant dropdown performance.
- **Leg Controls:**
  - Click the **`B`** / **`S`** pill to toggle `BUY` / `SELL`.
  - Choose the strike/instrument from the filtered chain.
  - Click the **`NRML`** / **`MIS`** pill to toggle product type.
  - Enter **Lots** and **Limit Price (`₹`)** (click the live **`Ask ₹...`** / **`Bid ₹...`** quote pill next to any leg to auto-fill its current quote), or use **`30L Spread`** / **`+ Add Leg`**, and **`×`** to remove a leg.
- **Hedged Execution Options:**
  - **`Hedged Sequence (Buys → Sells)`** (default ON).
  - **`All Buys → All Sells`** (`BUCKET_BARRIER`): Waits for all Buy legs in a wave to fill 100% before submitting Sell legs.
  - **`Pair CE / PE`** (`PAIRED_BY_OPTION_TYPE`): CE Buy fills immediately unlock CE Sell without waiting for PE Buy.
- **Wave Preview & Placement:** Displays the live freeze-limit breakdown (e.g. `30 lots -> 2 Interleaved Wave(s): 27L + 3L`) before you click **`Place Basket`**.
- **Active & Finished Bucket Cards:**
  - Monitor per-wave fill progress and any **Leg-In Alert** (Buy filled while Sell leg is resting or halted).
  - Use **`Chase Now`** on resting Sell slices, **`Retry Sell`** on halted buckets, or **`Cancel`** to stop remaining waves.
  - Remove completed/cancelled cards anytime with **`×`** on a card or **`Clear Finished`** in the Order Basket header.

### F. KPI Summary Strip
- **Realizable MTM (Open):** Live 5-level depth-weighted unrealized P&L (or **Eligible Realizable MTM** + **Excluded MTM** when `Count excluded trades in P&L` is OFF).
- **Realized Today:** Closed intraday P&L (tracked separately so it never distorts open risk triggers).
- **Last Evaluated:** Timestamp (`IST`) of the latest MTM snapshot.

### G. Positions (`Open` & `Closed` Tabs)
- **`Open (N)` Tab:** Lists active open positions with `Exclude` checkbox, `Product` (`NRML`/`MIS`), `Instrument`, `Qty.`, `Avg.`, `Real Price`, `Real P&L`, `Status` flags (`EXCLUDED`, `HEDGE PROTECTED`, `THIN_BOOK`, `STALE`, `NO ASK`, `ILLIQUID`), and a per-row **`Exit`** button (with inline **`Confirm Exit`** / **`Cancel`**) to close any single leg safely.
- **`Closed (N)` Tab:** Lists squared-off positions for the day (`Buy Qty`, `Sell Qty`, `Avg. Buy`, `Avg. Sell`, and `Realized P&L`).
- **`Sync`:** Pulls the latest open & closed positions from your broker (in `LIVE` mode, TradeGrid also syncs automatically on Kite order updates and every `5s` so trades placed or exited directly on the Kite app appear here).
- **`Clear Paper History`:** Shown in `PAPER` mode when paper trades exist to clear open/closed paper trade records.

### H. Activity Log
- Filter between **`All`** and **`Warn+`** events.
- Click **`Clear All`** to wipe log entries on demand.
- Stored in SQLite with automatic **7-day retention** (`AUDIT_RETENTION_DAYS = 7` in `TradeGridConstants.java`).

---

## 3. Common Trading Workflows

### Workflow 1: Entering a 30-Lot Hedged Spread Safely
1. Click **`+ New Basket`** in the **Order Basket** panel.
2. Select **Underlying** (`NIFTY`), verify **Expiry** and **ATM**, then click **`30L Spread`** (or build custom Buy/Sell legs).
3. Confirm the Wave Preview badge reads `30 lots -> 2 Interleaved Wave(s): 27L + 3L`.
4. Click **`Place Basket`**:
   - Wave 1 submits `27L Buy (1,755 qty)` → confirms 100% fill → submits `27L Sell (1,755 qty)`.
   - Wave 2 submits `3L Buy (195 qty)` → confirms 100% fill → submits `3L Sell (195 qty)`.
   - If a Sell leg is rejected due to margin propagation lag, TradeGrid retries up to **3 times**. If it rests unfilled, click **`Chase Now`** or **`Retry Sell`**.

### Workflow 2: Arming Global Profit, Loss & Lock-and-Trail Protection
1. In **Global Risk Triggers**, enable **`Profit Target (₹)`**, **`Loss Limit (₹)`**, and/or **`Lock & Trail`** (click **`Configure Trail`** to set `Activation Profit`, `Initial Lock Floor`, `Trail Step Gain`, and `Trail Floor Raise`).
2. Click **`Arm Triggers`**. The status pill turns green (`ARMED`).
3. Once any trigger fires, TradeGrid latches to **`TRIGGERED (DISARMED)`** so it never loops. Re-arm explicitly for your next trade cycle.

### Workflow 3: Excluding a Swing Leg Without Losing Hedge Protection
1. Check **`Exclude`** on a **Short** position row.
2. If a matching unexcluded Long hedge exists (same underlying, option type, same/later expiry, or linked via the same Entry Bucket), TradeGrid shows a **Margin Safety Guard** banner under that row.
3. Choose one:
   - Click **`Auto-Lock Matching Long Hedge`** to check `Exclude` on the Long hedge as well, OR
   - Leave the Long hedge unchecked: TradeGrid marks it **`HEDGE PROTECTED`** and skips it during automated/manual exits anyway, OR
   - Check **`Override — Allow Naked`** only if you intentionally want exits to liquidate the Long hedge while leaving the Short open.

### Workflow 4: Handling a Stuck Short Alarm
If a Short exit order cannot fill within its **Short Safety Cap** or is rejected:
1. Safe Exit enters **`HALTED_STUCK_SHORT`** and opens the **Stuck Short** critical modal + repeating alarm.
2. **All Long hedge exits halt immediately** so you never incur naked-short margin penalties.
3. Click **`Aggressive Fill`** to chase aggressively up to the safety cap, or **`Acknowledge`** after resolving manually on your broker terminal, then re-run **`EXIT ALL (Safe Mode)`**.

### Workflow 5: Going Live with Your Broker Account
1. Configure your broker API credentials before starting the backend:
   - `KITE_API_KEY`
   - `KITE_API_SECRET`
   - (Optional) `KITE_TOKEN_ENCRYPTION_SECRET` and `KITE_FRONTEND_REDIRECT_URL`
2. Click **`Broker Auth`** in the Top Bar and sign in via **`Login to Broker`**.
3. Once **`Broker Connected`** appears, click **`Switch to Live`** when ready to trade live capital.
   - *Tip:* Staying in **`PAPER`** mode while **`Broker Connected`** lets you test baskets and risk triggers against live broker market data without placing real orders.

---

## 4. Index Derivatives Lot Size & Freeze Limit Chart (Dec 2026)

All non-secret operational constants (lot sizes, freeze limits, strike steps, timings, 7-day log retention, and default mode) are defined in [`TradeGridConstants.java`](../backend/src/main/java/com/tradegrid/config/TradeGridConstants.java). Only environment secrets remain in `application.yml`.

| Index | Exchange | Lot Size | Freeze Limit | Max Lots/Order | Max Qty/Order |
|---|---|---|---|---|---|
| **NIFTY** | NSE (`NFO`) | 65 | 1,800 | 27 lots | 1,755 |
| **BANKNIFTY** | NSE (`NFO`) | 30 | 600 | 20 lots | 600 |
| **SENSEX** | BSE (`BFO`) | 20 | 1,000 | 50 lots | 1,000 |

Orders exceeding **Max Qty/Order** are automatically sliced into multiple lot-multiple requests by both the Order Basket and the Safe Exit engine.

---

## 5. Built-In Safety Invariants

- **Zero Raw `MARKET` Orders:** All automated entries and exits use `LIMIT` orders rounded to `₹0.05` ticks and clamped within circuit/LPP bands.
- **Anti-Flip Order Cancellation:** Before placing exit orders, Safe Exit cancels open working orders on eligible symbols and reconciles net quantities so racing fills cannot flip your position.
- **20-Modification Cancel-and-Replace Guard:** At modification `#20` (below exchange/broker mod caps), the chaser cancels, reconciles partial fills, and submits a fresh order for only the remaining quantity.
- **Stale-Feed Circuit Breaker:** If any eligible open leg stops receiving quotes for `> 3s` or a Short has `Ask = 0`, automated triggers pause (`PAUSED — STALE FEED`).
- **Crash / Restart `RECOVERY_PAUSED`:** After a backend restart, live MTM resumes immediately while armed triggers and running baskets pause in `RECOVERY_PAUSED` until you explicitly resume.

---

## 6. Troubleshooting & FAQ

- **Why are all automated triggers disarmed after an exit?**
  That is the **post-trigger latch** (`TRIGGERED (DISARMED)`). Click **`Arm Triggers`** when you are ready for the next position cycle.
- **Why does a row show `THIN_BOOK`?**
  Your net quantity exceeds the total size across the top 5 depth levels; TradeGrid prices the overflow conservatively at Level 5.
- **Why does `Switch to Live` not appear?**
  `Switch to Live` appears only after **`Broker Auth`** completes with a valid daily broker session (**`Broker Connected`**).
- **Where is state stored?**
  Audit logs (7-day retention), risk policy settings, exit settings, position exclusions, order baskets, and temporary paper trades are stored in `backend/data/tradegrid.db` (SQLite WAL mode).
