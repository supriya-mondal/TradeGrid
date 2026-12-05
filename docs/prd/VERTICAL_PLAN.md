# Vertical Implementation Plan — Smart Options Execution & Risk Manager

## Overview
This project is delivered as **four vertical, end-to-end feature slices**. Every slice cuts cleanly across the full stack (**Java Spring Boot backend + SQLite persistence + Broker/Paper adapter + React/Vite TypeScript UI + automated tests**) so each milestone is independently runnable, testable against live market depth in Paper Mode, and verifiable before building the next slice.

## Architecture Decisions (ADRs) & Glossary
- [Domain Glossary](../glossary.md)
- [ADR-001: Runtime Architecture, Broker Abstraction & Tech Stack](../adr/ADR-001-runtime-broker-and-stack-architecture.md)
- [ADR-002: Sequential Entry Bucket Execution, Wave Slicing & Failure Recovery](../adr/ADR-002-sequential-entry-bucket-execution.md)
- [ADR-003: Realizable MTM Calculation & Global Risk Triggers](../adr/ADR-003-realizable-mtm-and-global-risk-triggers.md)
- [ADR-004: Position Exclusion, Hedge Margin Safety & Safe Exit Sequence](../adr/ADR-004-position-exclusion-and-safe-exit-sequence.md)
- [ADR-005: Anti-Slippage Smart Limit Chaser, Persistence & Crash Recovery](../adr/ADR-005-smart-limit-chaser-and-persistence.md)

---

## Vertical Slice Roadmap

| Slice | PRD | End-to-End Scope Delivered | Verifiable Outcome |
|---|---|---|---|
| **Slice 1** | [PRD-01](./PRD-01-broker-adapter-and-real-mtm-dashboard.md) | `BrokerAdapter` (Zerodha Kite Connect + live-feed `PaperBrokerAdapter`), NFO/BFO index option filter, 5-level `OrderBookSnapshot`, Depth-Weighted Real MTM engine, SQLite audit log & `RECOVERY_PAUSED` scaffold, React Top Bar + Positions Table + Live Status Log. | Launch app in `PAPER` or `LIVE` read-only mode; see real-time 5-level depth-weighted Real MTM, `THIN_BOOK` / `STALE_FEED` alerts, and live status stream for all open NFO/BFO index option positions. |
| **Slice 2** | [PRD-02](./PRD-02-smart-chaser-and-safe-exit.md) | Smart Limit Chaser (Short high-priority + Safety Cap, Long strict 1-tick step, 20-mod Cancel-and-Replace Guard), Safe Exit state machine (`ALL_SHORTS_THEN_ALL_LONGS` & `INTERLEAVED_BATCHES`), Step-1 cancel + position reconciliation, stuck-Short halt & alarm, big red `[EXIT ALL (Safe Mode)]` UI button. | Click `[EXIT ALL (Safe Mode)]` in Paper Mode against live depth: cancels working orders, reconciles qty, closes Shorts via chaser, confirms flat, then closes Longs smoothly while logging every step live. |
| **Slice 3** | [PRD-03](./PRD-03-global-risk-triggers-and-exclusion.md) | Global Profit Target, Global Loss Limit, Lock & Trail (Activation + Initial Floor + Step Trail), 500ms breach debounce, Stale-Feed circuit breaker, post-trigger `TRIGGERED_DISARMED` latch, Whole-Position `[Exclude from Global Exit]`, Global MTM inclusion toggle (default ON), Hedge Margin Safety Guard. | Arm Profit Target / Loss Limit / Lock & Trail and exclude a Short leg: verify hedge warning + auto-lock option, verify freak-tick spikes do not false-trigger, and verify sustained breach triggers Safe Exit and latches disarmed. |
| **Slice 4** | [PRD-04](./PRD-04-sequential-entry-bucket.md) | Sequential Entry Bucket Builder UI & backend state machine, exchange freeze-quantity slicer into interleaved `ExecutionWave`s, `BUCKET_BARRIER` & `PAIRED_BY_OPTION_TYPE` modes, RMS margin-lag 3-retry backoff, Leg-In alert with 1-click "Chase Now" / "Cancel". | Submit a 27-lot NIFTY Buy→Sell bucket in Paper Mode: observe Wave 1 (24L Buy → 100% fill → 24L Sell) → Wave 2 (3L Buy → 100% fill → 3L Sell), plus verified retry/halt & 1-click Chase on unfilled Sell legs. |

---

## Cross-Cutting Quality Standards (Every Slice)
1. **Strict Scope Filtering:** Only NFO/BFO index options (`NRML` & `MIS`) enter the managed domain.
2. **Deterministic Domain Unit Tests:** Pure Java unit tests for all financial math (`BigDecimal`, ₹0.05 tick rounding), depth-sweep pricing, state machines, and edge cases before live/paper integration tests.
3. **Full Auditability:** Every state transition, order submission, modification, cancel-and-replace, rejection, and risk trigger writes an `AuditEvent` to SQLite and streams over WebSocket to the Live Status Log.
4. **Paper-First Verification:** Every slice ships with runnable Paper Mode scenarios (including simulated partial fills, rejections, thin books, and stale ticks) so live capital is never used for first-time testing.
