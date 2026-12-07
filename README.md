# TradeGrid — Guide

TradeGrid is a **safety-first trading dashboard** for Indian index options (**NIFTY**, **BANKNIFTY**, and **SENSEX**).

Normally, placing big option trades or closing everything in a hurry can go wrong: brokers reject large orders, "Market" orders can fill at terrible prices, or closing your safety net before closing your risky trade can trigger huge margin penalties. TradeGrid handles all of that automatically in the background.

---

## 1. Try It Safely First (Practice / Paper Mode)

TradeGrid starts in **`PAPER` mode** by default. Nothing uses real money until you explicitly connect your broker and switch to `LIVE`.

### Start the App
Open two terminals:

1. **Start the Backend (Engine):**
   ```powershell
   cd backend
   mvn spring-boot:run
   ```
   *(Optional — for slower, easier-to-watch simulated price ticks when practicing off-hours:)*
   ```powershell
   mvn spring-boot:run "-Dspring-boot.run.arguments=--tradegrid.paper.synthetic-tick-interval-ms=2000"
   ```

2. **Start the Frontend (Dashboard):**
   ```powershell
   cd frontend
   npm run dev
   ```

3. Open your browser to **`http://localhost:5173`**.

> **Tip:** In `PAPER` mode, click **`Paper Sim`** in the top bar anytime to load a sample 30-lot trade, test slow/thin market conditions, or simulate a stuck order. Click **`Clear Paper History`** in the Positions header to wipe practice trades and start fresh.

---

## 2. Everyday Guide to the Dashboard

### A. Top Bar & Live Index Strip
- **Feed Source (`Sim` vs `Live Feed`):**
  - **`Sim`:** Moves strike and option prices in simulation (speed & step size configurable in `Paper Sim`).
  - **`Live Feed`:** Streams real market prices from Kite during market hours (**Mon–Fri, 9:15 AM – 3:45 PM IST**). Outside those hours, a **Market Closed** notice appears.
- **Trading Mode (`Paper` vs `Live`):**
  - **`Paper`:** Safe practice trading (works with either `Sim` or `Live Feed`, completely separate from real money).
  - **`Live`:** Real money execution—only allowed when **`Live Feed` is ON (`Sim` OFF)**, **`Paper` is OFF**, and **`Broker Connected`**.
