# ADR-003: Realizable MTM Calculation & Global Risk Triggers

- **Status:** Accepted
- **Date:** 2026-12-04
- **Deciders:** Project Owner

## Context
Broker dashboards calculate MTM from Last Traded Price (LTP), which diverges severely from actual liquidation value in volatile or wide-spread index options. Additionally, large positions (e.g., 27 lots) can sweep multiple levels of the order book, while transient quote vacuums or stale feeds can trigger false stop-outs if unguarded.

## Decisions
1. **Managed Account Position Scope:**
   - The engine ingests and monitors **all open NFO/BFO index option positions** in the connected broker account — including positions opened via this tool, opened manually in Kite, or carried overnight (NRML/MIS).
   - Non-index-option positions in the account (equities, futures, stock options) are ignored.
2. **Depth-Weighted Realizable MTM (5-Level Order-Book Sweep):**
   - For every open position of net quantity `Q`, `Live Real Price` is computed by walking Kite's live 5-level Market Depth (`MODE_FULL`):
     - **Short positions (`netQty < 0`):** Walk the **Ask (Sell)** levels 1→5 to compute the volume-weighted average buyback price for `|Q|`.
     - **Long positions (`netQty > 0`):** Walk the **Bid (Buy)** levels 1→5 to compute the volume-weighted average sell price for `|Q|`.
   - **Thin-Book Overflow:** If cumulative 5-level depth quantity is less than `|Q|`, the remaining overflow quantity is valued at the Level-5 price and the position is flagged with a **`THIN_BOOK`** warning badge.
   - **Zero-Liquidity Edge Cases:**
     - If a **Short** position has `Ask = 0` (empty Ask book / circuit halt), its liquidation cost is indeterminate → mark feed unhealthy and **pause auto-triggers** with a prominent alert.
     - If a **Long** position has `Bid = 0` (deep OTM worthless option with no buyers), liquidation price is conservatively valued at `₹0.00` (does not block Loss Limit exits on other legs, though flagged as illiquid).
3. **P&L Basis:**
   - Global Profit Target and Global Loss Limit evaluate **Open Positions Unrealized Real MTM only (Gross P&L)**, using each net position's entry `average_price` against its live Depth-Weighted Real Price.
   - Realized intraday P&L from already-closed trades is displayed separately for trader awareness and does **not** shift the active open-position triggers.
4. **Freak-Tick Debounce & Stale-Feed Circuit Breaker:**
   - A Global Profit Target, Lock & Trail floor, or Global Loss Limit breach must persist continuously for a configurable **debounce window (default `500ms`)** before firing an exit.
   - If any eligible open leg has received no market-depth tick for **`> 3 seconds`** (configurable) or has an indeterminate Short Ask book, automated triggers **pause** and display a high-visibility **`FEED STALE — AUTO-EXIT PAUSED`** banner (manual "Exit All" remains available).
5. **Post-Trigger Latch & Lock-and-Trail (Included in MVP):**
   - Once any automated global trigger fires, all automated triggers **auto-disarm (latch to `TRIGGERED_DISARMED`)** so they never fire repeatedly in a loop; the trader must explicitly re-arm them.
   - **Lock & Trail** is included in MVP:
     - Trader configures **Activation Profit** (e.g., `+₹30,000`), **Initial Lock Floor** (e.g., `+₹27,500`), and optional **Trail Step** (e.g., for every `+₹X` gain above activation, raise the floor by `+₹Y`).
     - Once Real MTM reaches Activation Profit (sustained past debounce), the Lock Floor arms; if Real MTM subsequently falls to `<= Lock Floor` (sustained past debounce), a **Graceful Exit** triggers.

## Consequences
- **Positive:** Accurate liquidation MTM for large multi-lot positions; eliminates false triggers from 100ms freak spikes and stale sockets; protects overnight and manually placed Kite positions automatically; prevents post-exit trigger loops.
- **Trade-off:** A 500ms debounce adds half a second of latency in a vertical market crash, which is acceptable and configurable (e.g., tunable down to 100–250ms by the trader if desired).
