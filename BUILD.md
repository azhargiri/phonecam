# Build guide

## Requirements

- Android Studio Hedgehog (2023.1.1) or newer
- JDK 17 (bundled with Android Studio; select it as the Gradle JDK)
- Gradle 8.2 or newer within 8.x (the wrapper setting uses 8.2)
- Android SDK Platform 34
- A phone running Android 10 (API 29) or newer

## Get the code

    git clone https://github.com/azhargiri/phonecam.git

## Build with Android Studio

1. Choose **File > Open** and select the `phonecam` folder.
2. Wait for Gradle sync. The first sync downloads dependencies. Install SDK 34 if prompted.
3. If Android Studio offers to upgrade the Android Gradle plugin, skip it.
4. On the phone, enable Developer options (tap Build number seven times), then USB debugging.
5. Connect the phone, accept the debugging prompt and press **Run**.

## Build from the command line

The repository does not include the Gradle wrapper scripts yet. With Gradle 8.2 and JDK 17
installed, and `ANDROID_HOME` pointing to your Android SDK, generate them once:

    gradle wrapper --gradle-version 8.2

Then build and install (on Windows, use `gradlew.bat`):

    ./gradlew assembleDebug
    ./gradlew installDebug

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## View the stream

1. Open PhoneCam on the phone and allow camera access.
2. Run `adb forward tcp:8080 tcp:8080` on the computer.
3. Open http://localhost:8080 in Chrome or Firefox.

## Troubleshooting

- **SDK location not found:** set `ANDROID_HOME`, or add `sdk.dir=/path/to/sdk` to `local.properties`.
- **Unsupported Java or class file version:** set the Gradle JDK to 17.
- **Device not listed or unauthorized:** run `adb devices` and accept the prompt on the phone.
- **Page does not load:** keep the app in the foreground and run `adb forward` again after reconnecting.

The default port is 8080. To change it, enter a new one in the app, tap **Apply port**,
and use that number in `adb forward` and the URL.

## Reducing delay

- Test in Chrome or Firefox first.
- OBS: use a Browser source. A Media source buffers network input.
- VLC: `vlc --network-caching=100 http://localhost:8080`

## Release on GitHub

Open **Actions > Release > Run workflow**, enter a tag (for example `v0.1`) and run it.
The workflow builds the APK and attaches it to a new GitHub release.

To publish a signed release APK, add these repository secrets (Settings > Secrets and variables > Actions):

- `ANDROID_KEYSTORE_BASE64` (output of `base64 -w0 release.jks`)
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD` (optional; defaults to the keystore password)

Without them the workflow publishes a debug-signed APK instead.
