# PayNote 2.0.12-test1 — notification detection test report

Test build only. No GitHub release or push was performed.

APK: `/Users/Prashant/My_Workspace/PayNote/release/PayNote-v2.0.12-test1.apk`

## Built

- NotificationListenerService with a central UPI/bank package allowlist and default SMS support. Unrelated packages are rejected before notification extras are read. Parsing runs locally; raw notification text is not saved or logged.
- Pending payments home entry/count, compact existing-style cards, editable details, confirmation before Notion sync, and persistent dismissed-payment deduplication.
- Parsed amount, payee, notification timestamp and reference; incomplete outgoing messages remain reviewable. Unconfirmed detections have UNKNOWN payment status and do not auto-upload.
- Local predictions from cached Notion rows, confirmed payments and edited pending entries. Name normalization handles case, spacing, Store/Shop suffixes and UPI address name parts. Repeated matching reason wording can supply a pattern when historical rows have no payee. Unknown categories stay blank.
- Category notification actions and inline reason reply. Existing Notion retry and row-linking behavior is reused; detected references are included in the special Comment field when that field exists.
- Permission onboarding, access/disconnection warnings, restart rebind request, battery-settings guidance and source-notification reminders.
- Database version 7 adds detection tables. Package ID and signing configuration are unchanged; QR/mobile screens and history layout were retained.

## Verification

| Item | Result | Evidence / scope |
|---|---|---|
| Build test APK | PASS | Debug/test/release builds and release vital lint completed. |
| Parser | PASS | 21 fixtures: 8 outgoing cases (four UPI apps, three bank formats and comma-format amount), 11 rejected cases, 2 incomplete cases. |
| Unit regression suite | PASS | 9 test methods, zero failures/errors/skips. |
| Instrumentation regression suite | PASS | 38 tests, zero failures, isolated emulator-5556. |
| Cross-source dedupe | PASS | UPI and bank SMS with the same reference produce one pending entry. |
| Remove/replay | PASS | Removed entry stays dismissed when replayed; incomplete draft survives reopening the store. |
| Synthetic detection and review | PASS | Synthetic PhonePe StatusBarNotification passed directly to the listener; parsed fields, pending entry and Android notification verified. This is not OS delivery from an installed PhonePe app. |
| Notion update / duplicate prevention | PASS | Confirmed detection creates exactly one row against the mock Notion service; repeat update creates none; synced detection leaves Pending and retains its history record. |
| Notification actions | PASS | Actual PendingIntent inline reply saves Lunch; category action confirms the expense without opening an activity. Subsequent mock sync creates one row. A category action calling the real Notion API was not tested. |
| Permission-off warning | PASS | Pending screen with access disabled displays the warning. Revoking previously enabled access during a live OS listener session was not run. |
| Local learning | PASS | Normalized shop name predicts Food and the most frequent reason Lunch; an unknown payee has no prediction. |
| Version 6 to 7 migration | PASS | In-memory migration preserves an existing row and creates both detection tables. Existing older migration regression also passes. |
| APK signing | PASS | APK verifies and its signing certificate matches v2.0.11. No signing configuration/key changed. |
| Git audit | PASS | No keystore files tracked or staged; no new credentials added. Build/runtime directories are ignored. Changes remain uncommitted. |
| Real UPI/bank notification delivery | not-run | Requires the user's own phone and actual source-app notifications. |
| Reboot, OEM battery restrictions and prolonged offline recovery | not-run | Rebind/retry implementation exists; device behavior requires real-phone validation. |
| User's historical Notion dataset and live API | not-run | No user token requested or used. Predictions depend on recognizable names or repeated reason patterns. |

Logs: `.test-runtime/verified-build.log`, `.test-runtime/instrumentation-final.log`; unit XML reports: `app/build/test-results/testDebugUnitTest/`.

## Limits of this first build

Notifications are evidence to review, not bank-side payment verification. PayNote cannot detect a payment when neither the payment app nor the bank/SMS app posts a readable notification. User confirmation/category selection controls upload.

The parser is conservative and sample-based, not universal. WhatsApp is especially restricted to bank-style debit messages with a reference to avoid treating ordinary chats as payments; actual WhatsApp Pay coverage is unproven. Some SMS variants, languages, redacted text, or promotional text mixed with payment details may be missed. If a notification contains no outgoing-payment signal it is ignored.

Notion learning reuses the existing disk cache and background refresh, including its short refresh throttle. A separate incremental Notion synchronization engine was not added; refreshes beyond the existing throttle still fetch the table. No extra network fetch occurs solely for a prediction. History rows without a recognizable payee or repeated matching reason may not yield a prediction.

Incomplete drafts appear in Pending; they acquire a history record once usable amount/payee details are available and the record is created. Removal of an entry already queued for sync is blocked to avoid a sync/delete race. Extra required Notion sections still need user completion before upload.

## Phone test

1. Install the test APK over the existing app; do not uninstall your real installation.
2. Open Pending payments → Detection setup. Enable notification access and PayNote notifications. Allow unrestricted battery use and keep bank/UPI notifications enabled.
3. Make your normal payment directly in your UPI app. If a readable supported notification arrives, check the pending amount, payee, date and any prediction.
4. Choose a category or edit the details, then Update. Check that exactly one expense appears in your Notion table.
5. If nothing appears, first check whether the source app or bank actually posted a notification. This build does not replace missing notifications with screen access or QR verification.
