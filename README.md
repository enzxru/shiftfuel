# ShiftFuel

Offline-first Android WebView wrapper for the ShiftFuel nutrition guide. The full guide ships inside the APK as `app/src/main/assets/index.html` — no GitHub Pages, Cloudflare Pages, or other external hosting required.

## Requirements

- JDK 17+
- Android SDK (installed automatically by Gradle / CI)

## Build locally

```bash
chmod +x gradlew
./gradlew assembleDebug
```

Debug APK output:

```
app/build/outputs/apk/debug/app-debug.apk
```

## How it works

- `MainActivity` loads `file:///android_asset/index.html`
- JavaScript / DOM storage enabled; file access allowed only for bundled assets
- `http(s)` restaurant nutrition calculator links open in the system browser
- Edge-to-edge system bar insets (SDK 36) and `OnBackPressedDispatcher` WebView history
- Pull-to-refresh reloads the local guide

## Editing the guide

Update `app/src/main/assets/index.html`, then push to `main`. GitHub Actions rebuilds and uploads the `ShiftFuel-debug-apk` artifact automatically.

## CI

`.github/workflows/build-apk.yml` runs on every push to `main` and on `workflow_dispatch`.
