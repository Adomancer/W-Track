# Provider Discovery & Integration Tracking — W-Track

**Document Status:** Provider Discovery Registry (PRD v1.4 — Section 11 & Gate G1 Input)  
**Primary Physical Test Device:** `vivo / iQOO Z10R` (`I2505`, Android 16 / API 36, Build `PD2512LF_EX_A_16.1.20.0.W20`, `arm64-v8a`)  
**Last Updated:** 2026-12-04

---

## 1. Initial PoC Provider Targets & Incremental Priority

> **M3a Tooling Readiness (Unit & Hardware-Verified):** `LocaleNumberParser` (`PAR-12`), `ProviderDateTimeParser`, `SensitiveContentGuard`, `FixtureAnonymizer`, `ProviderCatalog` (`:integration:providers`), and `GateG1Evaluator` (`:app`) are implemented and tested. `ProviderParsers.registered()` now exposes `JagoTransactionParser` (`v4`), `DanaTransactionParser` (`v3`), and `BcaTransactionParser` (`v2`), verified both against anonymized unit fixtures and under SQLCipher on `iQOO Z10R` (`IngestionAndLedgerInstrumentedTest`).

The owner has identified **three initial financial application targets** for PoC validation:

| Priority | Provider Target | Category | Implementation Sequence & Gate Rule |
| :-: | :--- | :--- | :--- |
| **1** | **Bank Jago** | Digital Bank | First parser built after ingestion foundation (**M0 → M1 → M2** complete) |
| **2** | **DANA** | E-Wallet | Second parser built incrementally after Priority 1 PoC capture/validation |
| **3** | **BCA** | Bank | Third parser built incrementally; must **not** block M0, M1, M2, or Bank Jago |

**Non-Blocking Phasing Rules:**
1. **Do NOT delay M0 or M1** for provider discovery or parser implementation.
2. Provider formats, package IDs, and notification schemas are **never assumed** from memory or third-party assumptions — every format must be captured and verified directly on the physical `iQOO Z10R` device (`PRD Section 11`).
3. **Ultimate PoC Objective:** Validate real notification ingestion, idempotency/deduplication, and canonical transaction normalization across all three applications (**Bank Jago**, **DANA**, and **BCA**) while preserving strict `TransactionParser` abstraction.

---

## 2. Package Discovery & On-Device Verification Registry

Verified directly against installed packages on the physical `vivo / iQOO Z10R` (`I2505`, Android 16 / API 36) via wireless ADB (`adb shell pm list packages | grep -iE 'jago|dana|bca|wtrack'`). *(Also present on device: `com.bcadigital.blu`, `com.bca.halobca.android`.)*

| Priority | Provider | Google Play Reference Candidate(s) | `iQOO Z10R` ADB Verification | Parser Subpackage (`:integration:providers`) |
| :-: | :--- | :--- | :--- | :--- |
| **1** | **Bank Jago** | `com.jago.digitalBanking` *(PT Bank Jago Tbk)* | **Verified:** `com.jago.digitalBanking` (`v8.99.1`, `versionCode=11100`, `POST_NOTIFICATIONS: granted=true` enabled by owner) | `wtrack.integration.providers.jago` |
| **2** | **DANA** | `id.dana` *(PT Espay Debit Indonesia Koe)* | **Verified:** `id.dana` (`v2.152.0`, `versionCode=21520016`, `POST_NOTIFICATIONS: granted=true`) | `wtrack.integration.providers.dana` |
| **3** | **BCA** | **BCA mobile:** `com.bca`<br>**myBCA:** `com.bca.mybca.omni.android`<br>*(PT Bank Central Asia Tbk)* | **Both Verified Installed:** `com.bca` (`v4.9.5`, `versionCode=1297`, `POST_NOTIFICATIONS: granted=true`) & `com.bca.mybca.omni.android` (`v2.23.0`, `versionCode=299`, `POST_NOTIFICATIONS: granted=true`) | `wtrack.integration.providers.bca` |

