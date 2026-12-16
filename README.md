# DirectCast

Android-to-Android local-network media transfer. No public server or cloud relay is used.

## Current implementation

- Screen capture through Android MediaProjection.
- Hardware H.264 encoding and decoding through MediaCodec.
- Live H.264 frames sent over MTU-safe UDP datagrams on port 5003. Frames are fragmented, reassembled out of order, and incomplete-frame memory/age are bounded.
- One XOR parity datagram is added for each complete group of eight video fragments. The receiver can reconstruct one missing fragment per group; multiple losses trigger keyframe recovery and bitrate reduction.
- A short bounded frame-reorder window absorbs minor UDP packet/frame reordering and skips missing frames after a small deadline to keep latency bounded.
- TCP control and metadata on port 5001, including receiver-requested keyframes and packet-loss feedback that lowers the encoder bitrate.
- Bounded encoder queue drops stale frames rather than allowing latency to grow without limit.
- Optional system playback capture on Android 10+ (48 kHz stereo PCM). Requires RECORD_AUDIO and source apps that allow playback capture. The receiver drains PCM through a bounded queue on a separate worker so blocking AudioTrack writes do not stall video packet parsing.
- File and video transfer over a separate TCP connection on port 5002. Files are saved to Download/DirectCast and verified with SHA-256 before being published; sender waits for receiver acknowledgement.
- UDP receiver discovery on port 5000; manual IP entry remains available.
- Manual connections and file-transfer client validate private/link-local IPv4 destinations; public IPs and hostnames are rejected.
- Basic encoder bitrate adaptation uses local send pressure and receiver-reported incomplete UDP frames.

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
| 5001 | TCP | Control, stream metadata, optional PCM audio and telemetry |
| 5002 | TCP | Reliable file/video transfer with SHA-256 integrity check and receiver acknowledgement |
| 5003 | UDP | Fragmented H.264 video with one-loss XOR FEC per complete group of eight fragments |

## Important limitations / validation still required

- The custom UDP path avoids TCP head-of-line blocking for video, but it is not WebRTC and does not yet have packet retransmission or standardized congestion control. The small reorder window is not a full adaptive jitter buffer. XOR FEC only recovers one lost datagram in each protected group; receiver loss feedback and IDR recovery handle remaining loss.
- Audio is uncompressed PCM and is best-effort. Some Android apps prohibit playback capture; audio/video synchronization and long-duration drift still need device testing.
- File transfer requires both devices to remain on the same reachable local network. The receiver must be started first.
- Automatic discovery depends on the Wi-Fi/hotspot allowing local broadcast traffic; manual local IP is the fallback.
- Real two-device tests are required for supported codecs, hotspot routing, reconnects, thermal load, sustained throughput, audio capture policies, and measured end-to-end latency.
- Build success and unit tests do not replace device-level verification.

## Build

GitHub Actions builds debug APKs for pull requests and publishes the rolling APK release only from `main`. See [Actions](https://github.com/Daliar26/DirectCast/actions).
