# PhoneCam

1. Open this folder in Android Studio, sync, and run on a phone with USB debugging on.
2. On the computer: `adb forward tcp:8080 tcp:8080`
3. Open http://localhost:8080 in Chrome or Firefox, or use that URL in VLC.

For a virtual webcam, add the URL to OBS (Browser or Media Source) and start Virtual Camera.

The app streams only while it is running; keep it in the foreground.

Requires Android 10 (API 29) or newer.

See [BUILD.md](BUILD.md) for the build guide.

The default port is 8080. To change it, enter a new one in the app, tap **Apply port**,
and use that number in `adb forward` and the URL.

Use **Resolution** to pick VGA, HD, Full HD (where supported) or the camera maximum, and
**Stream** to send a portrait or landscape picture. It stays upright however the phone is
held, and is center-cropped if the two differ. Higher resolutions add delay. Reload the viewer after a change.

**Listen address** defaults to `127.0.0.1` (USB with `adb forward`). Choose `0.0.0.0`, a phone
IP or a custom IPv4 address to view over a network. The stream has no password or encryption,
so use network addresses only on networks you trust.
