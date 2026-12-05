# ES3C28P bottom-screen streaming (experimental)

This fork adds an in-game menu action to stream the emulated 3DS bottom screen
(320x240) to an ESP32-S3 receiver such as LCDWiki ES3C28P. The receiver can
send normalized FT6336G touch coordinates back to Azahar.

Firmware / receiver project:
`../es3c28p-3ds-bottom`

## Start

1. Build and install this Android fork.
2. Flash the ES3C28P PlatformIO firmware and configure Wi-Fi credentials.
3. Put phone and board on the same LAN (multicast DNS must be permitted).
4. Start a game, open the in-game menu and select **Stream Bottom Screen to Device…**.
5. The board discovers `_azahar._tcp` via mDNS and connects to TCP port 27500.
6. Toggle the menu action again to stop streaming.

If mDNS is blocked by the access point, set `FALLBACK_HOST` in the ESP32 firmware
to the phone's LAN address.

## Wire protocol (single TCP connection)

TCP is a byte stream; every packet is framed explicitly.

### Azahar -> receiver: JPEG frame

| Field | Size | Encoding |
|---|---:|---|
| Magic | 2 bytes | `AA 55` |
| JPEG length | 4 bytes | unsigned, big-endian |
| JPEG payload | length bytes | baseline JPEG, 320x240 |

Frames are generated from an Android `ImageReader` attached to Azahar's secondary
render surface, converted to a bitmap and JPEG-compressed (quality 70). Identical
raw frames are suppressed using CRC32. This is **not** HTTP multipart MJPEG and
not H.264; it is a custom length-prefixed JPEG-over-TCP protocol.

### Receiver -> Azahar: ACK

| Field | Size | Meaning |
|---|---:|---|
| Opcode | 1 byte | `AC` |

Receiver sends one ACK after a frame has been decoded/displayed, or after it
explicitly drains and drops a frame because both decode buffers are occupied.
Sender applies best-effort backpressure (maximum two in-flight frames, 300ms
stale-ACK reset); the receiver never overwrites a buffer currently being decoded.

### Receiver -> Azahar: touch

| Field | Size | Encoding |
|---|---:|---|
| Opcode | 1 byte | `BB` |
| Action | 1 byte | `0=down`, `1=move`, `2=up` |
| X | 4 bytes | IEEE-754 float, big-endian, normalized 0..1 |
| Y | 4 bytes | IEEE-754 float, big-endian, normalized 0..1 |

Coordinates map to bottom-screen pixel range 0..319 and 0..239.

## Implementation

- Android creates a 320x240 RGBA `ImageReader` and passes its Surface to the
  existing secondary-window JNI surface path.
- Android encodes frames to JPEG and serves one TCP client on port 27500.
- ESP32-S3 uses PSRAM double buffers, JPEGDEC, LovyanGFX and SPI to the ILI9341V.
- mDNS service type is `_azahar._tcp.`; service discovery is local-network only.

## Known limitations / security

- Experimental, single-client, no authentication or encryption. Use only a trusted
  LAN; do not expose port 27500 to the Internet.
- Wi-Fi multicast filtering can prevent automatic discovery; configure fallback IP.
- Frame delivery is best-effort. Slow receivers can cause frames to be skipped.
- The ESP32 receiver currently caps JPEG payloads at 128 KiB.
- ImageReader -> CPU bitmap -> JPEG introduces CPU/memory bandwidth and latency;
  measure before claiming a sustained FPS target.
- Streaming is opt-in from the in-game menu and should be stopped before changing
  external display settings.

## Relevant source

- Android sender: `src/android/app/src/main/java/org/citra/citra_emu/display/NetworkStreamer.kt`
- Existing Azahar secondary surface JNI: `src/android/app/src/main/jni/native.cpp`
- ESP32 receiver: `../es3c28p-3ds-bottom/src/main.cpp`

## License note

Azahar is GPLv3+ in the current upstream release. Keep notices and comply with
GPLv3 when distributing this modified emulator. The adjacent ESP32 receiver is a
separate project; verify its own licensing before redistributing or combining code.
