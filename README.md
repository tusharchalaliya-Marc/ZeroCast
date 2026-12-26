# ZeroCast — Desktop (Windows)

**ZeroCast** is a native Windows desktop application built with **C# / .NET 10 / WPF / MVVM** for receiving and displaying an Android phone's screen and live audio (strictly **view-only** — no remote input or control).

> **Status:** Wired (USB Tethering, no USB debugging needed) and Wireless (Wi-Fi) mirroring, zero-IP automatic UDP discovery, framed binary protocol v1, low-latency FFmpeg H.264/H.265 decoding, NAudio live PCM audio playback, standalone capture-safe mirror window, Liquid Glass macOS-inspired UI, JSON settings persistence, and unit tests are implemented and verified.

## Project Structure

```text
MarcMirror.Desktop/
├── App.xaml / App.xaml.cs
├── MainWindow.xaml / MainWindow.xaml.cs
├── Audio/                # NAudio low-latency live PCM audio player
├── Configuration/        # AppSettings schema
├── Models/               # DeviceInfo, VideoSettings, ConnectionInfo, PerformanceStats
├── Protocol/             # Framed binary protocol v1 (16-byte big-endian header)
├── Networking/           # ITransport, TcpTransport (active), WebRtcTransport (planned)
├── Video/                # VideoFrame, DecoderConfiguration, IVideoDecoder, FFmpeg VideoDecoder, VideoRenderer
├── Services/             # ConnectionManager, DeviceDiscoveryService, SettingsService, LoggingService, GlassBackdropHelper
├── ViewModels/           # Main, Dashboard, Connection, Performance, Settings
├── Views/                # Dashboard, Connection, DisplaySettings, Performance, About, MirrorWindow
└── Resources/
    ├── Icons/            # ZeroCast logo & app icon
    └── Styles/           # Liquid Glass styles & typography

MarcMirror.Tests/         # xUnit unit & loopback TCP integration tests
docs/ANDROID_INTEGRATION.md
```

## Prerequisites

- Windows 10 or Windows 11 (x64)
- [.NET 10 SDK](https://dotnet.microsoft.com/download/dotnet/10.0)
- [FFmpeg](https://ffmpeg.org/) (`winget install Gyan.FFmpeg.Essentials`)

## Build, Test, and Run

```powershell
# Restore & build the solution
dotnet build

# Run unit & TCP loopback integration tests
dotnet test

# Launch ZeroCast
dotnet run --project MarcMirror.Desktop
```

## Configuration & Logs

- **Settings:** `%LOCALAPPDATA%\ZeroCast\settings.json`
- **Logs:** `%LOCALAPPDATA%\ZeroCast\logs\zerocast-YYYY-MM-DD.log`

If `settings.json` is missing or corrupted, ZeroCast backs up the corrupt file and restores safe defaults automatically.

## Security Features

- View-only mirroring (no mouse, keyboard, touch, or remote command channel).
- Local / private subnet filtering enabled by default.
- Host pairing confirmation for incoming Android devices.
- Hard payload length validation (`16 MiB` max) and magic/version header verification.
- Single active session enforcement to prevent concurrent hijacking.

## Android Integration

See [docs/ANDROID_INTEGRATION.md](docs/ANDROID_INTEGRATION.md) for the full binary protocol specification and Kotlin framing example.
