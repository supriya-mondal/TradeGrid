# ADR-005: Anti-Slippage Smart Limit Chaser, Persistence & Crash Recovery

- **Status:** Accepted
- **Date:** 2026-12-04
- **Deciders:** Project Owner

## Context
Raw `MARKET` orders during high-volatility index option moves expose traders to severe slippage and freak-trade spikes. However, iterative limit-order chasing must respect exchange tick sizes (`₹0.05`), exchange LPP/circuit bands, cheap-option spread width, and broker per-order modification caps (e.g., Zerodha Kite's 25-modification cap per order). In addition, an unexpected backend restart mid-session must never leave execution state orphaned or blindly fire orders without trader confirmation.

## Decisions
1. **No Raw `MARKET` Orders:**
   - The execution engine never submits bare `MARKET` orders. Every automated entry (when chaser-enabled) and exit executes via the **Smart Limit Chaser** using `LIMIT` orders rounded to the instrument's tick size (`₹0.05` for NSE/BSE index options).
2. **Short Leg Chaser (High Priority — Buy-to-Close):**
   - Initial order: `LIMIT` buy at `Best Ask + bufferTicks` (default `1–2 ticks`, configurable).
   - Re-price interval: Every **`500ms`** if unfilled, modify to updated `Best Ask + bufferTicks`.
   - **Short Safety Cap Escalation:** If still unfilled after **`3 seconds`** (configurable) — OR immediately upon a **Global Loss Limit (Emergency Exit)** trigger — escalate to a **Marketable Limit Order** priced at:
     $$\text{SafetyCap} = \min\big(\text{UpperCircuit/LPP},\ \text{roundToTick}(\max(\text{BestAsk} \times (1 + p),\ \text{BestAsk} + m))\big)$$
     with defaults `p = 2%`, `m = ₹2.00` (both configurable). This protects cheap options (e.g., ₹10 options where 2% is only ₹0.20) while preventing freak-trade fills.
3. **Long Leg Chaser (Low Priority — Sell-to-Close):**
   - Only runs after Shorts are safely closed (per ADR-004).
   - Initial order: `LIMIT` sell at `Best Bid` (or configurable Mid-Price).
   - Re-price rule: Every **`1.5 seconds`** if unfilled, step limit price down by **strictly 1 tick (`₹0.05`)** from the current limit price (never jumping immediately down to a crashing Best Bid), floored at `₹0.05`. Trader retains a manual 1-click **"Aggressive Fill"** override in the UI if needed.
4. **Broker Modification Cap Guard (Auto Cancel-and-Replace):**
   - Track modification count per broker order ID.
   - When an active chaser order reaches **`20 modifications`** (safely below Kite's 25-modification cap):
     1. Cancel the working order and wait for terminal broker confirmation (`CANCELLED` / `COMPLETE`).
     2. Reconcile exact filled quantity to compute `remainingQty = targetQty - cumulativeFilledQty`.
     3. If `remainingQty > 0`, place a **fresh child order** for `remainingQty` at the next computed chaser price and reset the modification counter.
5. **Embedded SQLite Persistence & `RECOVERY_PAUSED` Restart Policy:**
   - Spring Boot persists durable state in an **embedded SQLite database** (zero external DB setup locally; single-file portable to VPS):
     - Active/historical Entry Buckets, Waves, and Order Chains
     - Position Exclusion flags and Hedge Override flags
     - Global Profit Target, Global Loss Limit, Lock & Trail configuration & active Lock Floor
     - Append-only Execution & Risk Audit Event Log (also streamed to the UI Live Status Log)
     - Paper-mode simulated positions, orders, and fills
   - **Crash / Restart Recovery:** On startup, the backend queries the broker adapter for current open positions and working orders, reconciles persisted state, and enters **`RECOVERY_PAUSED`** (live Real MTM monitoring resumes immediately, but all automated Global Triggers and in-flight Entry Buckets remain paused until the trader clicks **"Resume Automation"**).

## Consequences
- **Positive:** Prevents silent Kite 25-modify rejections on long-running Long exit chases; protects cheap options during Emergency Exits; zero-ops local & VPS persistence; zero risk of runaway duplicate orders after a crash/restart.
- **Trade-off:** Strict 1-tick stepping on Long exits prioritizes price preservation over speed in a vertical sell-off; mitigated by the manual UI override and the fact that Short risk is already eliminated.