> **Module Scaling Note (PRD Section 12 & ADR-001):** During M3a and Gate G1, all three provider parsers reside in isolated subpackages (`jago`, `dana`, `bca`) inside the single pure-Kotlin `:integration:providers` module. Splitting into separate per-provider Gradle modules is evaluated post-Gate G1 only when complexity or build times justify it.

---

## 3. Provider Abstraction & Security Boundaries

1. **Zero Hardcoded Provider Logic in Core Services:** `WtrackNotificationListenerService`, `AllowlistManager`, and `IngestionPipeline` remain 100% provider-agnostic. Parsers implement `TransactionParser` (`:integration:api`) and register via Hilt `@IntoSet` into `ParserRegistry`.
2. **Strict Non-Collection of Credentials / OTPs:**
   - Never collect, persist as transactions, or retain OTPs, PINs, passwords, CVVs, or full account/card numbers (`PRD Section 1.4`, `9.1`).
   - Explicit OTP/security/login alerts must classify as `NotTransaction(SECURITY_NOTICE)` and purge payload immediately (or enter `NEEDS_REVIEW` without field guessing if OS Android 15+/16 OTP redaction stripped the body — `ING-06`).
3. **Sample Collection & Anonymization (`PRD Section 11`, `SECURITY.md §6.2`):**
   - Raw M3a sample collection is **off by default**, toggled explicitly per single source (max 14 days inside SQLCipher DB, excluded from backups).
   - Real account hints, names, references, and personal histories must be replaced with synthetic placeholders before committing fixtures to `:integration:providers/src/test/resources/`.
