# Tally — Calm, 100% Offline Personal Finance for Android

[![Latest Release](https://img.shields.io/github/v/release/lokiT26/Tally?label=Download%20APK&color=7c6af6)](https://github.com/lokiT26/Tally/releases/latest)
[![Total Downloads](https://img.shields.io/github/downloads/lokiT26/Tally/total?label=Total%20Downloads&color=10b981)](https://github.com/lokiT26/Tally/releases)
[![APK Size](https://img.shields.io/badge/APK%20Size-~3.8%20MB-0ea5e9)](https://github.com/lokiT26/Tally/releases/latest)
[![GitHub Stars](https://img.shields.io/github/stars/lokiT26/Tally?style=flat&color=f59e0b)](https://github.com/lokiT26/Tally/stargazers)
[![License: MIT](https://img.shields.io/github/license/lokiT26/Tally?color=34d399)](LICENSE)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)
![100% Offline](https://img.shields.io/badge/Offline-Zero%20Internet-22a97a)

**Tally** (`com.lokesh.tally`) is the personal-finance sibling to [**Tidy**](https://github.com/lokiT26/Tidy) — built with **Kotlin**, **Jetpack Compose**, **Room (WAL + Deterministic Ledger Reconciliation)**, **DataStore**, and **PdfBox-Android**. Zero ads, zero accounts, zero cloud sync, and **zero `INTERNET` permission forever**.

## Screenshots

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/pulse-light.png" width="235" alt="Pulse home screen in Light mode" /><br />
      <sub><b>Pulse</b> — Budget bar, Today spend &amp; tags</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/quicklog-dark.png" width="235" alt="Quick-Log sheet in Dark mode" /><br />
      <sub><b>Quick-Log (Dark)</b> — 4-type keypad &amp; splits</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/ledger-light.png" width="235" alt="Ledger history in Light mode" /><br />
      <sub><b>Ledger</b> — Smart search, week strip &amp; filters</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/vaults-light.png" width="235" alt="Vaults screen with cards, banks, funds and net worth" /><br />
      <sub><b>Vaults</b> — Cards, Banks, Funds &amp; Net Worth</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/insights-heatmap-dark.png" width="235" alt="Insights cashflow and 18-week heatmap in Dark mode" /><br />
      <sub><b>Insights (Dark)</b> — Cashflow &amp; 18-week heatmap</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/statement-review-light.png" width="235" alt="PDF Statement Review screen" /><br />
      <sub><b>PDF Statement Review</b> — Balance check, dedup &amp; SIPs</sub>
    </td>
  </tr>
</table>

<details>
<summary>More screenshots (Dark Mode, Privacy Blur, Income Streams, SMS/PDF Tools &amp; Backup)</summary>
<br />
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/pulse-dark.png" width="220" alt="Pulse screen in Dark mode" /><br />
      <sub><b>Pulse (Dark)</b> — Calm dark palette</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/pulse-privacy-blur.png" width="220" alt="Pulse screen with 1-tap Privacy Blur enabled" /><br />
      <sub><b>1-Tap Privacy Blur</b> — Instant ₹ ••••• masking</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/insights-overview-dark.png" width="220" alt="Insights overview with runway and income streams" /><br />
      <sub><b>Insights &amp; Streams</b> — Runway &amp; salary splits</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/settings-appearance-dark.png" width="220" alt="Appearance settings with Light, Dark, AMOLED and palettes" /><br />
      <sub><b>Themes &amp; Accents</b> — Light, Dark, AMOLED &amp; 7 palettes</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/settings-advanced-dark.png" width="220" alt="Optional and Advanced settings with SMS assistant, PDF drafts and AI prompts" /><br />
      <sub><b>Optional &amp; Advanced</b> — SMS queue, PDF drafts &amp; AI prompts</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/settings-backup-dark.png" width="220" alt="Offline backup and restore settings" /><br />
      <sub><b>Offline Backup</b> — Lossless .zip, .json &amp; .csv</sub>
    </td>
  </tr>
</table>
</details>

## Download

Grab the latest signed APK from [**GitHub Releases**](https://github.com/lokiT26/Tally/releases/latest) (supports in-place upgrades and [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/lokiT26/Tally)).

## Features

- **Pulse (Dual-Aware Safe-to-Spend)** — Tracks true *Unallocated Free Cash* (`Liquid Accounts − Purpose Funds − Unpaid Card Dues`) with customizable Hero Card insights via a live-preview Home Card editor: Today's Spend, optional Monthly Spend Cap bar, Hourly Work Worth (`work hrs`), Income Saved & Invested, and Zero-Spend Days.
- **Unified 4-Type Quick-Log & Historical Ledger** — Consistent `Expense`, `Income`, `Transfer`, and `Invest` hierarchy across manual Quick-Log, SMS Review, and PDF Statement Import, with inline calculator keypad (`340 + 85`), `@Place` & `w/ Person` bill-splitting tags, line-items, `📌` Warranty pins, `✨ Worth it / 😅 Impulse` reflections, and compressed ~80 KB WebP receipt photos.
- **Opt-In Silent Indian SMS Assistant** — 100% offline, OFF by default, strictly future-only, and zero status-bar spam. Stages detected Bank, UPI, Credit Card, SIP, Loan EMI, and Refund alerts into a full-screen, user-confirmed Review Queue (**never** mutating balances silently), with masked-VPA counterparty memory, 2-SMS cross-account pairing, and debounced title auto-save.
- **100% Offline PDF Statement Importer** — Parses Bank and Credit Card PDF statements (including password-protected RC4/AES PDFs in memory) with `Full Statement` or `Custom Range` filtering, 2-pass Refund matching (0–30 days across same-statement and past imports), 5-rule 1-to-1 RRN deduplication, cross-account self-transfer & card-bill pairing, collapsible `Save for Later` drafts (up to 3), and a `Keep current` vs `Update balance` Historical Balance Protection toggle.
- **Complete Credit Card, Refunds & Wealth Suite** — Smart Credit Card cycle tracking (Statement Due vs. Unbilled, positive credit surplus support, 30% utilization bar, due reminders, and Card EMIs), categorized Refunds netted against spend without inflating earned income, Purpose Funds with live Emergency Runway, principal-only Investments, People/IOUs, **Trips & Timelines**, and an 18-week Insights heatmap with Light/Dark/AMOLED ramps.
- **Strict Local Privacy & Lossless Backups** — `👁` 1-tap Privacy Blur, 4-digit PIN / Biometric lock, disabled cloud auto-backup, collapsible offline 30-day "Bring Your Own AI" Advisor prompt generator, and lossless `.zip` (with receipt photos), `.json`, and `.csv` exports.

## Privacy, Permissions & Sideloading

- **Zero `INTERNET` permission forever** — Verify directly in [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml). `android:allowBackup="false"` also prevents Android cloud backups of your ledger.
- **Opt-in SMS (`READ_SMS` / `RECEIVE_SMS`)** — OFF by default and never requested until you explicitly enable SMS detection. Even then, it is strictly future-only, posts zero status-bar notifications, and only stages entries for manual confirmation.
- **Local Reminders & Vibration** — `POST_NOTIFICATIONS`, exact alarm permissions, `RECEIVE_BOOT_COMPLETED`, and `VIBRATE` are used strictly for on-device bill/due reminders and tactile keypad feedback.
- **Android 13+ "Restricted Settings" Tip** — When sideloading an APK from a browser on Android 13+, Android restricts toggling `READ_SMS` until you allow it: open **Settings → Apps → Tally → ⋮ (top right) → Allow restricted settings**, then enable SMS detection inside Tally. Google Play Protect may also display a one-time notice for self-signed FOSS apps declaring SMS permissions — Tally's source and manifest are fully open to inspect.

## Building from Source

```bash
./gradlew testDebugUnitTest assembleRelease
```

To sign release builds with your own key, create a local `keystore.properties` (never commit it):

```properties
storeFile=tally-release.jks
storePassword=your-store-password
keyAlias=tally
keyPassword=your-key-password
```

Without `keystore.properties`, `assembleRelease` falls back to the local Android debug keystore.

---

> ⭐ **Enjoying Tally?** If it helps keep your finances a little calmer, consider starring the repo — it helps others discover it! Also check out its minimalist sibling [**Tidy**](https://github.com/lokiT26/Tidy) for 100% offline To-Dos, Notes & Widgets.