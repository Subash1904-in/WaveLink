using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using WaveLink.Desktop.Audio;

namespace WaveLink.Desktop.Network;

public sealed class WaveProtocolServer : IDisposable
{
    public const int BeaconPort = 49200;
    public const int ControlPort = 49201;
    public const int AudioPort = 49202;

    private readonly WasapiAudioEngine _audioEngine;
    private readonly CancellationTokenSource _cts = new();

    private TcpListener? _tcpListener;
    private UdpClient? _audioUdp;
    private StreamWriter? _clientWriter;
    private readonly SemaphoreSlim _writeLock = new(1, 1);

    private IPEndPoint? _targetAudioEndPoint;
    private string _connectedClientName = string.Empty;
    private bool _streamingEnabled;

    public string PairingPin { get; private set; }
    public string LocalIpAddress { get; }
    public string MachineId { get; } = Environment.MachineName;

    public event Action<string?>? ClientConnectionChanged;
    public event Action<string>? StreamingDirectionChanged;

    public WaveProtocolServer(WasapiAudioEngine audioEngine)
    {
        _audioEngine = audioEngine;
        PairingPin = GeneratePin();
        LocalIpAddress = ResolveLocalIpv4();

        _audioEngine.PacketReady += OnAudioPacketReady;
        _audioEngine.VolumeChanged += OnWindowsVolumeChanged;
    }

    public void Start()
    {
        _audioUdp = new UdpClient(AudioPort);
        _tcpListener = new TcpListener(IPAddress.Any, ControlPort);
        _tcpListener.Start();

        _ = Task.Run(() => BroadcastBeaconLoopAsync(_cts.Token));
        _ = Task.Run(() => ListenUdpAudioLoopAsync(_cts.Token));
        _ = Task.Run(() => AcceptClientsLoopAsync(_cts.Token));
    }

    public string RegeneratePin()
    {
        PairingPin = GeneratePin();
        return PairingPin;
    }

    public string BuildQrPayload()
    {
        var name = Uri.EscapeDataString(Environment.MachineName);
        return $"wavelink://pair?ip={LocalIpAddress}&ctrl={ControlPort}&audio={AudioPort}&pin={PairingPin}&name={name}";
    }

    public string BuildStateJson(string messageType)
    {
        var devices = _audioEngine.GetOutputDevices()
            .Select(d => new { id = d.Id, name = d.Name, isDefault = d.IsDefault })
            .ToArray();

        return JsonSerializer.Serialize(new
        {
            type = messageType,
            hostName = Environment.MachineName,
            os = $"Windows {Environment.OSVersion.Version.Major}",
            sampleRate = WasapiAudioEngine.TargetSampleRate,
            channels = WasapiAudioEngine.TargetChannels,
            bitsPerSample = 16,
            volume = _audioEngine.GetMasterVolume(),
            muted = _audioEngine.GetMuted(),
            activeDeviceId = _audioEngine.ActiveDeviceId,
            devices
        });
    }

    public async Task BroadcastStateAsync()
    {
        if (_clientWriter == null) return;
        var payload = BuildStateJson("STATE");
        await SendLineAsync(payload);
    }

    private async Task BroadcastBeaconLoopAsync(CancellationToken ct)
    {
        using var udp = new UdpClient { EnableBroadcast = true };
        var beaconObj = new
        {
            proto = "wavelink-v1",
            id = MachineId,
            name = Environment.MachineName,
            os = $"Windows {Environment.OSVersion.Version.Major}",
            ctrlPort = ControlPort,
            audioPort = AudioPort
        };
        var bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(beaconObj));
        var broadcastEp = new IPEndPoint(IPAddress.Broadcast, BeaconPort);

