# PRD-03 (Vertical Slice 3): Global Risk Triggers, Lock & Trail & Position Exclusion

- **Vertical Slice:** 3 of 4
- **Depends On:** [PRD-01](./PRD-01-broker-adapter-and-real-mtm-dashboard.md), [PRD-02](./PRD-02-smart-chaser-and-safe-exit.md)
- **Related ADRs:** [ADR-003](../adr/ADR-003-realizable-mtm-and-global-risk-triggers.md), [ADR-004](../adr/ADR-004-position-exclusion-and-safe-exit-sequence.md)
- **Status:** Ready for Implementation

---

## 1. Objective
Automate capital protection by connecting the **Realizable MTM Engine** (Slice 1) to the **Safe Exit Sequence** (Slice 2) via **Global Profit Target**, **Global Loss Limit**, **Lock & Trail**, freak-tick debounce, stale-feed safety, and **Whole-Position Exclusion** with **Hedge Margin Safety**.

---

## 2. In-Scope User Stories
1. **Global Profit Target:** As a trader, I can set a positive rupee target (e.g., `+₹30,000`) and enable it; when Real MTM stays `>= +₹30,000` for the debounce window (default `500ms`), the system triggers a **Graceful Safe Exit** and latches disarmed.
2. **Global Loss Limit:** As a trader, I can set a negative rupee limit (e.g., `-₹15,000`) and enable it; when Real MTM stays `<= -₹15,000` for the debounce window, the system triggers an **Emergency Safe Exit** (Shorts immediately jump to Safety Cap marketable limit) and latches disarmed.
3. **Lock & Trail (MVP):** As a trader, I can enable Lock & Trail with:
   - **Activation Profit** (e.g., `+₹30,000`)
   - **Initial Lock Floor** (e.g., `+₹27,500`)
   - **Optional Trail Step** (e.g., for every `+₹2,000` gain above activation, raise Lock Floor by `+₹2,000`).
   - Once armed, if Real MTM falls to `<= currentLockFloor` for the debounce window, a **Graceful Safe Exit** triggers and latches disarmed.
4. **Freak-Tick & Stale-Feed Protection:** Single-tick spikes shorter than the debounce window never trigger exits. If any eligible leg's depth feed is stale (`> 3s`) or has `Short Ask = 0`, automated triggers pause (`PAUSED_STALE_FEED`) with a prominent alert banner.
5. **Exclude / Lock Specific Trades:**
   - Every row in the Positions Table has a whole-position **`[Exclude from Global Exit]`** checkbox.
   - Excluded positions are skipped by Profit Target, Lock & Trail, Loss Limit, and manual `[EXIT ALL]`.
   - A Top Bar toggle controls **Include Excluded in Global MTM** (default **ON**; toggling OFF displays Eligible MTM vs Excluded MTM separately).
6. **Hedge Margin Safety Guard:**
   - When I exclude a **Short** position while a matching Long hedge (same underlying, same option type `CE`/`PE`, same or later expiry) is NOT excluded:
     - The UI shows a loud margin warning with a 1-click **"Auto-Lock Matching Long Hedge"** button.
     - During any Global Exit, the backend **automatically protects (skips) the matching Long hedge** unless I have explicitly toggled an override accepting naked-short margin exposure.

---

## 3. Technical Specification (End-to-End)

### 3.1 Backend (Java / Spring Boot)
- **Risk Evaluation Engine (`com.tradegrid.risk`):**
  - Evaluates on every coalesced Real MTM recalculation tick against `GlobalRiskPolicy` (persisted in SQLite `risk_policy` table).
  - **MTM Selection:**
    - If `includeExcludedInMtm == true` (default): `evaluatedMtm = eligibleRealMtm + excludedRealMtm`.
    - If `includeExcludedInMtm == false`: `evaluatedMtm = eligibleRealMtm`.
  - **Debounce State:** Tracks `breachStartedAt` per trigger type (`LOSS_LIMIT`, `PROFIT_TARGET`, `LOCK_FLOOR`). Resets `breachStartedAt = null` immediately if MTM recovers before `debounceMs` elapses.
  - **Priority Rule:** `LOSS_LIMIT` always takes precedence over `PROFIT_TARGET` / `LOCK_FLOOR`.
  - **Latch Invariant:** The instant a trigger fires, transition policy state to `TRIGGERED_DISARMED`, persist to SQLite, and dispatch `SafeExitOrchestrator` asynchronously (guaranteeing at-most-once firing per arming cycle).
  - **Recovery Guard:** If backend restarts while policy was `ARMED` or `LOCKED`, restore into `RECOVERY_PAUSED` (persisted parameters & `currentFloor` intact, firing paused until trader clicks Resume).
