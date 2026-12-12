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

The source branch is being prepared for Play distribution. The direct APK updater and public APK release workflow have been removed from this work branch. The first signed AAB is not ready until a Play upload key is configured privately, the bundle builds successfully, and it is uploaded to Play Console for internal testing.