4. **Simplified Onboarding for New Banks & E-Wallets (`SmartParserRegistry`):**
   - For day-to-day additions (e.g., GoPay, OVO, SeaBank, blu, Livin', BRImo, BNI) — or unseen formats on existing built-in providers — `SmartParserRegistry` resolves in 3 tiers: **Built-In Parser → User Custom Pattern Rules (`custom_parser_rules`) → `GenericNotificationFallbackParser`**.
   - `GenericNotificationFallbackParser` filters group summaries, OTP/PIN/security notices, promos, failed attempts, and non-monetary pushes, and routes monetary candidates to **Needs Review** pre-filled (`ReviewReason.UNKNOWN_FORMAT`, never auto-confirmed).
   - Users can teach reusable patterns in one tap via **"Remember this notification pattern"** in Needs Review or via **Paste & Test** in **Notification Parsers** (`{AMOUNT}`, `{MERCHANT}`, `{REF}`, `{IGNORE}` placeholders, no raw regex). Newly saved rules automatically retry pending `NeedsReview` events for that source. M3a JSON sample export remains available in Diagnostics for developer fixture capture.

---

## 4. Per-Provider Discovery & Evidence Templates *(Populated on `iQOO Z10R` During M3a)*

> **Zero-Assumption Policy:** All notification template tables below are intentionally blank until verified from actual captures on the `iQOO Z10R` (`I2505`).

### 4.1 Priority 1 — Bank Jago
- **Verified Package ID(s):** `com.jago.digitalBanking`
- **Installed App Version & Channels:** `v8.99.1` (`versionCode=11100`); `POST_NOTIFICATIONS: granted=true` (enabled by owner); observed alert channel: `foreground`
- **Notification Fields Observed (`title` / `text` / `bigText` / `subText` / `channelId` / `isGroupSummary`):**
  - Transfer alerts: `title = "Jago"`, `text` and `bigText` contain identical full sentence ending with `"Need help? Contact Tanya Jago at 1500 746."`, `subText = null`, `channelId = "foreground"`, `isGroupSummary = false`
  - Android 16 auto-group summary: `title = null`, `text = ""`, `bigText = null`, `channelId = "foreground"`, `isGroupSummary = true`
- **Android 16 Identity Evidence (`notification_key` / `notification_id` / `notification_tag` / `posted_at` mutation on update/re-post):**
  - Individual transfer notifications use distinct integer `notificationId` values (`1144404937`, `1302759633`), `notificationTag = null`, distinct `notificationKey`
  - OS posts an empty group summary ~258ms after multi-notification arrival (`notificationId = 0`, `notificationTag = "0|com.jago.digitalBanking|g:Aggregate_AlertingSection"`, `isGroupSummary = true`)

**Empirical Verification Checklist (Bank Jago):**
- [x] Do notifications distinguish Jago Pockets (*Kantong*) with an account hint (`ACC-05`, `PAR-02`)? *(Yes: Pocket-to-Pocket templates include explicit pocket names such as `"Main Pocket Pocket"` / `"<Pocket Name> Pocket"`. External transfer alerts do not carry pocket hints and fall back to the single Bank Jago account link.)*
- [x] Are internal Pocket-to-Pocket movements pushed as notifications? How should direction (`INFLOW`/`OUTFLOW`) and `TRANSFER` type be classified? *(Yes: observed `"Rp... has been moved from your Main Pocket Pocket to your <Dest> Pocket."`, `"You've moved Rp... from <Src> Pocket to your <Dest> Pocket."`, and `"You've moved Rp... out of your <Src> Pocket."` Returning from a sub-pocket to Main Pocket uses `"out of your <Src> Pocket"` without repeating destination. Policy (`v3`): monitor `Main Pocket` exclusively (`OUTFLOW` when leaving `Main Pocket`, `INFLOW` when entering or returning to `Main Pocket`), ignore sub-pocket <-> sub-pocket movements and sub-pocket payments such as `"You've paid Rp33.000 with GoPay Tabungan Transaction."` via `NotTransaction(OTHER)` so GoPay Tabungan can be tracked separately without double-counting.)*
- [x] Which language(s) (`id-ID` vs `en-ID`) and number separators (`Rp50.000` vs `IDR 50,000.00`) appear? *(Observed English prose with Indonesian dot thousands formatting `Rp50.000` or `Rp 5.000`.)*
- [x] Does notification text carry a reliable timestamp/timezone or require `posted_at` fallback (`PAR-12`)? *(No timestamp inside text; requires `posted_at` fallback.)*
- [x] Are failed attempts, QRIS payments, and refunds/reversals pushed, and is a provider reference or balance reported? *(QRIS/merchant payments use `"You have paid Rp 5.000 to <MERCHANT>."`, incoming GoPay/wallet transfers use `"You've received Rp21.000 from <SENDER>."`, and e-wallet top-ups use `"You've topped up Rp20.000 to <TARGET>."`; no `providerReference` or reported balance is included. Failed/refund alerts still pending observation.)*

| Sample # (Anonymized) | Event Class | Direction (`INFLOW`/`OUTFLOW`) | Type | Language & Amount Format | Timestamp / TZ | Account Hint | Provider Ref | Balance Reported? | Ambiguities / Edge Cases |
| :-: | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `JAGO-01` | Transfer In (`"<SENDER> has sent Rp50.000 to you..."`) | `INFLOW` | `TRANSFER` | `en` text + `Rp50.000` (`id-ID` dot separator) | `posted_at` fallback | None | None | No | Strip `"Need help? Contact Tanya Jago at 1500 746."` footer |
| `JAGO-02` | Transfer Out (`"You've transferred Rp50.000 to <RECIPIENT>..."`) | `OUTFLOW` | `TRANSFER` | `en` text + `Rp50.000` (`id-ID` dot separator) | `posted_at` fallback | None | None | No | Strip `"Need help? Contact Tanya Jago at 1500 746."` footer |
| `JAGO-03` | Android 16 Auto-Group Summary (`g:Aggregate_AlertingSection`) | `—` (`NotTransaction(OTHER)`) | `—` | Empty (`""`) | `posted_at` | None | None | No | `isGroupSummary=true`; must filter before blank-body `NeedsReview` check |
| `JAGO-04` | Main Pocket -> Sub-Pocket (`"Rp250.000 has been moved from your Main Pocket Pocket to your <DEST> Pocket."`) | `OUTFLOW` | `TRANSFER` | `en` text + `Rp250.000` (`id-ID` dot separator) | `posted_at` fallback | `"Main Pocket"` | None | No | Double `"Pocket"` suffix (`"Main Pocket Pocket"`) -> strip 1 trailing `" Pocket"` |
| `JAGO-05` | Sub-Pocket -> Main Pocket (`"You've moved Rp250.000 out of your <SRC> Pocket..."`) | `INFLOW` | `TRANSFER` | `en` text + `Rp250.000` (`id-ID` dot separator) | `posted_at` fallback | `"Main Pocket"` | None | No | Destination omitted when returning to Main Pocket; if `<SRC>` is Main Pocket, treat as `OUTFLOW` |
| `JAGO-06` | Sub-Pocket <-> Sub-Pocket (`"You've moved Rp1.000 from <SRC> Pocket to your <DEST> Pocket..."`) | `—` (`NotTransaction(OTHER)`) | `—` | `en` text + `Rp1.000` (`id-ID` dot separator) | `posted_at` | None | None | No | Strip `"Click here to see how to add money to Jago."` + Tanya Jago footer; ignore completely |
| `JAGO-07` | Merchant / QRIS Paid (`"You have paid Rp 5.000 to <MERCHANT>..."`) | `OUTFLOW` | `PURCHASE` | `en` text + `Rp 5.000` (`id-ID` dot separator) | `posted_at` fallback | None | None | No | Space between `Rp` and digits; strip Tanya Jago footer |
| `JAGO-08` | Received From Wallet (`"You've received Rp21.000 from <SENDER>..."`) | `INFLOW` | `TRANSFER` | `en` text + `Rp21.000` (`id-ID` dot separator) | `posted_at` fallback | None | None | No | Strip Tanya Jago footer |
| `JAGO-09` | Top-Up E-Wallet (`"You've topped up Rp20.000 to <TARGET>..."`) | `OUTFLOW` | `TRANSFER` | `en` text + `Rp20.000` (`id-ID` dot separator) | `posted_at` fallback | None | None | No | Target may be masked (`DNID ...`) |
| `JAGO-10` | Sub-Pocket Spend (`"You've paid Rp33.000 with GoPay Tabungan Transaction..."`) | `—` (`NotTransaction(OTHER)`) | `—` | `en` text + `Rp33.000` (`id-ID` dot separator) | `posted_at` | None | None | No | Ignored for Bank Jago (`Main Pocket` only) to avoid double-counting funds moved to GoPay Tabungan |
| `JAGO-11` | Feature Promo (`"Atur budget habis gajian... Coba fitur Auto-Budgeting..."`) | `—` (`NotTransaction(PROMOTION)`) | `—` | No amount | `posted_at` | None | None | No | Non-monetary feature push on `foreground` channel |
| `JAGO-12` | Monetary Promo (`"Buy gold from Rp500,000 and get up to Rp1 million cashback..."` / `"Win Up to Rp5 Million for Top Spender!"`) | `—` (`NotTransaction(PROMOTION)`) | `—` | Contains promo `Rp` amount | `posted_at` | None | None | No | Must filter as `PROMOTION` AFTER exact transaction regexes even when promo mentions `Rp` |
| `JAGO-13` | Deposit / Forex / Scam-Tips Push (`"Special interest for 14-day deposit!"` / `"earn up to 7.75% p.a."` / `"Beware of scams..."`) | `—` (`NotTransaction(PROMOTION)`) | `—` | No `Rp` amount | `posted_at` | None | None | No | Marketing headline as `title` (not `"Jago"`) and no Tanya Jago footer |

---

### 4.2 Priority 2 — DANA
- **Verified Package ID(s):** `id.dana`
- **Installed App Version & Channels:** `v2.152.0` (`versionCode=21520016`); `POST_NOTIFICATIONS: granted=true`; observed channels: `fcm_default_channel_sound_2131951648` / `fcm_default_channel_sound_2131951645` (shared by transaction alerts and quest/promo pushes; numeric suffix changes across app updates) and `VPushChannel_0` (Vivo Push marketing promos such as Alipay+)
- **Notification Fields Observed (`title` / `text` / `bigText` / `subText` / `channelId` / `isGroupSummary`):**
  - Transfer In: `title = "DANA"`, `text` and `bigText` contain `"Rp2.000 telah diterima dari <SENDER> 💰"`, `subText = null`, `channelId = "fcm_default_channel_sound_2131951648"`, `isGroupSummary = false`
  - Quest / Mission Noise: `title = "DANA"`, `"Yay, kamu berhasil selesaikan quest!"` / `"Misi selesai🎉 Yuk, klaim hadiahmu sekarang!"` on the same channel
  - Android 16 auto-group summary: `title = null`, `text = ""`, `bigText = null`, `channelId = "fcm_default_channel_sound_2131951648"`, `isGroupSummary = true`
- **Android 16 Identity Evidence (`notification_key` / `notification_id` / `notification_tag` / `posted_at` mutation on update/re-post):**
  - Individual alerts use distinct integer `notificationId` values (`21004`–`21009`), `notificationTag = null`, distinct `notificationKey`
  - OS posts an empty group summary (`notificationId = 0`, `notificationTag = "0|id.dana|g:Aggregate_AlertingSection"`, `isGroupSummary = true`)

**Empirical Verification Checklist (DANA):**
- [x] How reliably can transaction alerts be separated from high-volume promo/voucher/loyalty push notifications (`NotTransaction(PROMOTION)`)? *(Observed quest/mission pushes, A+ Rewards coin promos mentioning `Rp400` / `Rp100Rb`, and DANA Cicil promos on the same FCM channel; filtered in `DanaTransactionParser` v2 even when promo text includes `Rp` prize amounts.)*
- [ ] Do DANA QRIS/merchant payments funded directly from linked Bank Jago or BCA debit cards trigger notifications from **both** apps (*One payment, two notifiers*, `PRD Section 11`)?
- [ ] Do pending vs completed payment updates reuse the same `(notification_id, tag)` or create separate keys?
- [ ] Are refunds/cashback rewards distinguishable from `PURCHASE` / `TRANSFER` (`PAR-10`)?
- [x] Does DANA expose `provider_reference` or updated wallet balance in notification extras? *(Not present in observed transfers or `"Pembayaran Rp27.000 ke INDOMARET berhasil."`; notably, DANA QRIS coin-claim pushes `"Transaksi QRIS-mu berhasil! Token kontribusimu sudah siap..."` omit the `Rp` amount completely and route to pre-filled `NeedsReview` as a manual entry reminder.)*

| Sample # (Anonymized) | Event Class | Direction (`INFLOW`/`OUTFLOW`) | Type | Language & Amount Format | Timestamp / TZ | Account Hint | Provider Ref | Balance Reported? | Ambiguities / Edge Cases |
| :-: | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `DANA-01` | Transfer In (`"Rp2.000 telah diterima dari <SENDER> 💰"`) | `INFLOW` | `TRANSFER` | `id-ID` + `Rp2.000` (dot thousands, no space) | `posted_at` fallback | None | None | No | Strip trailing `💰` emoji from `merchantRaw` |
| `DANA-02` | Quest Completed (`"Yay, kamu berhasil selesaikan quest!"`) | `—` (`NotTransaction(PROMOTION)`) | `—` | No amount | `posted_at` | None | None | No | Same channel as real tx; filter as `PROMOTION` |
| `DANA-03` | Mission Reward (`"Misi selesai🎉 Yuk, klaim hadiahmu sekarang!"`) | `—` (`NotTransaction(PROMOTION)`) | `—` | No amount | `posted_at` | None | None | No | Same channel as real tx; filter as `PROMOTION` |
| `DANA-04` | Android 16 Auto-Group Summary (`g:Aggregate_AlertingSection`) | `—` (`NotTransaction(OTHER)`) | `—` | Empty (`""`) | `posted_at` | None | None | No | `isGroupSummary=true`; must filter before blank-body check |
| `DANA-05` | Merchant Payment (`"Pembayaran Rp27.000 ke <MERCHANT> berhasil."`) | `OUTFLOW` | `PURCHASE` | `id-ID` + `Rp27.000` | `posted_at` fallback | None | None | No | Outgoing merchant payment |
| `DANA-06` | QRIS Coin Claim (`"Transaksi QRIS-mu berhasil! ... Klaim 20 Coin"`) | `OUTFLOW` *(NeedsReview)* | `PURCHASE` | No `Rp` amount in push | `posted_at` fallback | None | None | No | Must route to pre-filled `NeedsReview` (do not drop as `PROMOTION`) so user can fill missing amount |
| `DANA-07` | Prize / A+ Rewards Promo (`"...menangin Saldo DANA Rp100Rb..."` / `"...klaim di A+ Rewards"`) | `—` (`NotTransaction(PROMOTION)`) | `—` | Contains promo `Rp` amount | `posted_at` | None | None | No | Filter as `PROMOTION` even though text mentions `Rp` amount |
| `DANA-08` | DANA Cicil Promo (`"...Pakai DANA CICIL👆"`) | `—` (`NotTransaction(PROMOTION)`) | `—` | No amount | `posted_at` | None | None | No | Filter as `PROMOTION` |
| `DANA-09` | PLN Electricity Token (`"Yay! You bought electricity token. The number's <TOKEN>."`) | `OUTFLOW` *(NeedsReview)* | `PURCHASE` | No `Rp` amount in push | `posted_at` fallback | None | None | No | Route to pre-filled `NeedsReview` (`"Pembelian Token Listrik PLN"`) so user can enter missing amount |
| `DANA-10` | Feature / Game / Alipay+ Promos (`"Baru di DANA: Fitur Komunitas..."`, `"BONUS Beans 2x di Joy Games"`, `"Gunakan DANA lewat Alipay+"` on `VPushChannel_0`) | `—` (`NotTransaction(PROMOTION)`) | `—` | No amount | `posted_at` | None | None | No | Filter as `PROMOTION` (including `VPushChannel_*` marketing channel) |

---

### 4.3 Priority 3 — BCA (`BCA mobile` / `myBCA`)
- **Verified Package ID(s):** `com.bca` (`BCA mobile`) and `com.bca.mybca.omni.android` (`myBCA`) — both installed on `iQOO Z10R`; **`myBCA` (`com.bca.mybca.omni.android`) actively emits transaction Financial Diary pushes**
- **Installed App Version(s) & Channels:** `com.bca` `v4.9.5` (`versionCode=1297`), `com.bca.mybca.omni.android` `v2.23.0` (`versionCode=299`), both `POST_NOTIFICATIONS: granted=true`; observed `myBCA` channel: `General Notification`
- **Notification Fields Observed (`title` / `text` / `bigText` / `subText` / `channelId` / `isGroupSummary`):**
  - Financial Diary alerts: `title = "Financial Diary"`, `text` and `bigText` carry identical English summary (`"You received IDR 50,000.00 from ... at ... category."` / `"You spent IDR 50,000.00 at ..."`), `subText = null`, `channelId = "General Notification"`, `isGroupSummary = false`
  - Android 16 auto-group summary: `title = null`, `text = ""`, `bigText = null`, `channelId = "General Notification"`, `isGroupSummary = true`
- **Android 16 Identity Evidence (`notification_key` / `notification_id` / `notification_tag` / `posted_at` mutation on update/re-post):**
  - Individual alerts use distinct integer `notificationId` values (`285226`, `235859`), `notificationTag = null`, distinct `notificationKey`
  - OS posts an empty group summary ~229ms after multi-notification arrival (`notificationId = 0`, `notificationTag = "0|com.bca.mybca.omni.android|g:Aggregate_AlertingSection"`, `isGroupSummary = true`)

**Empirical Verification Checklist (BCA):**
- [x] Which app (`BCA mobile`, `myBCA`, or both) is installed and actively sends transaction push notifications vs only security/approval/promo pushes? *(Confirmed `myBCA` `com.bca.mybca.omni.android` emits Financial Diary transaction pushes; `com.bca` emitted zero pushes during test transactions.)*
- [ ] If both apps are installed, does one payment emit duplicate alerts across `com.bca` and `com.bca.mybca.omni.android`? *(Only `myBCA` fired for the tested account transfer; monitor QRIS/VA payments.)*
- [ ] How do BCA notifications report account hints (last 4 digits vs masked account), multi-account sources (`ACC-05`), or credit card transactions (`ACC-10`)? *(Not present in tested Financial Diary transfer alerts; sender name is partially asterisk-masked by myBCA.)*
- [ ] Do any BCA security/OTP/m-BCA activation alerts look similar to transactions or trigger Android 16 OTP redaction (`ING-06`)?
- [ ] How are transfer admin fees (e.g., BI-FAST / LLG / RTOL) reported — bundled in amount, separate text line, or separate alert (`TRF-04`)?

| Sample # (Anonymized) | App (`BCA mobile` / `myBCA`) | Event Class | Direction (`INFLOW`/`OUTFLOW`) | Type | Language & Amount Format | Timestamp / TZ | Account Hint | Provider Ref | Ambiguities / Edge Cases |
| :-: | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `BCA-01` | `myBCA` | Financial Diary Received (`"You received IDR 50,000.00 from <MASKED_SENDER> at Account Transfer category."`) | `INFLOW` | `TRANSFER` | `en` + `IDR 50,000.00` (`en-US` comma thousands, `.00`) | `posted_at` fallback | None | None | Sender name is pre-masked with `*` by myBCA |
| `BCA-02` | `myBCA` | Financial Diary Spent (`"You spent IDR 50,000.00 at Account Transfer."`) | `OUTFLOW` | `TRANSFER` | `en` + `IDR 50,000.00` (`en-US` comma thousands, `.00`) | `posted_at` fallback | None | None | Type derived from category/merchant label (`Account Transfer`) |
| `BCA-03` | `myBCA` | Android 16 Auto-Group Summary (`g:Aggregate_AlertingSection`) | `—` (`NotTransaction(OTHER)`) | `—` | Empty (`""`) | `posted_at` | None | None | `isGroupSummary=true`; must filter before blank-body `NeedsReview` check |

---

## 5. Gate G1 Evidence Log (`PRD Appendix C` Format)

Target thresholds (recommended baseline in `ADR-003`, formally locked before measurement window starts):
- **Duration & Volume:** Minimum **7 consecutive days** (preferably **14 days**), **$\ge 30$ statement transactions per provider**.
- **Coverage (`D / A`):** $\ge 90\%$ | **Completeness (`C / B`):** $\ge 95\%$ | **Wrong Amount / Direction:** $0$ unexplained.

*(Populate exclusively from each provider's official app statement as ground truth for `A` — never from W-Track's DB.)*

| Provider | Verified Package ID | Days | A: Tx in Statement | B: Tx Notifications Captured | C: Usable (Amount, Direction, Time) | D: Statement Tx with Usable Notification | Coverage (`D/A`) | Completeness (`C/B`) | Wrong Amount / Direction | Duplicates / Updates / Dual-Notifiers Observed | Notes |
| :--- | :--- | :-: | :-: | :-: | :-: | :-: | :-: | :-: | :-: | :--- | :--- |
| **1. Bank Jago** | `com.jago.digitalBanking` | — | — | — | — | — | — | — | — | — | Active daily-driver Gate G1 window (`7–14d`, `>= 30 tx`) in progress |
| **2. DANA** | `id.dana` | — | — | — | — | — | — | — | — | — | Active daily-driver Gate G1 window (`7–14d`, `>= 30 tx`) in progress |
| **3. BCA** | `com.bca.mybca.omni.android` (`myBCA`) / `com.bca` (`BCA mobile`) | — | — | — | — | — | — | — | — | — | Active daily-driver Gate G1 window (`7–14d`, `>= 30 tx`) in progress |
