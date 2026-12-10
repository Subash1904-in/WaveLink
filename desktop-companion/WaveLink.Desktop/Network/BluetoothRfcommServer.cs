using System.Buffers.Binary;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;
using WaveLink.Desktop.Audio;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Networking.Sockets;

namespace WaveLink.Desktop.Network;

public sealed class BluetoothRfcommServer : IDisposable
{
    public static readonly Guid ServiceUuid = Guid.Parse("7e6b2a10-4c9d-4e8a-9c31-8b5e2140a1b2");
    private const byte FrameControl = 0x01;
    private const byte FrameAudio = 0x02;

    private readonly WasapiAudioEngine _audioEngine;
    private readonly Func<string> _getPin;
    private readonly Func<string, string> _buildStateJson;

    private RfcommServiceProvider? _provider;
    private StreamSocketListener? _listener;
    private StreamSocket? _activeSocket;
    private Stream? _writeStream;
    private Channel<byte[]>? _btAudioChannel;
    private CancellationTokenSource? _btSendCts;
    private readonly SemaphoreSlim _writeLock = new(1, 1);

    private bool _pcToPhoneStreaming;

    public bool IsAdvertising { get; private set; }

    public event Action<string?>? ClientConnectionChanged;
    public event Action<string>? StreamingDirectionChanged;

    public BluetoothRfcommServer(
        WasapiAudioEngine audioEngine,
        Func<string> getPin,
        Func<string, string> buildStateJson)
    {
        _audioEngine = audioEngine;
        _getPin = getPin;
        _buildStateJson = buildStateJson;

        _audioEngine.PacketReady += OnAudioPacketReady;
        _audioEngine.VolumeChanged += OnWindowsVolumeChanged;
    }

