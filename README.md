# MARC MIRROR — Desktop (Windows)

**MARC MIRROR** is a native Windows desktop application built with **C# / .NET 10 / WPF / MVVM** for receiving and displaying an Android phone's screen (strictly **view-only** — no remote input or control).

> **Status:** Wired TCP framed receiver, binary protocol v1, dashboard UI, navigation, JSON settings persistence, logging, security controls, and unit tests are implemented and verified. Native Media Foundation / FFmpeg hardware video decoding and wireless WebRTC transport are architected behind clean interfaces (`IVideoDecoder`, `IVideoRenderer`, `WebRtcTransport`) ready for the future Android Kotlin companion app.

## Project Structure

```text
MarcMirror.Desktop/
├── App.xaml / App.xaml.cs
├── MainWindow.xaml / MainWindow.xaml.cs
├── Configuration/        # AppSettings schema
├── Models/               # DeviceInfo, VideoSettings, ConnectionInfo, PerformanceStats
├── Protocol/             # Framed binary protocol v1 (16-byte big-endian header)
├── Networking/           # ITransport, TcpTransport (active), WebRtcTransport (planned)
├── Video/                # VideoFrame, DecoderConfiguration, IVideoDecoder, VideoRenderer
├── Services/             # ConnectionManager, DeviceDiscoveryService, SettingsService, LoggingService
├── ViewModels/           # Main, Dashboard, Connection, Performance, Settings (CommunityToolkit.Mvvm)
├── Views/                # Dashboard, Connection, DisplaySettings, Performance, About
└── Resources/
    ├── Icons/
    └── Styles/

MarcMirror.Tests/         # xUnit unit & loopback TCP integration tests
docs/ANDROID_INTEGRATION.md
```

## Prerequisites

- Windows 10 or Windows 11 (x64)
- [.NET 10 SDK](https://dotnet.microsoft.com/download/dotnet/10.0)

## Build, Test, and Run

```powershell
# Restore & build the solution
dotnet build

# Run unit & TCP loopback integration tests
dotnet test

# Launch the desktop application
dotnet run --project MarcMirror.Desktop
```

## Configuration & Logs

- **Settings:** `%LOCALAPPDATA%\MarcMirror\settings.json`
- **Logs:** `%LOCALAPPDATA%\MarcMirror\logs\marcmirror-YYYY-MM-DD.log`

If `settings.json` is missing or corrupted, MARC MIRROR backs up the corrupt file and restores safe defaults automatically.

## Security Features

- View-only mirroring (no mouse, keyboard, touch, or remote command channel).
- Local / private subnet filtering enabled by default.
- Host pairing confirmation banner for incoming Android handshakes.
- Hard payload length validation (`16 MiB` max) and magic/version header verification.
- Single active session enforcement to prevent concurrent hijacking.

## Future Android Integration

See [docs/ANDROID_INTEGRATION.md](docs/ANDROID_INTEGRATION.md) for the full binary protocol specification and Kotlin framing example.
