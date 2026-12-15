# DirectCast

Android-to-Android local-network media transfer. No public server or cloud relay is used.

## Current implementation

- Screen capture through Android MediaProjection.
- Hardware H.264 encoding and decoding through MediaCodec.
- Direct TCP video stream on port 5001, with bounded frame queue and stale-frame dropping.
- Reverse TCP control message so the receiver can request a fresh keyframe.
- Optional system playback capture on Android 10+ (48 kHz stereo PCM). Requires RECORD_AUDIO and source apps that allow playback capture. The receiver drains PCM through a bounded queue on a separate worker so blocking AudioTrack writes do not stall video packet parsing.
- File and video transfer over a separate TCP connection on port 5002. Files are saved to Download/DirectCast and verified with SHA-256 before being published; sender waits for receiver acknowledgement.
- UDP receiver discovery on port 5000; manual IP entry remains available.
- Manual connections and file-transfer client validate private/link-local IPv4 destinations; public IPs and hostnames are rejected.
- Basic encoder bitrate adaptation based on local send duration and queue/drop pressure.

## How to use

1. Install the APK on both Android phones and connect them to the same Wi-Fi network or a phone hotspot.
2. On the receiving phone, press **Принимать трансляцию и файлы**.
3. On the sending phone, enter or discover the receiver's local IP.
4. For screen streaming, press **Транслировать экран** and approve Android's screen-capture prompt. Grant audio permission if you want eligible app playback audio.
5. For files/videos, press **Передать файл или видео** and choose a document. The receiver saves it under Downloads/DirectCast.

## Network ports

| Port | Protocol | Purpose |
| --- | --- | --- |
| 5000 | UDP | Receiver discovery |
| 5001 | TCP | Live H.264 video, optional PCM audio, telemetry, reverse keyframe control |
| 5002 | TCP | Reliable file/video transfer with SHA-256 integrity check and receiver acknowledgement |

## Important limitations / validation still required

- Current live media uses TCP. TCP head-of-line blocking can add latency on congested or lossy Wi-Fi; this implementation is not yet a measured low-latency WebRTC/UDP transport.
- Audio is uncompressed PCM and is best-effort. Some Android apps prohibit playback capture; audio/video synchronization and long-duration drift still need device testing.
- File transfer requires both devices to remain on the same reachable local network. The receiver must be started first.
- Automatic discovery depends on the Wi-Fi/hotspot allowing local broadcast traffic; manual local IP is the fallback.
- Real two-device tests are required for supported codecs, hotspot routing, reconnects, thermal load, sustained throughput, audio capture policies, and measured end-to-end latency.
- Build success and unit tests do not replace device-level verification.

## Build

GitHub Actions builds debug APKs for pull requests and publishes the rolling APK release only from `main`. See [Actions](https://github.com/Daliar26/DirectCast/actions).
