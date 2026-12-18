# MiniPod for Android

Native Kotlin app with Jetpack Compose. Requires JDK 17 or later and the Android SDK (API 36).

## Build

The build needs MarmotKit (group chats). Download `marmotkit-android-0.23.0.zip` from the
[MarmotKit release](https://github.com/marmot-protocol/mdk/releases/tag/marmotkit-v0.23.0), check its
sha256 (it's in `app/build.gradle.kts`), unzip it, then:

```bash
./gradlew assembleDebug -Pminipod.marmotkit.dir=/path/to/marmotkit-android-0.23.0
./gradlew testDebugUnitTest -Pminipod.marmotkit.dir=/path/to/marmotkit-android-0.23.0
```

`assemblePreview` makes an optimised build that installs next to the store app.

## Layout

- `core/` - Nostr, audio, keys, encryption, uploads, notifications
- `presentation/mp/` - the screens
- `di/AppModule.kt` - dependency setup (Koin)

Keys are stored encrypted with the Android Keystore. **Connect through Tor** (Settings) sends the
app's connections through [Orbot](https://orbot.app).
