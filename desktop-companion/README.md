# WaveLink Desktop Companion (Windows 10/11)

Native C# .NET 8 WPF companion application using **NAudio WASAPI Loopback** to capture Windows system audio with zero virtual audio drivers and stream 48 kHz 16-bit PCM frames over local Wi-Fi to the WaveLink Android app.

## Requirements
- Windows 10 or Windows 11 (x64)
- [.NET 8 Desktop SDK](https://dotnet.microsoft.com/download/dotnet/8.0)

## Run in Development
```powershell
cd desktop-companion/WaveLink.Desktop
dotnet run
```

## Build Standalone `.exe`
```powershell
cd desktop-companion/WaveLink.Desktop
dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true
```

## Network Ports
- **UDP 49200**: Auto-discovery LAN beacon
- **TCP 49201**: Pairing handshake, RTT latency ping, remote volume & device control
- **UDP 49202**: Low-latency 5 ms PCM audio stream
