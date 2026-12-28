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

## Formats

**Format** switches between H.264 (default) and MJPEG. The `http://` browser instructions above
apply to MJPEG only. H.264 is a raw stream over TCP, so a browser cannot open it:

    ffplay -f h264 -framerate 60 -fflags nobuffer -flags low_delay -framedrop tcp://localhost:8080

In OBS, add a Media Source, clear **Local File**, set the input to `tcp://localhost:8080` and the
input format to `h264`. Over USB, run `adb forward` first. Over Wi-Fi, use the phone's address.
H.264 frames are limited to 1920 on the long side. If the encoder fails, the app uses MJPEG.

## Screen

The preview fills the screen. Tap the gear at the top right for settings. The overlay at the
bottom shows detected cameras, the stream address and the frame size being sent.

In H.264 mode frames stay on the GPU from camera to encoder. MJPEG still copies each frame to memory.

**Preview** switches the on-screen preview between filling the screen (edges cropped) and showing the
whole camera frame (black bars). It does not change what is streamed.

**Server**, **Listen address** and **Port** show their current values; tap one to change it. **Server** stops or starts the stream without closing the app. **Diagnostics** shows preview details in
the overlay (off by default). **Mirror front preview** shows the front camera like a mirror (off by default); the stream is never mirrored.
