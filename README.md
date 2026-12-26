# AirCast TV

Ultra-lightweight, low-memory, low-power Android TV AirPlay receiver for Apple devices (Mac, iPhone, iPad) with zero app installation required on Apple devices.

## Features

- **Zero-install Apple Mirroring & Video Casting**: Supports native macOS / iOS / iPadOS Screen Mirroring (H.264 / H.265 + AAC-ELD / AAC-LC / LPCM) and AirPlay HLS/MP4 web video casting (`POST /play`).
- **Low Memory & Power**: Pure Java Android Framework UI (no Kotlin/AndroidX/Compose/FFmpeg overhead), `#000000` standby screen, lazy hardware `AMediaCodec` + `AudioTrack` allocation, and full server/mDNS/multicast-lock teardown on background (`onStop`).
- **Android TV / Sony Bravia Ready**: Supports `armeabi-v7a`, `arm64-v8a`, and `x86_64`, Leanback TV banner, and D-pad remote control:
  - **OK / Enter** while idle: rename receiver
  - **OK / Enter** while mirroring: cycle display aspect mode (`智能满屏` / `完整画面` / `铺满全屏`)
  - **Back**: disconnect active session or exit

## CastV2 compatibility

AirCast TV advertises a video route marked `(仅视频)` for media senders that accept a self-signed receiver. Pixel's system Cast feature requires a trusted Google Cast device. Discovery and a successful TLS handshake alone do not provide screen mirroring.

With AirCast TV open, run `python3 tests/cast_handshake.py <TV_IP> [PORT]` (requires OpenSSL) to check the TLS lifetime, DeviceAuth response fields, and heartbeat. This test does not verify Google device certification or screen streaming.

## Build

```bash
./gradlew assembleRelease
```

## Install via ADB

```bash
adb connect <TV_IP>:5555
adb -s <TV_IP>:5555 install -r app/build/outputs/apk/release/app-release.apk
```
