# Tally — Calm, 100% Offline Personal Finance for Android

![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)
![100% Offline](https://img.shields.io/badge/Offline-100%25%20Private-22a97a)
![Zero Internet](https://img.shields.io/badge/Internet-Zero%20Permission-0ea5e9)

**Tally** (`com.lokesh.tally`) is the personal-finance sibling to **Tidy** — built with **Kotlin**, **Jetpack Compose**, **Room (WAL + Deterministic Ledger Reconciliation)**, and **DataStore**. Zero ads, zero accounts, zero cloud sync, and **zero `INTERNET` permission forever**.

## Highlights

- **Pulse (Dual-Aware Safe-to-Spend)** — Tracks true *Unallocated Free Cash* (`Liquid Accounts − Purpose Funds − Unpaid Card Dues`) with customizable Hero Card insights (Today's Spend, Hourly Worth time-cost, Daily Pace, Savings Rate, and Zero-Spend Days) and an optional Monthly Spend Cap.
- **Unified 4-Type Quick-Log & Historical Ledger** — Consistent `Expense`, `Income`, `Transfer`, and `Invest` hierarchy across manual Quick-Log, SMS Review, and PDF Statement Import, with inline calculator keypad (`340 + 85`), `@Place` & `w/ Person` bill-splitting tags, line-items, `📌` Warranty pins, `✨ Worth it / 😅 Impulse` reflections, and compressed ~80 KB WebP receipt photos.
- **Opt-In Silent Indian SMS Assistant** — 100% offline, OFF by default, strictly future-only, and zero status-bar spam. Stages detected Bank, UPI, Credit Card, SIP, Loan EMI, and Refund alerts into a user-confirmed Review Queue (**never** mutating balances silently), with masked-VPA counterparty memory and 2-SMS cross-account pairing.
- **100% Offline PDF Statement Importer** — Parses Bank and Credit Card PDF statements (including password-protected RC4/AES PDFs in memory) with `Full Statement` or `Custom Range` filtering, 5-rule 1-to-1 RRN deduplication, cross-account self-transfer & card-bill pairing, and passive Closing Balance verification.
- **Complete Credit Card, Refunds & Wealth Suite** — Smart Credit Card cycle tracking (Statement Due vs. Unbilled, positive credit surplus support, 30% utilization bar, due reminders, and Card EMIs), categorized Refunds netted against spend without inflating earned income, Purpose Funds with live Emergency Runway, principal-only Investments, People/IOUs, and **Trips & Timelines**.
- **Strict Local Privacy & Lossless Backups** — `👁` 1-tap Privacy Blur, 4-digit PIN / Biometric lock, disabled cloud auto-backup, offline 30-day "Bring Your Own AI" Advisor prompt generator, and lossless `.zip` (with receipt photos), `.json`, and `.csv` exports.

## Building & Testing

```bash
./gradlew testDebugUnitTest assembleRelease
```
