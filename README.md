# PayNote

PayNote is an Android app for recording UPI expenses on your phone and syncing selected records to a Notion workspace that you control. It is not a bank or payment processor: it prepares a UPI payment request and opens a UPI app installed on your device. You review and authorize the payment in that app.

## What it does

- Scan a UPI QR code or enter an Indian mobile number.
- Record the recipient, amount, reason, date, category, payment status, and selected UPI app in local app storage.
- Connect a Notion integration and select a page or expense table.
- Show transactions already in the connected Notion table in payment history. These rows are refreshed in the background and cached privately on the device for fast startup; edits and deletions are sent directly to Notion.
- Automatically sync eligible payment records to the selected Notion table, with a clear status on each history card.
- Choose whether to delete a payment from Notion, PayNote, or both from the history card's delete action; confirm before anything is removed.
- Add categories and use supported extra fields from the connected Notion table.
- Export a date-range statement as a PDF in Downloads.

## Privacy and data handling

- PayNote has no PayNote-operated server, account system, analytics, or crash-reporting service. Its expense-sync requests go directly to Notion's HTTPS API when connecting, refreshing the selected table, or syncing expenses. When connected, PayNote refreshes history in the background, reusing a recent refresh for brief app switches. Notion receives the data you choose to sync.
- QR scanning uses CameraX, bundled ML Kit barcode scanning, and ZXing on-device. [ML Kit](https://developers.google.com/ml-kit/terms) sends SDK performance and usage metrics to Google. Images and QR results are processed locally. Picked images are read through Android's file picker and decoded locally; PayNote does not upload QR images.
- The Notion integration key is encrypted on the device with AES-GCM using a key held by Android Keystore. Existing plaintext keys from earlier app versions are migrated to encrypted storage when read. Disconnect removes the saved key and its Android Keystore key.
- Payment records are stored in the app's private SQLite database, which is not encrypted at the database level. Android app backup is disabled. Local records remain on the device unless you delete them or clear/uninstall the app.
- Transactions that already exist in the connected Notion table are kept in a replaceable snapshot in the app's private files for immediate display after reopening. The snapshot is not encrypted, is scoped to the connected table, and is cleared on disconnect. These rows are not copied into PayNote's local payment database. Editing or deleting one of these rows updates or trashes the Notion page directly. Locally recorded PayNote payments continue to be stored and synced as before.
- PayNote sends a UPI request to the UPI app you select. That request includes the recipient's UPI ID or mobile number, recipient name when available, amount, and payment note. The payment app and its provider handle the payment under their own privacy and security policies.
- When you sync an expense, PayNote sends the expense fields you entered to Notion. The app-created Notion record can include the recipient identifier, payment time, and status in its managed Comment field. Notion's service stores and processes synced data under your Notion account and Notion's terms.
- Exported PDFs contain payment information and are saved in the device's shared Downloads folder, where other apps with appropriate access may be able to read them.
- The history delete action lets you select Notion, PayNote, or both, followed by a separate confirmation. If the Notion request fails, a selected local copy is kept. Disconnecting Notion removes the local integration key and connection details, but keeps local payments and does not change Notion.
- The app cannot protect data on a rooted, compromised, or unlocked device, or control how Notion, Android, your keyboard, or a chosen UPI app handle data.

## Notion setup

1. Create a Notion integration and copy its secret key. Keep it private.
2. Share only the page you want PayNote to use with that integration. Avoid granting access to your whole workspace, and grant only the Notion permissions the integration requires.
3. In PayNote, tap **Not connected**, enter the key, and select the page or matching expense table.
4. Allow the requested Notion access so PayNote can read and update the selected table. If the selected page has no compatible table, PayNote can create one there. Existing table rows appear in payment history after the connection is refreshed.
5. Complete payments as usual; eligible records sync automatically. Check each payment card's status. If a record was deleted in Notion, its card offers **Update on Notion** to add it back.

The standard expense table uses **Used for..**, **Amount**, **Date**, and **Category**. Deleting a record from Notion is available from the payment-history delete action.

## Permissions

- **Camera**: scan a UPI QR code. You can instead choose an image.
- **Internet**: contact the Notion API when connecting, refreshing the selected table, or syncing.
- **Notifications**: show an optional payment-success notification and update action.
- **Legacy storage write (Android 9 and earlier only)**: save a statement PDF to Downloads. Newer Android versions use the system Downloads provider.
- **UPI app visibility**: check for a small allowlist of known payment apps so PayNote can offer installed apps.

## Build

Requirements: JDK 17 and Android SDK Platform 34.

```sh
./gradlew :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it on an Android 8.0 (API 26) or newer device or emulator. Android may require you to permit installation from the app you use to open the APK.

For a signed release build, set `PAYNOTE_STORE_FILE`, `PAYNOTE_STORE_PASSWORD`, `PAYNOTE_KEY_ALIAS`, and `PAYNOTE_KEY_PASSWORD` in the build environment, or add the equivalent `storeFile`, `storePassword`, `keyAlias`, and `keyPassword` values to the ignored `keystore.properties` file. Then run `./gradlew :app:assembleRelease`. Without all four values, Gradle produces an **unsigned** APK. Never commit or upload the keystore or credentials. Back up the keystore securely: future updates to an installed release must use the same signing key.

Run the local QR decoder unit test with:

```sh
./gradlew :app:testDebugUnitTest
```

Run Android Keystore tests on a connected device or emulator with:

```sh
./gradlew :app:connectedDebugAndroidTest
```

## License

PayNote is licensed under the MIT License; see [LICENSE](LICENSE). Third-party libraries retain their own licenses.

## QR payment handoff (2.0.4)

Earlier versions reduced a scanned QR to its recipient ID and name. That discarded merchant category, transaction reference, and signature fields before opening the payment app. PayNote now retains the original QR in the payment draft, including across activity recreation, and forwards its metadata and encoding. Unsigned requests only receive an open amount and missing note/currency. QR invoice amounts and existing payment notes are preserved; your expense note remains in PayNote. Signed requests are passed unchanged with no alternate URL scheme; confirm or enter the amount in the payment app. Ambiguous duplicate fields and malformed amounts are rejected.

This fixes payload loss, but does not establish the exact reason for a past bank or PhonePe rejection. External UPI intents and scans inside PhonePe are different entry paths and remain subject to payment-provider checks. PayNote cannot guarantee approval or bypass security checks. If a valid request is still declined, check its final status in PhonePe before retrying, and use PhonePe's own scanner when instructed by PhonePe.

Research: [Google's Android UPI intent integration](https://developers.google.com/pay/india/api/android/in-app-payments) and [NPCI linking specification v1.6 (historical draft, mirrored PDF)](https://www.labnol.org/files/linking.pdf), especially parameter preservation and signed URI handling. No merchant credentials, codes, signatures, or transaction references are fabricated.

Device acceptance check: scan the same merchant QR in PayNote, verify the recipient and amount in PhonePe, authorize there, and check the final status. Repeat with a personal QR and an invoice QR. Emulator regression tests validate URI preservation, not bank settlement or PhonePe acceptance.

## Payment confirmation and Notion sync (2.0.5)

Opening or returning from a UPI app does not confirm payment. PayNote saves an unverified attempt after a successful app launch and handles explicit UPI status callbacks, including separate Status extras. Success is labelled as reported by the UPI app; pending/submitted stays pending, failure stays failed, and missing or conflicting results stay unverified. Android activity result codes alone never establish success or failure. Saved attempt IDs allow a late callback after returning/recreation to update the right record; a callback never overrides a status explicitly confirmed by the user.

Only successful payments auto-sync to Notion by default. Failed, pending, not-done and unverified payments stay local, including across restarts and background retries. Tap the payment status to choose Successful, Pending, Not done, Failed or Not verified, or choose **Update on Notion** without changing the payment status. Explicit manual upload authorization survives offline retries. Successful manual confirmation queues automatic sync. Payment status remains visible separately from **Updated on Notion**. Status changes do not delete existing Notion rows. The database upgrade stops previously queued unverified auto-uploads without deleting historical records or remote pages.

There is no universal continuous payment-status feed for arbitrary recipients in PhonePe, Google Pay, Paytm or Amazon Pay. PayNote cannot inspect another app's private state, and some apps do not return a usable result. App-reported success is not independent bank settlement verification: [Google's integration guide](https://developers.google.com/pay/india/api/android/in-app-payments) requires a PSP/payment-aggregator check for authoritative confirmation. This app has no such merchant backend for arbitrary scanned recipients. Check the payment app's transaction history before manually confirming an unverified payment or retrying it. No PIN, bank credentials, notification scraping or accessibility monitoring is used.

## History search and manual entries (2.0.6)

- Search by reason, recipient, UPI ID, category, amount, date, app or payment status. Focus the search box to choose a month and year. Clear filters restores the full history; the search and month survive screen recreation. Monthly totals reflect visible matches. PDF export continues to use the date range selected in its own dialog.
- A small upward arrow appears at the bottom right while scrolling and returns to the top.
- The plus button adds an expense without launching a payment app. Fill Used for, Amount, Date, Category and any required table fields. Update on Notion saves the entry locally first and explicitly authorizes upload, including offline retry. Entries appear under their selected date. A manual entry does not assert a successful payment.
- Notion credentials remain saved. Cached history appears immediately on subsequent launches; a progress indicator explains refreshes and a retry message explains errors. The first load still requires the network. Background refresh skips view/name lookups when already known, uses one paginated table fetch for both history and local-link verification, and avoids duplicate refreshes during brief app switches. Cached history is never used as payment confirmation or permission to sync an unverified payment.

## QR compatibility and native payment alternative (2.0.11)

Camera scanning now uses the local decoder when ML Kit returns no result, and local decoding supports inverted QRs. Payment handoffs use the standard UPI route; speculative private app schemes are removed. The app picker also discovers installed standard UPI handlers beyond the known brands.

For a declined external handoff, **Pay inside UPI app instead** opens the selected payment app and copies the recipient ID. Scan the original QR there (or select its image), verify the details, and confirm the outcome back in PayNote. **Save original QR** writes a PNG of the retained payload using the Android file picker; it does not add the entered amount/note or alter signed fields. An app launch never confirms payment. Image payments can have lower limits.

Personal/offline QR scanning and external merchant checkout are different payment flows. PayNote cannot grant merchant eligibility, validate a bank beneficiary, manufacture a signature or guarantee that providers remove warnings. See the [research, actual-QR analysis, changes and acceptance limits](docs/upi-qr-investigation.md).
