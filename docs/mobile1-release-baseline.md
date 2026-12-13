# POND Mobile1 release baseline

## Fixed source and app identity

- Source baseline: `development/mobile1-solana-profile-setup-01` at commit `ea578ea7ee970a4fdb1ae41b1211d723a2059911`.
- Keep application ID `org.publicphoneverifier.android` unchanged.
- Target Android 16 (API 36) for new Google Play submissions.
- The existing debug APK is not a release baseline. Do not publish GitHub Actions APK artifacts or a second APK download route.
- Release through one Google Play app listing. Build and upload a signed Android App Bundle (AAB); Google Play generates device-specific APKs for users.
- Increase `versionCode` for every release.

## Signing and updates

- Enroll the app in Play App Signing. Google Play holds the app-signing key; CI uses a separate private upload key.
- Store upload-key material and passwords only in private GitHub Actions secrets. Back up the upload key securely.
- Use Google Play Core In-App Updates. Do not request `REQUEST_INSTALL_PACKAGES`, download replacement APKs in-app, or open Android's sideload installer.
- Prefer the flexible update flow for ordinary releases. Reserve immediate updates for critical fixes. Google Play handles the update installation and restart.
- Use the Play internal testing track for device checks. In-app update testing requires a build installed through Google Play, not a locally sideloaded debug APK.

## Transition from the old debug build

The first Play-signed installation may not update the old debug-signed APK in place. If Android reports a signature conflict, uninstall the old test build and install from the Play internal testing link. Uninstalling erases that app's local data, so preserve any needed records first.

## Current status

The source branch contains the Play in-app update flow and a signed-AAB build workflow. After the final CI cleanup, Android API 36 compilation/unit checks, JVM tests, CodeQL, and secret scanning all passed. CI compiles the debug APK for testing but does not publish it as a download artifact.

The signed AAB is not ready until these private signing secrets are configured: `PLAY_UPLOAD_KEYSTORE_BASE64`, `PLAY_UPLOAD_STORE_PASSWORD`, `PLAY_UPLOAD_KEY_ALIAS`, and `PLAY_UPLOAD_KEY_PASSWORD`. Then build the AAB, upload it to Play Console with Play App Signing enabled, and release it to the internal testing track. Install from that Play test link before checking the in-app update flow.