- **Exclusion & Hedge Safety Service (`com.tradegrid.risk.hedge`):**
  - Persists excluded symbols and explicit naked-override flags in SQLite (`position_exclusions`).
  - `HedgeMatcher.findMatchingLongHedges(shortPos, openPositions)`: returns Long positions matching `underlying`, `optionType (CE/PE)`, and `expiry >= shortPos.expiry` (plus explicit bucket links once Slice 4 exists).
  - `SafeExitOrchestrator` filters out: (a) excluded positions, and (b) unexcluded Long positions matched to an excluded Short unless `allowNakedOverride == true`.
- **APIs:**
  - `GET /api/v1/risk/policy` & `PUT /api/v1/risk/policy` — update Profit Target, Loss Limit, Lock & Trail, debounce, MTM inclusion toggle, and Arm/Disarm state.
  - `POST /api/v1/risk/resume` — transition out of `RECOVERY_PAUSED`.
  - `PUT /api/v1/positions/{symbol}/exclude` — toggle exclusion (returns any matching Long hedge warnings).
  - `POST /api/v1/positions/{symbol}/auto-lock-hedge` — 1-click exclude matching Long hedge(s).

### 3.2 Frontend (React + Vite + TypeScript)
- **Top Bar Risk Controls:**
  - **Global Profit Target** input + `[Enable/Disable]` toggle.
  - **Global Loss Limit** input + `[Enable/Disable]` toggle.
  - **Lock & Trail** compact popover/inline controls showing live **`Active Floor: +₹27,500`** badge when locked.
  - Toggle: **`[Include Excluded in Global MTM]`** (default ON) + separate readout when OFF.
  - Clear status pill: `ARMED`, `LOCKED`, `TRIGGERED (DISARMED)`, `PAUSED — STALE FEED`, or `RECOVERY PAUSED`.
- **Positions Table Additions:**
  - `[Exclude from Global Exit]` checkbox on every row.
  - Inline **Margin Safety Warning** callout on any excluded Short with an unexcluded Long hedge, offering 1-click **`[Auto-Lock Hedge]`** or explicit **`[Override — Allow Naked]`** checkbox.

---

## 4. Acceptance Criteria & Verification Tests
1. **Unit Tests:**
   - `DebounceGuardTest`: MTM breaches `-₹15,000` for `400ms` then recovers → zero exit triggered; holds for `500ms` → Emergency Safe Exit triggered once and latched `TRIGGERED_DISARMED`.
   - `LockAndTrailTest`: Activation `+₹30,000`, Initial Floor `+₹27,500`, Step `+₹2,000 / +₹2,000`; MTM climbs to `+₹34,500` → Floor trails to `+₹31,500`; drops to `+₹31,400` for `500ms` → Graceful Safe Exit triggered.
   - `StaleFeedPauseTest`: Stale feed (`>3s`) pauses triggers even during breach; triggers resume once fresh ticks arrive.
   - `HedgeMarginSafetyTest`: Short 26000 CE excluded, Long 27000 CE unexcluded, override OFF → Global Exit skips BOTH Short 26000 CE and Long 27000 CE while exiting other unrelated legs; with override ON → Long 27000 CE exits.
   - `ExcludeMtmToggleTest`: verifies ON vs OFF calculation of evaluated MTM.
2. **End-to-End Paper Test:**
   - Simulate live MTM crossing Profit Target and Loss Limit in Paper Mode; confirm automatic Safe Exit, excluded trade preservation, and latch disarm behavior.
