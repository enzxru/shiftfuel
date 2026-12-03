# ShiftFuel

Minimal native Android WebView wrapper for the ShiftFuel nutrition guide.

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

## Configure the guide URL

Edit `SHIFT_GUIDE_URL` in `app/src/main/java/com/shiftfuel/app/MainActivity.java`:

```java
public static final String SHIFT_GUIDE_URL = "https://YOUR-HOSTED-URL/index.html";
```

## Features

- Edge-to-edge WebView with system bar insets (Android 16 / SDK 36)
- Back gesture navigates WebView history via `OnBackPressedDispatcher`
- Pull-to-refresh reload for offline / stale content
- External nutrition sites (Wawa, Taco Bell, Wingstop, Chick-fil-A, Burger King, Wendy's) open in the system browser

## CI

GitHub Actions workflow `.github/workflows/build-apk.yml` builds a debug APK on pushes to `main` and `workflow_dispatch`, then uploads the `ShiftFuel-debug-apk` artifact.
