# <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="96" height="96" alt="Boox Reader icon" align="left" /> Boox Reader

Private EPUB reader for Android with resilient cloud sync and AI-linked notes, tuned for e-ink devices (Boox).

[Website](https://pjiaquan.github.io/booxreader/) ·
[GitHub Releases (APK)](https://github.com/pjiaquan/booxreader/releases) ·
[Privacy Policy](docs/privacy.html)

## Highlights

- EPUB reading tuned for e-ink (reduced motion + refresh controls)
- Sync progress, bookmarks, and notes via Supabase
- Backup EPUB files via Cloudflare R2 (checksum-based)
- Improved language/i18n support across locales

## Build

- Debug (GitHub): `./gradlew :app:assembleGithubDebug`
- Release APK (GitHub, with self-update): `./gradlew :app:assembleGithubRelease`
- Release AAB (Google Play, no `REQUEST_INSTALL_PACKAGES`): `./gradlew :app:bundlePlayRelease`

## Install to device (ADB)

- Debug: `adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk`
- Release: `adb install -r app/build/outputs/apk/github/release/app-github-release.apk`

## Releases

Releases are built and published automatically by GitHub Actions:

- **Daily** — `daily-release.yml` runs every day at 02:00 UTC. If there are new commits since the last tag, it bumps `versionCode`/`versionName` (`incrementVersionCode` task), commits the bump to `main`, tags it `v<versionName>`, and publishes the signed APK/AAB through the shared pipeline (`release-build.yml`). It skips automatically when nothing changed since the last tag.
- **Manual** — push a `v*` tag, or trigger the *Android Release APK* workflow from the Actions tab (you may specify a tag).

Telegram release notifications are sent when `TELEGRAM_BOT_TOKEN` / `TELEGRAM_CHAT_ID` secrets are configured.

## Helper script

`./run.sh` automates building + installing. It only uninstalls when a signing-key mismatch is confirmed (or when Android reports a signature incompatibility during install).

If you want signing-key verification before install, ensure `apksigner` is available:

```bash
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"
export PATH="$ANDROID_SDK_ROOT/build-tools/35.0.0:$PATH"
apksigner version
```
