# Pending payments UI update — 2.0.12-test2

- Home entry now uses the same card height, icon/chevron alignment, font weight, colors and spacing as Mobile number and Payment history.
- Pending screen uses a standalone green back arrow and a native payment-detection switch. No Detection setup button remains.
- Detection OFF persists and stops listener processing. Existing pending expenses remain available.
- While detection is enabled, a lifecycle-aware permission prompt checks notification-listener access, PayNote notification permission and its detected-payments channel. Prompts disappear after permissions are enabled and return if permissions are missing. Deliberately turning detection off stops prompts. Android settings still grants permissions; the app cannot grant them itself. No Accessibility permission was added.
- Payee, reference and time controls are removed from the pending editor. Parsed recipient/reference information remains internally. Date selection updates its displayed date. Category and required Notion fields remain to support valid expense updates.
- Pending cards show the date without time. Unchanged cards are no longer rebuilt every two seconds.

Validation: release build/vital lint and all 9 unit tests passed. Emulator visual checks covered home alignment, back arrow, switch, initial permission prompt, pausing detection and automatic dismissal after granting access/notifications. The final visual refinement removes text from the native switch thumb and matches the heading color. The complete instrumentation suite was not rerun for this UI revision; the previous test1 run passed 38 tests. Real payment detection remains subject to phone testing.

APK: `release/PayNote-v2.0.12-test2.apk`. Installed over the existing signed app on the connected Samsung phone without uninstalling. No GitHub release published.
