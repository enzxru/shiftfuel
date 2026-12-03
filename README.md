# ShiftFuel

Offline-first Android WebView app for the ShiftFuel nutrition guide. The full guide ships inside the APK as `app/src/main/assets/index.html` — no external hosting required.

**GitHub:** [enzxru/shiftfuel](https://github.com/enzxru/shiftfuel)

## Build the APK from GitHub (no Android Studio)

1. Open [Actions → Build ShiftFuel Debug APK](https://github.com/enzxru/shiftfuel/actions/workflows/build-apk.yml)
2. Click **Run workflow** → branch `main` → **Run workflow**
3. Open the finished run
4. Download the **ShiftFuel-debug-apk** artifact
5. Unzip it and install `app-debug.apk` on your phone

Every push to `main` (including edits to `app/src/main/assets/index.html`) also rebuilds and uploads that same artifact automatically.

Latest successful build: [Actions run #2](https://github.com/enzxru/shiftfuel/actions/runs/47191936475)

## Build locally (optional)

```bash
chmod +x gradlew
./gradlew assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

Needs JDK 17+.

## How it works

- `MainActivity` loads `file:///android_asset/index.html`
- JavaScript / DOM storage enabled; bundled file access only
- `http(s)` restaurant nutrition calculator links open in the system browser
- Edge-to-edge system bar insets (SDK 36) and back-gesture WebView history
- Pull-to-refresh reloads the local guide

## Editing the guide

Update `app/src/main/assets/index.html`, push to `main`, then download the new APK from Actions.
