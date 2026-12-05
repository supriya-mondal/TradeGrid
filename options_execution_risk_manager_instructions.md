# Smart Options Execution & Risk Manager — Project Instructions

## 1. Goal of This System
Build a smart order execution tool for high-volatility options trading that:
1. Enters multi-leg positions using a **Sequential Entry Bucket** (Buys first, Sells second) at your desired prices to maximize margin benefit.
2. Shows **real profit/loss** (not fake/delayed LTP numbers).
3. Exits positions in the **right order** (Shorts first, Longs second) to avoid margin penalties and sudden losses.
4. Reduces **slippage** by using smart limit orders instead of blind market orders.
5. Automatically protects your capital with a **Global Profit Target** and a **Global Loss Limit**.
6. Allows you to **Exclude (Lock)** specific winning trades so they stay open even when everything else is closed.

---

## 2. Core Features & Rules

### Feature A: Sequential Entry Bucket (Buy First → Sell Second)
* **The Problem:** Selling large quantities (e.g., 27 lots of NIFTY 26000 CE) requires huge margin unless the hedge (e.g., 27 lots of NIFTY 27000 CE) is bought first. Placing both at the same time often fails due to margin rejection or bad fill prices.
* **How it works:**
  1. **Create a Bucket:** The user can build a custom order set by selecting the **Buy (Long) leg(s)** and the **Sell (Short) leg(s)** they want to link together.
  2. **Set Desired Prices:** For every leg in the bucket, the user can enter their exact **Desired Limit Price** (e.g., Buy 27 lots NIFTY 27000 CE @ ₹12.50, then Sell 27 lots NIFTY 26000 CE @ ₹145.00) or choose the Smart Limit Chaser.
  3. **User-Selectable Sequence Mode:** Provide a clear toggle on the bucket: **[Execute Sequentially: Longs First → Shorts Next]**.
  4. **Automatic Trigger on Fill:**
     * **Step 1:** The system places *only* the Buy (Long) order(s) at the user's desired price.
     * **Step 2:** The system waits for broker confirmation that the Buy order(s) are **COMPLETE** (filled).
     * **Step 3:** The moment the Buy order fills and margin benefit is active, the system immediately fires the Sell (Short) order(s) at the user's desired price.
  5. **Partial Fill Protection (Optional Setting):** If a 27-lot Buy order fills in parts (e.g., 15 lots filled first), let the user choose whether to wait for all 27 lots to fill before selling, or immediately sell the matching 15 lots.

---

### Feature B: Realizable Profit & Loss (Real MTM)
* **The Problem:** Broker screens use LTP (Last Traded Price), which can show higher profit than what you can actually get during fast market moves.
* **The Rule:** Calculate total Profit/Loss using the live **Order Book (Market Depth)**:
  * For **Short positions** (that you need to Buy back), calculate using the current **Ask (Seller) price**.
  * For **Long positions** (that you need to Sell), calculate using the current **Bid (Buyer) price**.
* All profit targets and loss limits must trigger based on this **Real MTM**.

---

### Feature C: Global Profit Target & Global Loss Limit
The user must be able to set two global numbers on the dashboard:
1. **Global Profit Target (e.g., +₹30,000):**
   * Once the Real MTM reaches or crosses this target, automatically trigger a **Graceful Exit** for all eligible open positions.
2. **Global Loss Limit (e.g., -₹15,000):**
   * Once the Real MTM drops to or below this limit, automatically trigger an **Emergency Exit** for all eligible open positions to stop further loss.

*(Optional Enhancement: Allow a "Lock & Trail" toggle—for example, once profit hits ₹30,000, lock ₹27,500 as the minimum exit floor).*

---

### Feature D: Exclude / Lock Specific Trades ("Do Not Exit")
* **The Requirement:** On the open positions list, every position must have a simple checkbox or toggle: **[Exclude from Global Exit]**.
* **How it works:**
  * If a trade is marked as **Excluded** (for example, a deep OTM Short Call when the market is crashing and you want to eat the full premium), the system will **skip** it when the Global Profit Target, Global Loss Limit, or "Exit All" button is triggered.
  * **MTM Calculation Option:** Give a simple toggle for whether Excluded trades should still be counted in the Global MTM total or tracked separately.
  * **Margin Safety Warning:** If the user excludes a *Short* position, remind/warn them if its matching *Long* hedge is about to be exited, so their margin doesn't suddenly spike.

---

### Feature E: Safe Exit Sequence (Shorts First, Longs Second)
Whenever a Global Exit (Profit, Loss, or Manual "Exit All") is triggered, the system must **never** exit everything at the exact same millisecond. It must follow this strict order:

1. **Step 1 — Cancel Pending Orders:** Cancel any open Stop-Loss or Target orders for the positions being exited (skip excluded trades).
2. **Step 2 — Exit All Short Positions First:** Place Buy-to-Close orders for all non-excluded Short positions.
3. **Step 3 — Wait for Confirmation:** Wait until the broker confirms the Short orders are completely filled.
4. **Step 4 — Exit All Long Positions Next:** Once the Short positions are safely closed, place Sell-to-Close orders for all non-excluded Long positions.

*(Note: For large quantities like 20+ lots, exit in smaller batches—e.g., close 5 Short lots, then 5 Long lots, and repeat—to keep margin safe and avoid moving the market price).*

---

### Feature F: Anti-Slippage Smart Order Chaser
Never use raw `MARKET` orders during high volatility, as they cause heavy slippage. Instead, use a **Smart Limit Chaser**:

* **For Short Positions (High Priority — Close Quickly):**
  1. Place a `LIMIT` buy order slightly above the current Best Ask (e.g., `Best Ask + 1 or 2 ticks`).
  2. If not filled within **0.5 seconds**, automatically modify the order to the new `Best Ask + buffer`.
  3. **Safety Cap:** If it still doesn't fill after 3 seconds (or during a Global Loss Limit trigger), place a **Marketable Limit Order** (e.g., `Best Ask + 2%`) so it exits immediately without falling into a freak-trade spike.

* **For Long Positions (Low Priority — Save Slippage):**
  1. Since Shorts are already closed, there is no unlimited risk left. Do not rush.
  2. Place a `LIMIT` sell order at the current `Best Bid` (or Mid-Price).
  3. If not filled within **1.5 seconds**, gently step the price down by 1 tick until filled.

---

## 3. Simple Dashboard UI Requirements
The screen should be clean, fast, and easy to read during stressful market moments:
* **Top Bar:**
  * Live **Realizable MTM** (large font, green/red).
  * Input box for **Global Profit Target** + `[Enable/Disable]` toggle.
  * Input box for **Global Loss Limit** + `[Enable/Disable]` toggle.
  * Big red **[EXIT ALL (Safe Mode)]** button.
* **Entry Bucket Builder Panel:**
  * Add legs with `Symbol`, `Buy/Sell`, `Lots`, and `Desired Limit Price`.
  * Checkbox/toggle to link them as **Sequential (Buy First → Then Sell)**.
  * **[Place Bucket Order]** button with live status (e.g., *"Waiting for 27 lots NIFTY 27000 CE Buy to fill..."*).
* **Positions Table:**
  * Columns: `Symbol`, `Type (Short/Long)`, `Qty`, `Entry Price`, `Live Real Price`, `Real P&L`, and `[Exclude from Exit]` checkbox.
* **Live Status Log:**
  * A small panel showing real-time steps (e.g., *"Buy 27L 27000 CE Filled → Triggering Sell 27L 26000 CE @ 145.00..."* or *"Profit Target Hit → Closing Shorts First..."*).