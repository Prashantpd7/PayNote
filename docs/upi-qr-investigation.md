# PayNote QR/payment investigation — 16 December 2026

## Result

The supplied wallet QR decodes correctly. Its recipient address already ends in `.wallet@phonepe`; PayNote did not create or substitute that address. The current URI builder retains every field in this QR. The reported failure occurs after handoff/authorization, not during barcode decoding.

The evidence strongly points to an external-payment eligibility restriction for this recipient, rather than an ordinary bank-account spending limit. This is not a confirmed provider rejection code: no PhonePe, Google Pay, bank, or NPCI transaction trace is available. Successful direct scanning does not guarantee successful Android intent initiation.

Version 2.0.11 fixes scanner fallback coverage, removes speculative private URL routes, discovers additional installed standard UPI handlers, and provides an explicit native-payment alternative. It does **not** claim to make all recipients eligible for external intents or to eliminate provider warnings.

## Actual QR analysis

Decoded locally with ZXing from the original JPEG in Downloads. The same JPEG is also used as a private emulator fixture, outside the repository and release APK. The identifier and display name below are anonymized; other fields retain the observed values.

```text
upi://pay?pa=[recipient]-6.wallet@phonepe&pn=Example%20Person&mc=0000&mode=02&purpose=00
```

| Field | Observed value | Finding |
| --- | --- | --- |
| `pa` | Wallet VPA shown on the original screenshot | Matches the recipient displayed after PayNote handoff |
| `pn` | `Example%20Person` | QR-supplied name; not independent bank verification |
| `mc` | `0000` | No substantive merchant category supplied; not evidence of verified merchant status |
| `mode` | `02` | Secure-QR label in the historical linking specification; does not itself contain a signature |
| `purpose` | `00` | Preserved by PayNote |
| `sign`, `orgid`, `tr`, `am`, `cu`, `tn` | Absent | This payload has no cryptographic signature, issuer ID, order reference, fixed amount, currency, or note |

For the reported ₹1 / Testing example, PayNote appends exactly:

```text
&am=1.00&tn=Testing&cu=INR
```

It does not replace `pa`, `pn`, `mc`, `mode`, or `purpose`. No signature, merchant category, issuer ID, or verification flag is fabricated. The source QR's `mode=02` without `sign` is an observation, not sufficient evidence that PhonePe's original QR is invalid.

## Why website checkout differs

Google's supported Android integration is a merchant payment integration. Its prerequisites include verified merchants and bank/PSP APIs for checking payments. A merchant checkout's order/payment request is not interchangeable with an arbitrary recipient QR converted into an external intent. A gateway integrated to collect for an onboarded merchant is not automatically a way to pay every unrelated personal VPA.

