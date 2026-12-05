# ADR-004: Position Exclusion, Hedge Margin Safety & Safe Exit Sequence

- **Status:** Accepted
- **Date:** 2026-12-04
- **Deciders:** Project Owner

## Context
Automated exits during volatile markets can cause severe margin spikes and RMS auto-square-off penalties if Long hedges are closed before Short positions, or if a trader excludes a Short leg while its Long hedge gets liquidated. Conversely, open working SL/Target orders can fill during exit initiation and cause accidental position reversals if not reconciled.

## Decisions
1. **Whole-Position Exclusion (`[Exclude from Global Exit]`):**
   - Exclusion operates at the **whole position row** (strike/instrument) level for MVP clarity and safety.
   - Excluded positions are skipped by Global Profit Target, Lock & Trail, Global Loss Limit, and manual "Exit All (Safe Mode)".
   - **Global MTM Inclusion Toggle:** Defaults to **ON** (Excluded trades remain counted in the Global MTM total), with a 1-click toggle to separate Excluded MTM from Eligible MTM.
2. **Hedge Margin Safety Guard:**
   - A Long position is identified as a matching margin hedge for an Excluded Short when it shares the same **underlying index**, same **option type (`CE`/`PE`)**, and **same or later expiry** (or explicit Entry Bucket link).
   - When the user excludes a Short position while a matching Long hedge is unexcluded:
     - Display a loud margin warning with a 1-click **"Auto-Lock Matching Long Hedge"** action.
     - During a Global Exit, the engine **skips exiting the matching Long hedge** unless the user has explicitly checked an override confirming they accept naked-short margin exposure.
3. **Step-1 Pending Order Cancellation & Position Reconciliation (Anti-Flip Invariant):**
   - Before placing any exit order, the engine cancels all open working orders (SL, Target, pending Limit) on eligible instruments (skipping excluded trades).
   - The engine waits for cancel confirmations (bounded timeout) and **re-reconciles net broker positions** before computing exit quantities, guaranteeing that an SL fill occurring mid-cancel can never cause an over-exit / position flip.
4. **User-Selectable Safe Exit Sequencing Mode:**
   - **Default (`ALL_SHORTS_THEN_ALL_LONGS`):** Close 100% of eligible Short positions first (auto-sliced by configurable batch / exchange freeze size), confirm every Short is flat, then close all eligible Long positions.
   - **Optional (`INTERLEAVED_BATCHES`):** Configurable batch size (e.g., 5 lots) for large positions (e.g., 20+ lots): close `N` Short lots → confirm fill → close `N` Long lots → confirm fill → repeat until flat.
5. **Stuck / Rejected Short Escalation Policy (Strict Zero-Naked-Short Invariant):**
   - If *any* eligible Short leg is rejected or fails to fill past the Smart Limit Chaser safety cap, the Safe Exit state machine **halts ALL Long exits completely** until every eligible Short is confirmed flat, and triggers a loud audio/visual manual-intervention alarm.

## Consequences
- **Positive:** Strictly preserves exchange hedge margin benefit under every failure mode; prevents accidental over-exits from racing SL orders; gives traders flexible batching for high-lot liquidity management.
- **Trade-off:** Halting all Long exits on a single stuck Short leg could expose other Long legs to theta/delta drift while the trader resolves the stuck Short, which is intentionally preferred over risking an unhedged margin penalty.
