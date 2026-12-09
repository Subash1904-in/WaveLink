# WaveLink

**Low-latency Windows-to-Android Wi-Fi audio streaming with a monochrome AMOLED studio console and native C# .NET Windows companion.**

WaveLink streams uncompressed 48 kHz 16-bit stereo PCM audio from Windows over your local Wi-Fi network to an Android `AudioTrack` in low-latency mode, with zero virtual audio cables required.

---

## Features

### Android App (Kotlin & Jetpack Compose)
- **Monochrome AMOLED UI:** Pure `#000000` black canvas with white/silver accents, custom geometric typography, and an amplitude-reactive concentric stream orb.
- **Low-Latency Audio Engine:** 48 kHz stereo PCM over UDP with a sequence-ordered jitter ring buffer and Android `PERFORMANCE_MODE_LOW_LATENCY` playback.
- **Live Telemetry:** Real-time estimated end-to-end latency (`ms`), jitter (`ms`), and packet loss (`%`).
- **Dynamic Buffer Presets:** Switch seamlessly between **Ultra (10 ms)**, **Low (20 ms)**, **Balanced (40 ms)**, and **Stable (80 ms)** without dropping the stream.
- **Easy Wi-Fi Pairing:** Auto-discovery over LAN (`UDP` beacon + Android `NsdManager`), instant **CameraX QR code scanning**, or manual IP/PIN entry.
- **Remote Windows Controls:** Bidirectional Windows master volume slider, instant mute toggle, phone output gain trim, and remote Windows playback device switching.
- **Background Streaming:** Persistent `mediaPlayback` foreground service with low-latency Wi-Fi lock and notification controls.

### Windows Companion App (`WaveLink.Desktop` — C# .NET 8 WPF)
- **Native WASAPI Loopback:** Powered by `NAudio` to capture Windows playback audio directly with no third-party virtual audio drivers.
- **QR & 6-Digit PIN Pairing:** Generates a high-contrast pairing QR code and rotatable 6-digit PIN on launch.
- **Live Sync:** Mirrors Windows master volume, mute state, and active output endpoint changes in real time.

---

## Quick Start

### 1. Get or Build `WaveLink.Desktop.exe` (Windows 10/11)

**Option A — Download via GitHub Actions (No SDK needed locally):**
1. Push this repository to GitHub.
2. Open the **Actions** tab and run **Build Windows Companion EXE** (or push changes under `desktop-companion/`).
3. Download the `WaveLink-Desktop-Windows-x64` artifact containing `WaveLink.Desktop.exe`.

**Option B — Build on Windows directly:**
1. Install the [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0).
2. Double-click `desktop-companion/build-exe.bat` (or run the command below):
   ```powershell
   cd desktop-companion/WaveLink.Desktop
   dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o ../dist