Source: [Google Pay integration prerequisites](https://developers.google.com/pay/india/api/android/overview), [Android intent integration](https://developers.google.com/pay/india/api/android/in-app-payments).

NPCI OC76A, dated 12 March 2024, disallows P2P intent transactions and restricts intents for offline non-verified merchants. It separately describes QR share-and-pay limits. The NPCI-hosted historical PDF URL currently returns a JavaScript site shell to this research tool, so the substantive wording was checked against a published reproduction, not misrepresented as a successfully retrieved primary PDF. OC76B is a subsequent August 2024 addendum; its existence/date was independently checked, but the available primary PDF URL also returned the site shell. These sources establish the relevant flow distinction, not the exact current risk decision for this transaction.

Sources: [OC76A reproduction](https://taxguru.in/finance/npci-circular-revision-transaction-limits-upi-merchants.html), [OC76B notice](https://teamleaseregtech.com/updates/article/34928/npci-issued-an-addendum-to-npciupi2023-2476a-revision-in-transaction-l/).

## What the green shield does and does not prove

NPCI's beneficiary-name instruction describes displaying the banking name fetched through address validation. A name read from `pn` is not equivalent. PayNote has no PSP connection or beneficiary-validation API. It cannot generate PhonePe's shield or determine a recipient's verified-merchant status from a QR's display name. Its absence on a different PhonePe screen is not, by itself, proof that validation was skipped.

Sources: [NPCI beneficiary-name circular](https://www.npci.org.in/uploads/UPI_OC_No_101_A_FY_2025_26_Strengthening_beneficiary_name_verification_and_display_during_UPI_transactions_eb7bd7ed72.pdf), [UPI participant responsibilities](https://pay.google.com/intl/en_in/about/external/npci/).

Providing native UPI validation/payment functionality comparable to a participating UPI app requires the appropriate PSP integration and participation arrangements. It cannot be implemented solely by changing Android intent extras.

## Code audit and changes

- `QrCamera`: ML Kit reads raw QR text. The camera previously used ZXing only when ML Kit threw an exception. It now also falls back on an empty result, matching gallery behavior.
- `LocalQrDecoder`: the shared decoder now tries inverted luminance after normal decoding. This covers white-on-black codes in camera and gallery fallback paths. It does not change the decoded string.
- `Payments`: existing parsing rejects ambiguous duplicate fields, malformed amounts and non-UPI payloads. Existing handoff preserves merchant/order metadata, fixed amounts and existing payment notes; signed requests stay unchanged. Tests now explicitly cover the actual wallet QR structure and signature absence.
- `UpiApps`: only the standard `upi://pay` URI is sent. Previously guessed private schemes have been removed; they could open a different route and were not proof of native scanner equivalence. Additional exported standard UPI handlers are discovered instead of relying exclusively on a fixed brand list.
- `MainActivity`: “Pay inside UPI app instead” opens the chosen app's home screen with the VPA copied. Users scan the original QR there, or use its image; personal transfers may use the copied ID. This is an explicit alternative, not an automatic payment retry.
- `OriginalQrImage`: saves the retained QR payload as a PNG via Android's file picker. It does not append the expense amount/note or modify signatures. Opening or saving does not count as payment success. Existing unverified/manual-confirmation rules remain in effect.

The native alternative requires user interaction inside the payment app. Gallery scanning can have lower limits and provider restrictions. For an invoice/order, scan the original QR rather than replacing it with a simple VPA transfer, which can lose order attribution.

## Scope and acceptance

Supported: ordinary UPI payment URIs with valid fields, including personal/wallet structures, merchant metadata, fixed-amount invoices and signed requests; camera and image scanning.

Not promised: arbitrary worldwide QR formats, Bharat/EMV conversion, proprietary web/payment links, automatic beneficiary verification, expired orders, foreign payment networks, or guaranteed bank authorization. Unsupported codes stay explicit rather than being guessed into a payment.

Automated validation covers decoding, payload preservation, QR-image round trips, invoice constraints, standard routes, help-dialog cancellation and payment-status handling. No live funds are transferred by the tests. Real-device acceptance must still check a personal QR, this wallet QR, and a valid online merchant invoice in the selected UPI app; compare recipient, amount, final app status and actual debit before confirming success in PayNote.

### Executed checks

- JVM unit suite: passed, including inverted QR decoding across all four rotations.
- Android 14 emulator: 22 targeted tests passed, zero skipped or failed, using the isolated `dev.quickupi.qrtest` application ID.
- The private real-image test decoded the supplied JPEG and verified its entire retained payload and exact ₹1 / Testing handoff.
- No real PhonePe/Google Pay payment, live bank authorization or settlement has been tested. The APK is a compatibility/workaround build, not a certified fix for provider eligibility restrictions.
- Release build and release vital-lint checks passed. APK package `dev.quickupi`, version `2.0.11` / code `16`; signing certificate matches `2.0.10`.
- Release APK inspected: private QR fixture excluded. SHA-256: `9f407b0509564a38c5969ce7dec0addc4df404941eff04d912d59216f45b34df`.
