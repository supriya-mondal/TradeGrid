# ADR-002: Sequential Entry Bucket Execution, Wave Slicing & Failure Recovery

- **Status:** Accepted
- **Date:** 2026-12-04
- **Deciders:** Project Owner

## Context
Indian index options enforce exchange single-order freeze quantities (e.g., NIFTY freeze limit is below large lot sizes like 27 lots). Additionally, selling naked options before the Long hedge fills causes broker RMS margin rejections, while broker margin recalculation can lag 200–500ms after a Buy fill. We must define deterministic state transitions for multi-leg buckets, freeze slicing, partial fills, and leg-in failures.

## Decisions
1. **Interleaved Freeze-Safe Waves:**
   - Any bucket whose leg quantities exceed exchange freeze quantity is decomposed into sequential **Execution Waves** capped by the instrument's exchange freeze limit (e.g., 27 lots with 24-lot freeze → Wave 1: 24 lots, Wave 2: 3 lots).
   - Each wave executes strictly as: **Place Wave Buy(s) → Wait for 100% Wave Buy Fill → Place Wave Sell(s) → Wait for Wave Sell Completion → Advance to Next Wave**.
   - Bounding each wave to at most one freeze-chunk limits maximum unhedged / leg-in exposure at any point in time.
2. **Wait-for-100%-Wave-Buy Fill (No Match-Partial in MVP):**
   - Within a wave, Sell leg(s) trigger **only after 100% of the prerequisite Buy leg(s) in that wave reach `COMPLETE`**.
   - Incremental partial-fill matching (`MATCH_PARTIAL`) is explicitly deferred from MVP to eliminate order-modification race conditions and simplify reconciliation.
3. **Multi-Leg Trigger Barrier (Bucket Barrier + Optional Option-Type Pairing):**
   - **Default (`BUCKET_BARRIER`):** All Buy legs in the wave must fill completely before any Sell leg in the wave is submitted.
   - **Optional (`PAIRED_BY_OPTION_TYPE`):** Users can toggle side-specific pairing so CE Buy leg(s) unlock CE Sell leg(s) independently of PE Buy→PE Sell legs (e.g., Iron Condor where one wing fills before the other).
4. **Leg-In Unfilled Sell Policy:**
   - Once triggered, a Sell leg is submitted at the user's **Desired Limit Price** (unless the user explicitly opted that leg into the Smart Limit Chaser upfront).
   - If the Sell order rests unfilled, it stays live at the limit price (no silent auto-chasing or auto-unwinding), while the UI raises a prominent alert with 1-click **"Chase Now"** and **"Cancel"** controls.
5. **Broker Sell Rejection Recovery (Margin Propagation Lag):**
   - If the broker rejects a Sell leg immediately after Buy fill (e.g., transient RMS margin-benefit lag), the engine automatically retries up to **3 times with short backoff (~500ms intervals, ~1.5s total)**.
   - If still rejected after retries (or for non-retryable rejections such as invalid contract / circuit limit), the bucket transitions to **`HALTED_NEEDS_ATTENTION`**, alerts the trader loudly, and **keeps the filled Long hedge open** (never auto-liquidates the hedge without user consent).

## Consequences
- **Positive:** Predictable finite-state machine per bucket/wave; eliminates partial-fill modify races; gracefully absorbs Kite RMS margin propagation lag; prevents accidental unhedged exposure or runaway auto-unwinds.
- **Trade-off:** If a 27-lot Buy order fills 20 lots and stalls on the last 4 lots of Wave 1, Wave 1's Sell does not fire until the remaining 4 Buy lots fill or the trader intervenes (e.g., triggers "Chase Now" on the Buy leg or reduces/cancels).
