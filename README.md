# AudioPlayer

Lightweight, thread-safe HTTP/HTTPS audio player for Java (11+) applications that requires fast skipping between tracks. With as little as possible internet usage.

## Features
* **Chunked Streaming & Caching** – Streams audio via HTTP `Range` requests with `200 OK` fallback and background preloading.
* **Playback Controls** – `play`, `pause`, `stop`, `seek` (in seconds), and logarithmic volume control (`0.0` – `1.0`).
* **Status Listeners** – Real-time state updates (`READY`, `PLAYING`, `STALLED`, `PAUSED`, `STOPPED`).
* **Auth & Safety** – Optional Bearer token support, HTTP timeouts, 150 MB size limit, and no HTTPS-to-HTTP downgrade.
* **Resource Management** – `unload(id)` to free cached tracks and `shutdown()` for clean thread termination.

## Use
1) Fetch track into cache with `loadTrack(id, URL)`
2) Play the song with `play(id)`