        while (!ct.IsCancellationRequested)
        {
            try
            {
                await udp.SendAsync(bytes, bytes.Length, broadcastEp);
            }
            catch
            {
            }
            await Task.Delay(1500, ct);
        }
    }

    private async Task ListenUdpAudioLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _audioUdp != null)
        {
            try
            {
                var result = await _audioUdp.ReceiveAsync(ct);
                var buf = result.Buffer;
                if (buf.Length >= 4 && buf[0] == (byte)'W' && buf[1] == (byte)'L' && buf[2] == (byte)'A' && buf[3] == (byte)'K')
                {
                    _audioEngine.FeedIncomingAudioPacket(buf, buf.Length);
                }
                else
                {
                    var msg = Encoding.UTF8.GetString(buf);
                    if (msg.StartsWith("WL_JOIN", StringComparison.Ordinal))
                    {
                        _targetAudioEndPoint = result.RemoteEndPoint;
                    }
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
            }
        }
    }

    private async Task AcceptClientsLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _tcpListener != null)
        {
            try
            {
                var client = await _tcpListener.AcceptTcpClientAsync(ct);
                client.NoDelay = true;
                _ = Task.Run(() => HandleClientAsync(client, ct), ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
            }
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken ct)
    {
        using (client)
        {
            var remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address ?? IPAddress.Loopback;
            using var stream = client.GetStream();
            using var reader = new StreamReader(stream, Encoding.UTF8);
            var writer = new StreamWriter(stream, new UTF8Encoding(false)) { AutoFlush = true };

            var helloLine = await reader.ReadLineAsync(ct);
            if (string.IsNullOrWhiteSpace(helloLine)) return;

            using var helloDoc = JsonDocument.Parse(helloLine);
            var root = helloDoc.RootElement;
            if (root.GetProperty("type").GetString() != "HELLO") return;

            var pin = root.TryGetProperty("pin", out var pinEl) ? pinEl.GetString() : "";
            if (!string.Equals(pin, PairingPin, StringComparison.Ordinal))
            {
                var err = JsonSerializer.Serialize(new { type = "AUTH_ERROR", message = "Incorrect 6-digit pairing PIN." });
                await writer.WriteLineAsync(err);
                return;
            }

            _connectedClientName = root.TryGetProperty("clientName", out var nameEl)
                ? nameEl.GetString() ?? "Android Device"
                : "Android Device";

            int udpPort = root.TryGetProperty("udpPort", out var portEl) ? portEl.GetInt32() : AudioPort;
            _targetAudioEndPoint = new IPEndPoint(remoteIp, udpPort);
            _clientWriter = writer;

            await SendLineAsync(BuildStateJson("WELCOME"));
            ClientConnectionChanged?.Invoke($"{_connectedClientName} (Wi-Fi)");

            try
            {
                while (!ct.IsCancellationRequested)
                {
                    var line = await reader.ReadLineAsync(ct);
                    if (line == null) break;
                    if (string.IsNullOrWhiteSpace(line)) continue;

                    using var doc = JsonDocument.Parse(line);
                    var msg = doc.RootElement;
                    var type = msg.GetProperty("type").GetString();

                    switch (type)
                    {
                        case "PING":
                            long ts = msg.GetProperty("ts").GetInt64();
                            await SendLineAsync(JsonSerializer.Serialize(new { type = "PONG", ts }));
                            break;

                        case "START_STREAM":
                            if (msg.TryGetProperty("udpPort", out var sp))
                            {
                                _targetAudioEndPoint = new IPEndPoint(remoteIp, sp.GetInt32());
                            }
                            var dir = msg.TryGetProperty("direction", out var dirEl)
                                ? dirEl.GetString() ?? "PC_TO_PHONE"
                                : "PC_TO_PHONE";

                            if (dir == "PHONE_TO_PC")
                            {
                                _streamingEnabled = false;
                                _audioEngine.StartSpeakerPlayback();
                                StreamingDirectionChanged?.Invoke("PHONE_TO_PC");
                            }
                            else
                            {
                                _streamingEnabled = true;
                                _audioEngine.StartCapture();
                                StreamingDirectionChanged?.Invoke("PC_TO_PHONE");
                            }
                            break;

                        case "STOP_STREAM":
                            _streamingEnabled = false;
                            _audioEngine.StopCapture();
                            _audioEngine.StopSpeakerPlayback();
                            StreamingDirectionChanged?.Invoke("STOPPED");
                            break;

                        case "SET_VOLUME":
                            float vol = msg.GetProperty("volume").GetSingle();
                            _audioEngine.SetMasterVolume(vol);
                            break;

                        case "SET_MUTE":
                            bool muted = msg.GetProperty("muted").GetBoolean();
                            _audioEngine.SetMuted(muted);
                            break;

                        case "SET_DEVICE":
                            string devId = msg.GetProperty("deviceId").GetString() ?? "";
                            if (!string.IsNullOrWhiteSpace(devId))
                            {
                                _audioEngine.SelectDevice(devId);
                                await BroadcastStateAsync();
                            }
                            break;
                    }
                }
            }
            catch
            {
            }
            finally
            {
                _streamingEnabled = false;
                _audioEngine.StopCapture();
                _audioEngine.StopSpeakerPlayback();
                _clientWriter = null;
                _targetAudioEndPoint = null;
                StreamingDirectionChanged?.Invoke("STOPPED");
                ClientConnectionChanged?.Invoke(null);
            }
        }
    }

    private void OnAudioPacketReady(byte[] packet, int length)
    {
        var ep = _targetAudioEndPoint;
        if (!_streamingEnabled || ep == null || _audioUdp == null) return;
        try
        {
            _audioUdp.Send(packet, length, ep);
        }
        catch
        {
        }
    }

    private void OnWindowsVolumeChanged(float volume, bool muted)
    {
        _ = BroadcastStateAsync();
    }

    private async Task SendLineAsync(string line)
    {
        var writer = _clientWriter;
        if (writer == null) return;
        await _writeLock.WaitAsync();
        try
        {
            await writer.WriteLineAsync(line);
        }
        catch
        {
        }
        finally
        {
            _writeLock.Release();
        }
    }

    private static string GeneratePin()
    {
        return Random.Shared.Next(100000, 999999).ToString();
    }

    private static string ResolveLocalIpv4()
    {
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                {
                    return ua.Address.ToString();
                }
            }
        }
        return "127.0.0.1";
    }

    public void Dispose()
    {
        _cts.Cancel();
        _audioEngine.PacketReady -= OnAudioPacketReady;
        _audioEngine.VolumeChanged -= OnWindowsVolumeChanged;
        _tcpListener?.Stop();
        _audioUdp?.Dispose();
        _writeLock.Dispose();
        _cts.Dispose();
    }
}