- **Feed Health (`LIVE` vs `FEED STALE`):**
  - Green **`LIVE`** means price quotes are fresh.
  - Red **`FEED STALE`** means prices stopped updating for more than 3 seconds (auto-triggers pause so you aren't exited on bad data).
- **Index Strip:** Just below the top bar, you'll see live prices for **NIFTY 50**, **SENSEX**, **BANKNIFTY**, and **INDIA VIX**.
- **`Paper Sim` (in `PAPER` mode):** Practice simulator controls (load sample positions, test thin books or stale feeds, or simulate order rejections).
- **`Broker Auth` / `Broker Connected`:** Connect your Zerodha Kite account, check when your daily login expires, or log out.
- **`Dark` / `Light`:** Switch between dark and light screen themes.

---

### B. Entering Multi-Leg Trades Safely (`+ New Basket`)
When you want to enter a spread (for example, buying a protective option and selling another option):

1. Click **`+ New Basket`**.
2. Pick your **Index** (`NIFTY`, `BANKNIFTY`, or `SENSEX`), **Expiry**, and **ATM Strike**.
3. Click **`30L Spread`** for a quick example, or build your own legs:
   - Click **`B` / `S`** to switch between **Buy** and **Sell**.
   - Pick the strike from the dropdown.
   - Click **`NRML` / `MIS`** to choose overnight (`NRML`) or intraday (`MIS`).
   - Enter **Lots** and **Limit Price (`₹`)**.
   - **Shortcut:** Click the small **`Ask ₹...`** or **`Bid ₹...`** button next to the price box to auto-fill the current market price instead of typing it by hand.
4. Click **`Place Basket`**.

**Why TradeGrid does this better than manual ordering:**
- **Splits big orders automatically:** Exchanges block orders above a certain size ("freeze limit"). TradeGrid splits a 30-lot NIFTY trade into **27 lots + 3 lots** automatically.
- **Buys protection first:** With **`Hedged Sequence (Buys → Sells)`** checked, TradeGrid waits for your **Buy** (protection) leg to fill before placing your **Sell** leg—saving margin and preventing rejections.
- **If a Sell order is waiting:** You'll see a **Leg-In Alert**. Click **`Chase Now`** to let TradeGrid gently adjust the price until it fills, **`Retry Sell`** if it halted, or **`Cancel`** to stop remaining waves. Or switch to **`Orders`** in the top bar—any waiting orders from your basket *or* placed directly on your broker app sync there automatically with the live 5-level order book, **`Chase Now`**, **`↻`** Bid sync, manual Price/Lots **`Update Order`**, **`Cancel Order`**, and full **Order Basket** controls.
- **Duplicate Trade Notice:** If you pick a strike and side that is already open in your live positions (for example, the same strike is already bought), TradeGrid shows a **`Duplicate Trade Notice`** popup with an **`OK`** button so you don't double up by accident—it never blocks or changes your order automatically.

---

### C. Seeing Your True Profit & Loss (`Open` & `Closed` Tabs)
- **Realizable MTM (Open):** Most apps calculate profit/loss from the "Last Traded Price" (LTP), which can be misleading for big quantities. TradeGrid checks the actual top 5 buyers/sellers in the order book so you see what you would *actually* get if you closed right now.
- **Realized Today:** Profit or loss already locked in from trades you closed today.
- **`Open (N)` Tab:** Shows your active trades and helpful warning badges:
  - `OK` — Healthy and live.
  - `THIN_BOOK` — Your trade is bigger than the top 5 order-book levels.
  - `STALE` / `NO ASK` / `ILLIQUID` — Prices are delayed or buyers/sellers are missing.
- **`Closed (N)` Tab:** Shows finished trades with **Buy Qty**, **Sell Qty**, **Avg. Buy**, **Avg. Sell**, and **Realized P&L**.
- **Works with trades placed on Kite too:** In `LIVE` mode, TradeGrid automatically pulls trades you placed or exited directly on the Zerodha Kite app/website (and you can click **`Sync`** anytime). You can also close any single row with its **`Exit`** → **`Confirm Exit`** button.

---

### D. Automatic Profit & Loss Safety Nets (`Global Risk Triggers`)
Set rules so TradeGrid watches your open profit/loss and exits automatically if a goal or loss limit is hit:

1. **Profit Target (`₹`):** Automatically closes all eligible trades when your open profit reaches this target (e.g., `30000`).
2. **Loss Limit (`₹`):** A negative number (e.g., `-15000`). Automatically closes everything if losses reach this limit.
3. **Lock & Trail (`Configure Trail`):** Protects growing profits automatically:
   - *Example:* Once profit reaches **`+₹30,000`** (*Activation Profit*), lock in at least **`+₹27,500`** (*Initial Lock Floor*). Every time profit climbs another **`+₹2,000`** (*Trail Step Gain*), raise the safety floor by **`+₹2,000`** (*Trail Floor Raise*). If profit drops back to that floor, TradeGrid exits automatically.
4. **Debounce (`ms`):** How long (default `500ms`, half a second) the profit/loss must stay past your limit before triggering—so a tiny split-second price glitch won't kick you out.
5. Click **`Arm Triggers`** to turn protection ON (the badge turns green: **`ARMED`**).
   - If you edit numbers while armed, click **`Apply & Keep Armed`**.
   - Once a trigger fires, it automatically switches to **`TRIGGERED (DISARMED)`** so it never runs twice by accident.

---

### E. Keeping One Trade Open While Closing the Rest (`Exclude`)
Want to hold one swing trade overnight while letting Risk Triggers or `EXIT ALL` close everything else?

1. Check **`Exclude`** on that position's row.
2. **Margin Safety Guard:** If you excluded a **Short (Sell)** trade that has a matching **Long (Buy)** protection leg, TradeGrid warns you right under the row:
   - Click **`Auto-Lock Matching Long Hedge`** to exclude the protection leg too, **or**
   - Leave it unchecked and TradeGrid marks it **`HEDGE PROTECTED`** and automatically skips closing it anyway (so you never end up with an unprotected Short!).
   - *(Only check `Override — Allow Naked` if you intentionally want the protection leg closed.)*
3. **Count excluded trades in P&L:** Leave ON if excluded trades should still count toward your Profit/Loss triggers, or turn OFF to track **`Eligible`** vs **`Excluded`** profit/loss separately.

---

### F. Closing Everything Safely (`EXIT ALL (Safe Mode)`)
When you want out of all eligible trades:

1. Choose your exit style in the top bar:
   - **`All Shorts → Longs`** *(default)*: Closes all risky **Sell (Short)** trades first, confirms they are closed, and *then* closes **Buy (Long)** protection trades.
   - **`Interleaved Batches`**: Closes a few lots of Shorts, then a few lots of Longs, repeating in small batches (configurable in **`Exit Settings`**).
2. **`1-Click` Checkbox:**
   - Unchecked = asks **`Confirm Exit All`** first (safer).
   - Checked = starts exiting immediately on click.
3. Click **`EXIT ALL (Safe Mode)`**.

**What if a Short trade gets stuck (`CRITICAL ALARM: STUCK SHORT LEG`)?**
If a Short exit order is rejected or cannot fill safely, TradeGrid **immediately stops closing your Long protection legs** and sounds an alarm so you don't get hit with naked-short margin penalties.
- Click **`Aggressive Fill (Safety Cap)`** to retry aggressively up to your configured safety cap, or **`Acknowledge & Inspect`** to check/fix the issue and run `EXIT ALL` again.

---

### G. Activity Log
The right-hand **Activity Log** records every order, price chase, risk trigger, and warning in plain timestamps (kept for 7 days).
- Switch between **`All`** and **`Warn+`** (warnings/errors only), or click **`Clear All`** to clean the list.

---

## 3. Switching to Real Money (`LIVE` Mode)

1. Set your Zerodha Kite API credentials (`KITE_API_KEY` and `KITE_API_SECRET`) as environment variables before starting the backend.
2. Click **`Broker Auth`** in the top bar and sign in via **`Login to Broker`**.
3. Once **`Broker Connected`** appears:
   - *Recommended:* Stay in **`PAPER`** mode first—you'll see real live market prices while still placing simulated practice trades.
   - When ready for real trades, click **`Switch to Live`** in the top bar. You can click **`Switch to Paper`** anytime to go back.

---

## 4. Built-In Safety Rules (Always On)
- **No Raw Market Orders:** TradeGrid only uses smart `LIMIT` orders that gently chase the market within safe limits.
- **Stale-Feed Pause:** Automated exits pause automatically if live price updates stop for more than 3 seconds.
- **Restart Protection:** If the backend restarts while triggers or baskets were active, it wakes up in **`RECOVERY_PAUSED`** so nothing trades unexpectedly until you click **Resume**.

---

## 5. Tuning Speed & Safety Thresholds (`application.yml`)

All live-tick speeds, sync intervals, and safety thresholds live in `backend/src/main/resources/application.yml` and can be changed there or overridden via environment variables (for example in your `.env` file on a VM):

| Setting in `application.yml` | Env Variable | Default | Plain-English Meaning |
| --- | --- | --- | --- |
| `tradegrid.stream.coalesce-interval-ms` | `STREAM_COALESCE_INTERVAL_MS` | `50` | **UI live push speed.** How often (in ms) the backend pushes updated MTM, order-book depth, and order changes over WebSocket to your browser. Lower = snappier live ticks (like your broker); higher = less network/CPU traffic. |
| `tradegrid.mtm.stale-threshold-ms` | `MTM_STALE_THRESHOLD_MS` | `3000` | **Feed Stale timeout.** If no price tick arrives for an open position within this many milliseconds (3 seconds by default), TradeGrid marks it **`FEED STALE`** and pauses automated exits so you aren't exited on frozen prices. |
| `tradegrid.mtm.watchdog-interval-ms` | `MTM_WATCHDOG_INTERVAL_MS` | `500` | **Feed health check frequency.** How often TradeGrid checks whether any open position has gone stale or recovered. |
| `tradegrid.mtm.live-position-sync-ms` | `LIVE_POSITION_SYNC_MS` | `3000` | **Kite positions backup sync.** In `LIVE` mode, how often TradeGrid polls Kite's positions API in the background (in addition to instant order-update events) to catch any trades placed directly on the Kite app/web. |
| `tradegrid.mtm.index-ticker-refresh-ms` | `INDEX_TICKER_REFRESH_MS` | `1000` | **Top index strip speed.** How often **NIFTY 50**, **SENSEX**, **BANKNIFTY**, and **INDIA VIX** in the top ticker strip refresh. |
| `tradegrid.risk.eval-interval-ms` | `RISK_EVAL_INTERVAL_MS` | `100` | **Auto-exit trigger check speed.** How often TradeGrid checks your live MTM against your Profit Target, Loss Limit, and Lock & Trail rules. |
| `tradegrid.paper.synthetic-tick-interval-ms` | `PAPER_SYNTHETIC_TICK_INTERVAL_MS` | `500` | **Simulator price speed.** When using **`Sim`** mode, how often simulated option prices move. Increase (e.g. `2000`) for slower, calmer practice ticks. |
| `tradegrid.paper.tick-poll-ms` | `PAPER_TICK_POLL_MS` | `50` | **Simulator tick loop wakeup.** How often the simulator checks if it is time to emit the next simulated tick (controls responsiveness when you change simulator speed in the UI). |
| `spring.task.scheduling.pool.size` | `SCHEDULER_POOL_SIZE` | `6` | **Background worker threads.** Number of threads running scheduled tasks in parallel so slow broker HTTP calls (like fetching Kite positions/indices) never stall fast WebSocket price pushes. |

---

For technical details, lot-size charts, and exact rule specifications, see [docs/USER_GUIDE.md](docs/USER_GUIDE.md).