    public async Task<bool> StartAsync()
    {
        try
        {
            _provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(ServiceUuid));
            _listener = new StreamSocketListener();
            _listener.ConnectionReceived += OnConnectionReceived;
            await _listener.BindServiceNameAsync(_provider.ServiceId.AsString());
            _provider.StartAdvertising(_listener, true);
            IsAdvertising = true;
            return true;
        }
        catch
        {
            IsAdvertising = false;
            return false;
        }
    }

    public async Task BroadcastStateAsync()
    {
        if (_writeStream == null) return;
        await SendFrameAsync(FrameControl, Encoding.UTF8.GetBytes(_buildStateJson("STATE")));
    }

    private async void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        var socket = args.Socket;
        _btSendCts?.Cancel();
        _activeSocket?.Dispose();
        _activeSocket = socket;

        var readStream = socket.InputStream.AsStreamForRead();
        _writeStream = socket.OutputStream.AsStreamForWrite();

        string clientName = socket.Information.RemoteHostName?.DisplayName ?? "Bluetooth Phone";

        try
        {
            var first = await ReadFrameAsync(readStream);
            if (first == null || first.Value.Type != FrameControl)
            {
                socket.Dispose();
                return;
            }

            using var helloDoc = JsonDocument.Parse(first.Value.Payload);
            var root = helloDoc.RootElement;
            if (root.GetProperty("type").GetString() != "HELLO") return;

            var pin = root.TryGetProperty("pin", out var pinEl) ? pinEl.GetString() : "";
            if (!string.Equals(pin, _getPin(), StringComparison.Ordinal))
            {
                var err = JsonSerializer.Serialize(new { type = "AUTH_ERROR", message = "Incorrect 6-digit pairing PIN." });
                await SendFrameAsync(FrameControl, Encoding.UTF8.GetBytes(err));
                socket.Dispose();
                return;
            }

            if (root.TryGetProperty("clientName", out var nameEl))
            {
                clientName = nameEl.GetString() ?? clientName;
            }

            var btChannel = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(48)
            {
                FullMode = BoundedChannelFullMode.DropOldest,
                SingleReader = true,
                SingleWriter = false
            });
            var sendCts = new CancellationTokenSource();
            _btAudioChannel = btChannel;
            _btSendCts = sendCts;
            _ = Task.Run(() => AudioSendLoopAsync(btChannel, sendCts.Token));

            await SendFrameAsync(FrameControl, Encoding.UTF8.GetBytes(_buildStateJson("WELCOME")));
            ClientConnectionChanged?.Invoke($"{clientName} (BT)");

            while (true)
            {
                var frame = await ReadFrameAsync(readStream);
                if (frame == null) break;

                if (frame.Value.Type == FrameAudio)
                {
                    _audioEngine.FeedIncomingAudioPacket(frame.Value.Payload, frame.Value.Payload.Length);
                    continue;
                }

                if (frame.Value.Type != FrameControl) continue;

                using var doc = JsonDocument.Parse(frame.Value.Payload);
                var msg = doc.RootElement;
                var type = msg.GetProperty("type").GetString();

                switch (type)
                {
                    case "PING":
                        long ts = msg.GetProperty("ts").GetInt64();
                        var pong = JsonSerializer.Serialize(new { type = "PONG", ts });
                        await SendFrameAsync(FrameControl, Encoding.UTF8.GetBytes(pong));
                        break;

                    case "START_STREAM":
                        var dir = msg.TryGetProperty("direction", out var dirEl)
                            ? dirEl.GetString() ?? "PC_TO_PHONE"
                            : "PC_TO_PHONE";

                        if (dir == "PHONE_TO_PC")
                        {
                            _pcToPhoneStreaming = false;
                            _audioEngine.StartSpeakerPlayback();
                            StreamingDirectionChanged?.Invoke("PHONE_TO_PC");
                        }
                        else
                        {
                            _pcToPhoneStreaming = true;
                            _audioEngine.StartCapture();
                            StreamingDirectionChanged?.Invoke("PC_TO_PHONE");
                        }
                        break;

                    case "STOP_STREAM":
                        _pcToPhoneStreaming = false;
                        _audioEngine.StopCapture();
                        _audioEngine.StopSpeakerPlayback();
                        StreamingDirectionChanged?.Invoke("STOPPED");
                        break;

                    case "SET_VOLUME":
                        _audioEngine.SetMasterVolume(msg.GetProperty("volume").GetSingle());
                        break;

                    case "SET_MUTE":
                        _audioEngine.SetMuted(msg.GetProperty("muted").GetBoolean());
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
            _pcToPhoneStreaming = false;
            _btSendCts?.Cancel();
            _btAudioChannel?.Writer.TryComplete();
            _btAudioChannel = null;
            _audioEngine.StopCapture();
            _audioEngine.StopSpeakerPlayback();
            _writeStream = null;
            _activeSocket?.Dispose();
            _activeSocket = null;
            StreamingDirectionChanged?.Invoke("STOPPED");
            ClientConnectionChanged?.Invoke(null);
        }
    }

    private async Task AudioSendLoopAsync(Channel<byte[]> channel, CancellationToken ct)
    {
        try
        {
            await foreach (var packet in channel.Reader.ReadAllAsync(ct))
            {
                if (_pcToPhoneStreaming && _writeStream != null)
                {
                    await SendFrameAsync(FrameAudio, packet);
                }
            }
        }
        catch
        {
        }
    }

    private void OnAudioPacketReady(byte[] packet, int length)
    {
        var chan = _btAudioChannel;
        if (!_pcToPhoneStreaming || _writeStream == null || chan == null) return;
        var copy = new byte[length];
        Buffer.BlockCopy(packet, 0, copy, 0, length);
        chan.Writer.TryWrite(copy);
    }

    private void OnWindowsVolumeChanged(float volume, bool muted)
    {
        _ = BroadcastStateAsync();
    }

    private async Task SendFrameAsync(byte frameType, byte[] payload)
    {
        var stream = _writeStream;
        if (stream == null) return;

        await _writeLock.WaitAsync();
        try
        {
            var header = new byte[5];
            header[0] = frameType;
            BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(1, 4), payload.Length);
            await stream.WriteAsync(header, 0, 5);
            await stream.WriteAsync(payload, 0, payload.Length);
            await stream.FlushAsync();
        }
        catch
        {
        }
        finally
        {
            _writeLock.Release();
        }
    }

    private static async Task<(byte Type, byte[] Payload)?> ReadFrameAsync(Stream stream)
    {
        var header = new byte[5];
        if (!await ReadExactAsync(stream, header, 5)) return null;
        byte frameType = header[0];
        int len = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(1, 4));
        if (len <= 0 || len > 65536) return null;

        var payload = new byte[len];
        if (!await ReadExactAsync(stream, payload, len)) return null;
        return (frameType, payload);
    }

    private static async Task<bool> ReadExactAsync(Stream stream, byte[] buffer, int count)
    {
        int offset = 0;
        while (offset < count)
        {
            int read = await stream.ReadAsync(buffer, offset, count - offset);
            if (read <= 0) return false;
            offset += read;
        }
        return true;
    }

    public void Dispose()
    {
        _audioEngine.PacketReady -= OnAudioPacketReady;
        _audioEngine.VolumeChanged -= OnWindowsVolumeChanged;
        try { _provider?.StopAdvertising(); } catch { }
        _listener?.Dispose();
        _activeSocket?.Dispose();
        _writeLock.Dispose();
    }
}
