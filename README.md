# PayNote

PayNote is an Android app for recording UPI expenses on your phone and syncing selected records to a Notion workspace that you control. It is not a bank or payment processor: it prepares a UPI payment request and opens a UPI app installed on your device. You review and authorize the payment in that app.

## What it does

- Scan a UPI QR code or enter an Indian mobile number.
- Record the recipient, amount, reason, date, category, payment status, and selected UPI app in local app storage.
- Connect a Notion integration and select a page or expense table.
- Show transactions already in the connected Notion table in payment history. These rows are fetched on refresh and kept in memory only; edits and deletions are sent directly to Notion.
- Automatically sync eligible payment records to the selected Notion table, with a clear status on each history card.
- Choose whether to delete a payment from Notion, PayNote, or both from the history card's delete action; confirm before anything is removed.
- Add categories and use supported extra fields from the connected Notion table.
- Export a date-range statement as a PDF in Downloads.

## Privacy and data handling

- PayNote has no PayNote-operated server, account system, analytics, or crash-reporting service. Its app-level network requests go directly to Notion's HTTPS API when connecting, refreshing the selected table, or syncing expenses. When connected, PayNote refreshes the table schema when it returns to the foreground. Notion receives the data you choose to sync.
- QR scanning uses CameraX and ZXing on-device. Picked images are read through Android's file picker and decoded locally; PayNote does not upload QR images.
- The Notion integration key is encrypted on the device with AES-GCM using a key held by Android Keystore. Existing plaintext keys from earlier app versions are migrated to encrypted storage when read. Disconnect removes the saved key and its Android Keystore key.
- Payment records are stored in the app's private SQLite database, which is not encrypted at the database level. Android app backup is disabled. Local records remain on the device unless you delete them or clear/uninstall the app.
- Transactions that already exist in the connected Notion table are fetched into memory for display and are not copied into PayNote's local payment database. Editing or deleting one of these rows updates or trashes the Notion page directly. Locally recorded PayNote payments continue to be stored and synced as before.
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
