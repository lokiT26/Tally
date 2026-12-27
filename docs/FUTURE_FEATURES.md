# Tally — Future Features Roadmap

Concise post-`v1.0` enhancements deferred intentionally to keep Tally minimal and fast.

## 1. CSV & Excel Bank / UPI Statement Import
- Extend the offline Statement Import pipeline (`StatementImportEngine` + `StatementReviewSheet`) to accept `.csv`, `.tsv`, `.xls`, and `.xlsx` exports alongside PDFs, reusing the existing 5-rule 1-to-1 deduplicator and Unified 4-Type inline review flow.

## 2. Home Screen Glance Widgets
- **1-Tap Quick-Log Widget (`1×1` / `2×1`):** Opens Tally directly into the `+` Quick-Log calculator keypad.
- **Calm Spend Pulse Widget (`2×2` / `4×1`):** Displays Monthly Spend, Today's Spend, and optional Spend Cap bar while respecting `Privacy Blur`.

## 3. Per-Entry Offline Foreign Currency (FX) Switcher
- `LedgerEntry` already stores `currencyCode`, `fxRateMicros`, and `baseAmountMinor` in Room `v1`.
- Expose an optional currency pill inside `+` Quick-Log when travelling abroad to log foreign amounts at a manual offline exchange rate without requiring a DB migration.

## 4. Smart SMS Extensions
- **ATM Cash Withdrawal Auto-Pairing (`Bank → Cash`):** Propose a 1-tap `ACCOUNT_TRANSFER` into the user's `Cash` account when an `"ATM withdrawal"` SMS is staged.
- **Pre-Confirmation Context Hints:** Optional `w/ Friends` split and `@Place` suggestions inside SMS Review based on recurring patterns.
