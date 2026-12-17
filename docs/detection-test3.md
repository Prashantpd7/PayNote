# PayNote 2.0.12-test3

## What the reported test established

The user confirmed that Google Pay posted only a reward notification for the ₹1 payment, and no bank debit SMS/notification arrived. There was no payment-confirmation notification for PayNote to parse. A reward alert cannot establish an expense amount, recipient or success. This transaction cannot be recovered automatically by a notification-only implementation.

The user also confirmed that the declined PhonePe payment was started directly inside PhonePe. It was not a PayNote payment redirect. The underlying security-decline reason remains unknown; no claim is made that PayNote can remove PhonePe/bank security checks. No payment was attempted during development.

## Changes

- Home now shows only Pending payments and Payment history, under Your expenses. QR/mobile controls are hidden; retired payment screens are not restored after app recreation. Legacy implementation is retained internally for compatibility, but there is no visible home entry.
- Notification parsing/storage uses a separate executor, so a Notion network request cannot hold up detection.
- Expanded-title, InboxStyle text lines and MessagingStyle messages are supported in addition to basic notification text. MessagingStyle timestamps are retained for replay deduplication. Group summaries remain excluded to avoid treating aggregate counts as payments.
- Bank success/debit formats expanded; incoming transfers, requests, cancelled/unsuccessful messages and reward alerts remain excluded. Incomplete outgoing alerts remain reviewable.
- Listener connection state now reflects the running service; app resume attempts a throttled reconnect if access is granted but the listener is disconnected.
- Pending screen explains reward-only alerts and missing readable payment notifications. Diagnostics store only an allowlisted source name, fixed outcome code and timestamp, never raw notification text.

## Checks

| Check | Result |
|---|---|
| Release build and vital lint | PASS |
| Unit tests | PASS — 12 methods, including 38 parser fixtures across 6 methods |
| Instrumentation suite | PASS — 39 tests |
| Bank InboxStyle detection while Notion worker is blocked | PASS — ₹1 expense captured independently |
| Google Pay reward alert creates no expense | PASS |
| Inline reason/category actions and mock Notion dedupe | PASS |
| Home visual inspection | PASS — only two navigation cards |
| Release signature matches v2.0.11 | PASS |
| Git diff whitespace / signing-file audit | PASS — no keystore tracked/staged; no signing configuration change |
| Samsung phone install | not-run — phone disconnected from ADB; emulator updated instead |
| Real outgoing payment notification delivery | not-run — no real payment initiated |
| Direct PhonePe security decline | unresolved — provider-side reason unavailable |

An initial action test read Android's notification list before its asynchronous update was visible. The test now waits for the expected notification/action; the full suite then passed. This changed the test synchronization, not payment-success rules.

APK: `/Users/Prashant/My_Workspace/PayNote/release/PayNote-v2.0.12-test3.apk`

Logs: `.test-runtime/detection-test3-build.log`, `.test-runtime/detection-test3-instrumentation.log`.

Nothing was published. Real device installation must use this release-signed test APK with `adb install -r`, without uninstalling the user's existing app.

References: [Android notification fields](https://developer.android.com/reference/android/app/Notification), [PhonePe's description of its transaction security checks](https://www.phonepe.com/press/phonepe-rolls-out-phonepe-protect-to-safeguard-users-from-fraudulent-transactions/). Neither source establishes the specific cause of this user's decline.
