using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;
using WaveLink.Desktop.Audio;

namespace WaveLink.Desktop.Network;

public sealed class WaveProtocolServer : IDisposable
{
    public const int BeaconPort = 49200;
    public const int ControlPort = 49201;
    public const int AudioPort = 49202;
    public const int AudioTcpPort = 49203;

    private readonly WasapiAudioEngine _audioEngine;
    private readonly CancellationTokenSource _cts = new();

    private TcpListener? _tcpListener;
    private TcpListener? _audioTcpListener;
    private UdpClient? _audioUdp;
    private StreamWriter? _clientWriter;
    private readonly SemaphoreSlim _writeLock = new(1, 1);

    private Channel<byte[]>? _tcpAudioChannel;
    private readonly Channel<byte[]> _udpAudioChannel = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(64)
    {
        FullMode = BoundedChannelFullMode.DropOldest,
        SingleReader = true,
        SingleWriter = false
    });
    private volatile bool _useTcpAudio;
    private IPEndPoint? _targetAudioEndPoint;
    private string _connectedClientName = string.Empty;
    private bool _streamingEnabled;

    public string PairingPin { get; private set; }
    public string LocalIpAddress { get; }
    public string MachineId { get; } = Environment.MachineName;
    public string ActiveAudioTransportLabel => _useTcpAudio ? $"TCP :{AudioTcpPort}" : $"UDP :{AudioPort}";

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
        _audioUdp.Client.SendBufferSize = 256 * 1024;
        _audioUdp.Client.ReceiveBufferSize = 256 * 1024;
        _tcpListener = new TcpListener(IPAddress.Any, ControlPort);
        _tcpListener.Start();

        _audioTcpListener = new TcpListener(IPAddress.Any, AudioTcpPort);
        _audioTcpListener.Start();

        _ = Task.Run(() => BroadcastBeaconLoopAsync(_cts.Token));
        _ = Task.Run(() => ListenUdpAudioLoopAsync(_cts.Token));
        _ = Task.Run(() => UdpAudioSendLoopAsync(_cts.Token));
        _ = Task.Run(() => AcceptClientsLoopAsync(_cts.Token));
        _ = Task.Run(() => AcceptTcpAudioLoopAsync(_cts.Token));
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
            .Select(d => new
            {
                id = d.Id,
                name = d.Name,
                isDefault = d.IsDefault,
                isPhoneEndpoint = d.IsPhoneEndpoint
            })
            .ToArray();

        return JsonSerializer.Serialize(new
        {
            type = messageType,
            hostName = Environment.MachineName,
            os = $"Windows {Environment.OSVersion.Version.Major}",
            audioTcpPort = AudioTcpPort,
            sampleRate = WasapiAudioEngine.TargetSampleRate,
            channels = WasapiAudioEngine.TargetChannels,
            bitsPerSample = 16,
            volume = _audioEngine.GetMasterVolume(),
            muted = _audioEngine.GetMuted(),
            activeDeviceId = _audioEngine.ActiveDeviceId,
            hasVirtualDriver = _audioEngine.HasVirtualDriver,
            virtualDriverName = _audioEngine.VirtualDriverName ?? string.Empty,
            phoneOutputActive = _audioEngine.RouteAudioToPhoneOutput,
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

        while (!ct.IsCancellationRequested)
        {
            var targets = GetBroadcastEndpoints();
            foreach (var ep in targets)
            {
                try
                {
                    await udp.SendAsync(bytes, bytes.Length, ep);
                }
                catch
                {
                }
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
                        var addr = NormalizeIpv4(result.RemoteEndPoint.Address);
                        _targetAudioEndPoint = new IPEndPoint(addr, result.RemoteEndPoint.Port);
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

    private async Task AcceptTcpAudioLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _audioTcpListener != null)
        {
            try
            {
                var client = await _audioTcpListener.AcceptTcpClientAsync(ct);
                client.NoDelay = true;
                _ = Task.Run(() => HandleTcpAudioClientAsync(client, ct), ct);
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

    private async Task HandleTcpAudioClientAsync(TcpClient client, CancellationToken ct)
    {
        Channel<byte[]>? localChannel = null;
        try
        {
            using (client)
            {
                using var stream = client.GetStream();
                using var reader = new StreamReader(stream, Encoding.UTF8, leaveOpen: true);

                var helloLine = await reader.ReadLineAsync(ct);
                if (string.IsNullOrWhiteSpace(helloLine)) return;

                using var doc = JsonDocument.Parse(helloLine);
                var pin = doc.RootElement.TryGetProperty("pin", out var pinEl) ? pinEl.GetString() : "";
                if (!string.Equals(pin, PairingPin, StringComparison.Ordinal))
                {
                    return;
                }

                localChannel = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(64)
                {
                    FullMode = BoundedChannelFullMode.DropOldest,
                    SingleReader = true,
                    SingleWriter = false
                });
                _tcpAudioChannel = localChannel;
                _useTcpAudio = true;

                var lenHeader = new byte[4];
                await foreach (var packet in localChannel.Reader.ReadAllAsync(ct))
                {
                    BinaryPrimitives.WriteInt32BigEndian(lenHeader, packet.Length);
                    await stream.WriteAsync(lenHeader, ct);
                    await stream.WriteAsync(packet, ct);
                }
            }
        }
        catch
        {
        }
        finally
        {
            localChannel?.Writer.TryComplete();
            if (ReferenceEquals(_tcpAudioChannel, localChannel))
            {
                _tcpAudioChannel = null;
                _useTcpAudio = false;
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
            var rawIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address ?? IPAddress.Loopback;
            var remoteIp = NormalizeIpv4(rawIp);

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
            _useTcpAudio = false;
            _clientWriter = writer;

            _audioEngine.SetConnectedWifiPhone(_connectedClientName);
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

                        case "AUDIO_TRANSPORT":
                            var mode = msg.TryGetProperty("mode", out var modeEl) ? modeEl.GetString() : "UDP";
                            _useTcpAudio = string.Equals(mode, "TCP", StringComparison.OrdinalIgnoreCase);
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
                                _audioEngine.RestorePhysicalOutput();
                                _audioEngine.StartSpeakerPlayback();
                                StreamingDirectionChanged?.Invoke("PHONE_TO_PC");
                                await BroadcastStateAsync();
                            }
                            else
                            {
                                _audioEngine.ActivatePhoneOutput();
                                _streamingEnabled = true;
                                _audioEngine.StartCapture();
                                StreamingDirectionChanged?.Invoke("PC_TO_PHONE");
                                await BroadcastStateAsync();
                            }
                            break;

                        case "STOP_STREAM":
                            _streamingEnabled = false;
                            _audioEngine.StopCapture();
                            _audioEngine.StopSpeakerPlayback();
                            _audioEngine.RestorePhysicalOutput();
                            StreamingDirectionChanged?.Invoke("STOPPED");
                            await BroadcastStateAsync();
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
                _useTcpAudio = false;
                _audioEngine.StopCapture();
                _audioEngine.StopSpeakerPlayback();
                _audioEngine.SetConnectedWifiPhone(null);
                _clientWriter = null;
                _targetAudioEndPoint = null;
                StreamingDirectionChanged?.Invoke("STOPPED");
                ClientConnectionChanged?.Invoke(null);
            }
        }
    }

    private void OnAudioPacketReady(byte[] packet, int length)
    {
        if (!_streamingEnabled || length <= 0) return;

        var tcpChan = _tcpAudioChannel;
        if (_useTcpAudio && tcpChan != null)
        {
            var copy = new byte[length];
            Buffer.BlockCopy(packet, 0, copy, 0, length);
            tcpChan.Writer.TryWrite(copy);
            return;
        }

        if (_targetAudioEndPoint == null || _audioUdp == null) return;
        var udpCopy = new byte[length];
        Buffer.BlockCopy(packet, 0, udpCopy, 0, length);
        _udpAudioChannel.Writer.TryWrite(udpCopy);
    }

    private async Task UdpAudioSendLoopAsync(CancellationToken ct)
    {
        try
        {
            await foreach (var packet in _udpAudioChannel.Reader.ReadAllAsync(ct))
            {
                if (!_streamingEnabled || _useTcpAudio) continue;
                var ep = _targetAudioEndPoint;
                var udp = _audioUdp;
                if (ep == null || udp == null) continue;
                try
                {
                    await udp.SendAsync(packet, packet.Length, ep);
                }
                catch
                {
                }
            }
        }
        catch (OperationCanceledException)
        {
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

    private static IPAddress NormalizeIpv4(IPAddress addr)
    {
        return addr.IsIPv4MappedToIPv6 ? addr.MapToIPv4() : addr;
    }

    private static string GeneratePin()
    {
        return Random.Shared.Next(100000, 999999).ToString();
    }

    private static IReadOnlyList<IPEndPoint> GetBroadcastEndpoints()
    {
        var list = new List<IPEndPoint> { new(IPAddress.Broadcast, BeaconPort) };
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var ipBytes = ua.Address.GetAddressBytes();
                    var maskBytes = ua.IPv4Mask?.GetAddressBytes();
                    if (maskBytes == null || maskBytes.Length != 4) continue;
                    var bcast = new byte[4];
                    for (int i = 0; i < 4; i++)
                    {
                        bcast[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                    }
                    list.Add(new IPEndPoint(new IPAddress(bcast), BeaconPort));
                }
            }
        }
        catch
        {
        }
        return list.DistinctBy(e => e.Address.ToString()).ToList();
    }

    private static string ResolveLocalIpv4()
    {
        var candidates = new List<(int Score, string Ip)>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;

            string desc = $"{ni.Name} {ni.Description}".ToLowerInvariant();
            bool isVirtualAdapter = desc.Contains("wsl") || desc.Contains("hyper-v") ||
                                    desc.Contains("vethernet") || desc.Contains("virtualbox") ||
                                    desc.Contains("vmware") || desc.Contains("bluetooth") ||
                                    desc.Contains("tailscale") || desc.Contains("tap-");

            var props = ni.GetIPProperties();
            bool hasGateway = props.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork);

            foreach (var ua in props.UnicastAddresses)
            {
                if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                string ip = ua.Address.ToString();
                if (ip.StartsWith("169.254.", StringComparison.Ordinal)) continue;

                int score = 0;
                if (!isVirtualAdapter) score += 100;
                if (hasGateway) score += 50;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Ethernet) score += 25;
                candidates.Add((score, ip));
            }
        }

        return candidates
            .OrderByDescending(c => c.Score)
            .Select(c => c.Ip)
            .FirstOrDefault() ?? "127.0.0.1";
    }

    public void Dispose()
    {
        _cts.Cancel();
        _audioEngine.PacketReady -= OnAudioPacketReady;
        _audioEngine.VolumeChanged -= OnWindowsVolumeChanged;
        _udpAudioChannel.Writer.TryComplete();
        _tcpAudioChannel?.Writer.TryComplete();
        _tcpListener?.Stop();
        _audioTcpListener?.Stop();
        _audioUdp?.Dispose();
        _writeLock.Dispose();
        _cts.Dispose();
    }
}
