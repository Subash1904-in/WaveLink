using System.Buffers.Binary;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace WaveLink.Desktop.Audio;

public sealed record AudioEndpointInfo(string Id, string Name, bool IsDefault, bool IsPhoneEndpoint = false);

public sealed class WasapiAudioEngine : IDisposable
{
    public const string PhoneWifiEndpointId = "wavelink://phone-wifi";
    public const int TargetSampleRate = 48000;
    public const int TargetChannels = 2;
    public const int FrameSamplesPerPacket = 240; // 5 ms @ 48 kHz
    public const int PcmBytesPerPacket = FrameSamplesPerPacket * TargetChannels * 2; // 960 bytes
    public const int HeaderBytes = 20;

    private readonly MMDeviceEnumerator _enumerator = new();
    private MMDevice? _activeDevice;
    private WasapiLoopbackCapture? _capture;
    private WasapiOut? _speakerOut;
    private BufferedWaveProvider? _playbackBuffer;
    private System.Threading.Timer? _keepaliveTimer;
    private readonly object _captureLock = new();
    private readonly object _emitLock = new();

    private readonly byte[] _pcmAccumulator = new byte[PcmBytesPerPacket * 8];
    private readonly byte[] _silencePcm = new byte[PcmBytesPerPacket];
    private int _accumOffset;
    private uint _sequenceNumber;
    private long _lastPacketTickMs;
    private long _packetsEmitted;

    private string? _savedPhysicalDeviceId;
    private string _captureEndpointId = string.Empty;

    public string ActiveDeviceId => RouteAudioToPhoneOutput ? PhoneWifiEndpointId : _captureEndpointId;
    public string? ConnectedWifiPhoneName { get; private set; }
    public bool RouteAudioToPhoneOutput { get; private set; }
    public string? VirtualDriverDeviceId { get; private set; }
    public string? VirtualDriverName { get; private set; }
    public bool HasVirtualDriver => !string.IsNullOrWhiteSpace(VirtualDriverDeviceId);
    public bool SilencePcSpeakersWhenStreaming { get; set; } = true;
    public long PacketsEmitted => Interlocked.Read(ref _packetsEmitted);

    public event Action<byte[], int>? PacketReady;
    public event Action<float, bool>? VolumeChanged;
    public event Action? DevicesChanged;

    public WasapiAudioEngine()
    {
        RefreshVirtualDriver();
        var defaultDevice = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        if (AudioDeviceSwitcher.IsVirtualDeviceName(defaultDevice.FriendlyName))
        {
            var firstPhysical = FindFirstPhysicalDevice();
            _savedPhysicalDeviceId = firstPhysical?.ID ?? defaultDevice.ID;
        }
        else
        {
            _savedPhysicalDeviceId = defaultDevice.ID;
        }
        SelectPhysicalDeviceLocked(defaultDevice.ID, setSystemDefault: false);
    }

    public void RefreshVirtualDriver()
    {
        var virt = AudioDeviceSwitcher.FindVirtualAudioDevice(_enumerator);
        VirtualDriverDeviceId = virt?.Id;
        VirtualDriverName = virt?.Name;
    }

    public IReadOnlyList<AudioEndpointInfo> GetOutputDevices()
    {
        string defaultId = string.Empty;
        try
        {
            defaultId = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia).ID;
        }
        catch
        {
        }

        var collection = _enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
        var list = new List<AudioEndpointInfo>(collection.Count + 1);

        if (!string.IsNullOrWhiteSpace(ConnectedWifiPhoneName))
        {
            list.Add(new AudioEndpointInfo(
                PhoneWifiEndpointId,
                $"Phone: {ConnectedWifiPhoneName} (WaveLink Wi-Fi)",
                RouteAudioToPhoneOutput,
                IsPhoneEndpoint: true
            ));
        }

        foreach (var dev in collection)
        {
            list.Add(new AudioEndpointInfo(
                dev.ID,
                dev.FriendlyName,
                !RouteAudioToPhoneOutput && dev.ID == defaultId,
                IsPhoneEndpoint: false
            ));
        }
        return list;
    }

    public void SetConnectedWifiPhone(string? phoneName)
    {
        lock (_captureLock)
        {
            ConnectedWifiPhoneName = string.IsNullOrWhiteSpace(phoneName) ? null : phoneName.Trim();
            if (ConnectedWifiPhoneName == null && RouteAudioToPhoneOutput)
            {
                RestorePhysicalOutputLocked(targetDeviceId: null);
            }
        }
        DevicesChanged?.Invoke();
    }

    public void ActivatePhoneOutput()
    {
        lock (_captureLock)
        {
            RefreshVirtualDriver();

            if (!RouteAudioToPhoneOutput &&
                !string.IsNullOrWhiteSpace(_captureEndpointId) &&
                _captureEndpointId != VirtualDriverDeviceId)
            {
                _savedPhysicalDeviceId = _captureEndpointId;
            }

            RouteAudioToPhoneOutput = true;

            if (SilencePcSpeakersWhenStreaming && !string.IsNullOrWhiteSpace(VirtualDriverDeviceId))
            {
                AudioDeviceSwitcher.TrySetDefaultDevice(VirtualDriverDeviceId);
                if (_captureEndpointId != VirtualDriverDeviceId)
                {
                    SelectPhysicalDeviceLocked(VirtualDriverDeviceId, setSystemDefault: false);
                }
            }
        }
        DevicesChanged?.Invoke();
    }

    public void RestorePhysicalOutput(string? targetDeviceId = null)
    {
        lock (_captureLock)
        {
            RestorePhysicalOutputLocked(targetDeviceId);
        }
        DevicesChanged?.Invoke();
    }

    private void RestorePhysicalOutputLocked(string? targetDeviceId)
    {
        RouteAudioToPhoneOutput = false;
        string? restoreId = !string.IsNullOrWhiteSpace(targetDeviceId)
            ? targetDeviceId
            : _savedPhysicalDeviceId;

        if (string.IsNullOrWhiteSpace(restoreId) || restoreId == VirtualDriverDeviceId)
        {
            restoreId = FindFirstPhysicalDevice()?.ID;
        }

        if (!string.IsNullOrWhiteSpace(restoreId))
        {
            AudioDeviceSwitcher.TrySetDefaultDevice(restoreId);
            SelectPhysicalDeviceLocked(restoreId, setSystemDefault: false);
            _savedPhysicalDeviceId = restoreId;
        }
    }

    public float GetMasterVolume()
    {
        lock (_captureLock)
        {
            return _activeDevice?.AudioEndpointVolume.MasterVolumeLevelScalar ?? 0.75f;
        }
    }

    public bool GetMuted()
    {
        lock (_captureLock)
        {
            return _activeDevice?.AudioEndpointVolume.Mute ?? false;
        }
    }

    public void SetMasterVolume(float volume)
    {
        lock (_captureLock)
        {
            if (_activeDevice != null)
            {
                _activeDevice.AudioEndpointVolume.MasterVolumeLevelScalar = Math.Clamp(volume, 0f, 1f);
            }
        }
    }

    public void SetMuted(bool muted)
    {
        lock (_captureLock)
        {
            if (_activeDevice != null)
            {
                _activeDevice.AudioEndpointVolume.Mute = muted;
            }
        }
    }

    public void SelectDevice(string deviceId)
    {
        if (deviceId == PhoneWifiEndpointId)
        {
            ActivatePhoneOutput();
            return;
        }

        lock (_captureLock)
        {
            RouteAudioToPhoneOutput = false;
            _savedPhysicalDeviceId = deviceId;
            SelectPhysicalDeviceLocked(deviceId, setSystemDefault: true);
        }
        DevicesChanged?.Invoke();
    }

    private void SelectPhysicalDeviceLocked(string deviceId, bool setSystemDefault)
    {
        var wasCapturing = _capture != null;
        var wasPlaying = _speakerOut != null;
        StopCaptureLocked();
        StopSpeakerPlaybackLocked();
        UnhookVolumeLocked();

        if (setSystemDefault)
        {
            AudioDeviceSwitcher.TrySetDefaultDevice(deviceId);
        }

        _activeDevice = _enumerator.GetDevice(deviceId);
        _captureEndpointId = _activeDevice.ID;
        _activeDevice.AudioEndpointVolume.OnVolumeNotification += OnEndpointVolumeNotification;

        if (wasCapturing)
        {
            StartCaptureLocked();
        }
        if (wasPlaying)
        {
            StartSpeakerPlaybackLocked();
        }
    }

    private MMDevice? FindFirstPhysicalDevice()
    {
        try
        {
            var collection = _enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (var dev in collection)
            {
                if (!AudioDeviceSwitcher.IsVirtualDeviceName(dev.FriendlyName))
                {
                    return dev;
                }
            }
        }
        catch
        {
        }
        return null;
    }

    public void StartCapture()
    {
        lock (_captureLock)
        {
            StopSpeakerPlaybackLocked();
            StartCaptureLocked();
        }
    }

    public void StopCapture()
    {
        lock (_captureLock)
        {
            StopCaptureLocked();
        }
    }

    public void StartSpeakerPlayback()
    {
        lock (_captureLock)
        {
            StopCaptureLocked();
            StartSpeakerPlaybackLocked();
        }
    }

    public void StopSpeakerPlayback()
    {
        lock (_captureLock)
        {
            StopSpeakerPlaybackLocked();
        }
    }

    public void FeedIncomingAudioPacket(byte[] packet, int length)
    {
        if (length <= HeaderBytes) return;
        if (packet[0] != (byte)'W' || packet[1] != (byte)'L' || packet[2] != (byte)'A' || packet[3] != (byte)'K')
        {
            return;
        }
        bool isSilence = (packet[19] & 0x01) != 0;
        if (isSilence) return;

        var buf = _playbackBuffer;
        if (buf == null) return;
        buf.AddSamples(packet, HeaderBytes, length - HeaderBytes);
    }

    private void StartCaptureLocked()
    {
        if (_capture != null || _activeDevice == null) return;
        lock (_emitLock)
        {
            _accumOffset = 0;
            Interlocked.Exchange(ref _packetsEmitted, 0);
            Volatile.Write(ref _lastPacketTickMs, Environment.TickCount64);
        }

        _capture = new WasapiLoopbackCapture(_activeDevice);
        _capture.DataAvailable += OnDataAvailable;
        _capture.StartRecording();

        _keepaliveTimer?.Dispose();
        _keepaliveTimer = new System.Threading.Timer(_ =>
        {
            if (_capture == null) return;
            long last = Volatile.Read(ref _lastPacketTickMs);
            if (Environment.TickCount64 - last >= 40)
            {
                lock (_emitLock)
                {
                    if (_capture != null && Environment.TickCount64 - Volatile.Read(ref _lastPacketTickMs) >= 40)
                    {
                        EmitPacketLocked(_silencePcm, PcmBytesPerPacket, isSilence: true);
                    }
                }
            }
        }, null, 45, 45);
    }

    private void StopCaptureLocked()
    {
        _keepaliveTimer?.Dispose();
        _keepaliveTimer = null;

        if (_capture == null) return;
        try
        {
            _capture.DataAvailable -= OnDataAvailable;
            _capture.StopRecording();
            _capture.Dispose();
        }
        catch
        {
        }
        finally
        {
            _capture = null;
        }
    }

    private void StartSpeakerPlaybackLocked()
    {
        if (_speakerOut != null || _activeDevice == null) return;
        var waveFormat = new WaveFormat(TargetSampleRate, 16, TargetChannels);
        _playbackBuffer = new BufferedWaveProvider(waveFormat)
        {
            BufferDuration = TimeSpan.FromMilliseconds(240),
            DiscardOnBufferOverflow = true
        };
        _speakerOut = new WasapiOut(_activeDevice, AudioClientShareMode.Shared, false, 25);
        _speakerOut.Init(_playbackBuffer);
        _speakerOut.Play();
    }

    private void StopSpeakerPlaybackLocked()
    {
        if (_speakerOut == null) return;
        try
        {
            _speakerOut.Stop();
            _speakerOut.Dispose();
        }
        catch
        {
        }
        finally
        {
            _speakerOut = null;
            _playbackBuffer = null;
        }
    }

    private void UnhookVolumeLocked()
    {
        if (_activeDevice == null) return;
        try
        {
            _activeDevice.AudioEndpointVolume.OnVolumeNotification -= OnEndpointVolumeNotification;
        }
        catch
        {
        }
    }

    private void OnEndpointVolumeNotification(AudioVolumeNotificationData data)
    {
        VolumeChanged?.Invoke(data.MasterVolume, data.Muted);
    }

    private void OnDataAvailable(object? sender, WaveInEventArgs e)
    {
        if (e.BytesRecorded <= 0 || _capture == null) return;

        var wf = _capture.WaveFormat;
        var pcm16 = ConvertToTargetPcm16(e.Buffer, e.BytesRecorded, wf);
        if (pcm16.Length == 0) return;

        lock (_emitLock)
        {
            int srcOffset = 0;
            while (srcOffset < pcm16.Length)
            {
                int toCopy = Math.Min(pcm16.Length - srcOffset, PcmBytesPerPacket - _accumOffset);
                Buffer.BlockCopy(pcm16, srcOffset, _pcmAccumulator, _accumOffset, toCopy);
                _accumOffset += toCopy;
                srcOffset += toCopy;

                if (_accumOffset >= PcmBytesPerPacket)
                {
                    EmitPacketLocked(_pcmAccumulator, PcmBytesPerPacket, isSilence: false);
                    _accumOffset = 0;
                }
            }
        }
    }

    private void EmitPacketLocked(byte[] pcmData, int pcmLength, bool isSilence)
    {
        var packet = new byte[HeaderBytes + pcmLength];
        packet[0] = (byte)'W';
        packet[1] = (byte)'L';
        packet[2] = (byte)'A';
        packet[3] = (byte)'K';

        BinaryPrimitives.WriteUInt32BigEndian(packet.AsSpan(4, 4), ++_sequenceNumber);
        long timestampUs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L;
        BinaryPrimitives.WriteInt64BigEndian(packet.AsSpan(8, 8), timestampUs);
        BinaryPrimitives.WriteUInt16BigEndian(packet.AsSpan(16, 2), (ushort)(TargetSampleRate / 100));
        packet[18] = TargetChannels;
        packet[19] = isSilence ? (byte)1 : (byte)0;

        Buffer.BlockCopy(pcmData, 0, packet, HeaderBytes, pcmLength);
        Volatile.Write(ref _lastPacketTickMs, Environment.TickCount64);
        Interlocked.Increment(ref _packetsEmitted);
        PacketReady?.Invoke(packet, packet.Length);
    }

    private static byte[] ConvertToTargetPcm16(byte[] buffer, int bytesRecorded, WaveFormat wf)
    {
        int srcChannels = Math.Max(1, wf.Channels);
        var ieeeFloatGuid = new Guid("00000003-0000-0010-8000-00aa00389b71");
        bool isFloat = wf.Encoding == WaveFormatEncoding.IeeeFloat ||
                       (wf is WaveFormatExtensible ext && ext.SubFormat == ieeeFloatGuid);

        int bytesPerSample = wf.BitsPerSample / 8;
        int frameBytes = bytesPerSample * srcChannels;
        if (frameBytes <= 0) return Array.Empty<byte>();

        int srcFrames = bytesRecorded / frameBytes;
        if (srcFrames == 0) return Array.Empty<byte>();

        var stereo = new float[srcFrames * 2];
        for (int f = 0; f < srcFrames; f++)
        {
            int baseIdx = f * frameBytes;
            float left = ReadSampleNormalized(buffer, baseIdx, bytesPerSample, isFloat);
            float right = srcChannels > 1
                ? ReadSampleNormalized(buffer, baseIdx + bytesPerSample, bytesPerSample, isFloat)
                : left;

            if (srcChannels >= 6)
            {
                float center = ReadSampleNormalized(buffer, baseIdx + 2 * bytesPerSample, bytesPerSample, isFloat);
                float sl = ReadSampleNormalized(buffer, baseIdx + 4 * bytesPerSample, bytesPerSample, isFloat);
                float sr = ReadSampleNormalized(buffer, baseIdx + 5 * bytesPerSample, bytesPerSample, isFloat);
                left = Math.Clamp(left + 0.707f * center + 0.5f * sl, -1f, 1f);
                right = Math.Clamp(right + 0.707f * center + 0.5f * sr, -1f, 1f);
            }

            stereo[f * 2] = left;
            stereo[f * 2 + 1] = right;
        }

        float[] resampled;
        int outFrames;
        if (wf.SampleRate == TargetSampleRate)
        {
            resampled = stereo;
            outFrames = srcFrames;
        }
        else
        {
            double ratio = (double)TargetSampleRate / wf.SampleRate;
            outFrames = Math.Max(1, (int)Math.Round(srcFrames * ratio));
            resampled = new float[outFrames * 2];
            for (int i = 0; i < outFrames; i++)
            {
                double srcPos = i / ratio;
                int i0 = Math.Min((int)srcPos, srcFrames - 1);
                int i1 = Math.Min(i0 + 1, srcFrames - 1);
                float frac = (float)(srcPos - i0);
                resampled[i * 2] = stereo[i0 * 2] + (stereo[i1 * 2] - stereo[i0 * 2]) * frac;
                resampled[i * 2 + 1] = stereo[i0 * 2 + 1] + (stereo[i1 * 2 + 1] - stereo[i0 * 2 + 1]) * frac;
            }
        }

        var output = new byte[outFrames * 4];
        for (int i = 0; i < outFrames * 2; i++)
        {
            int pcm = (int)Math.Round(Math.Clamp(resampled[i], -1f, 1f) * 32767f);
            short s = (short)Math.Clamp(pcm, short.MinValue, short.MaxValue);
            output[i * 2] = (byte)(s & 0xFF);
            output[i * 2 + 1] = (byte)((s >> 8) & 0xFF);
        }
        return output;
    }

    private static float ReadSampleNormalized(byte[] buf, int offset, int bytesPerSample, bool isFloat)
    {
        if (offset + bytesPerSample > buf.Length) return 0f;
        if (isFloat && bytesPerSample == 4)
        {
            return BitConverter.ToSingle(buf, offset);
        }
        if (bytesPerSample == 2)
        {
            return BitConverter.ToInt16(buf, offset) / 32768f;
        }
        if (bytesPerSample == 4)
        {
            return BitConverter.ToInt32(buf, offset) / 2147483648f;
        }
        return 0f;
    }

    public void Dispose()
    {
        lock (_captureLock)
        {
            if (RouteAudioToPhoneOutput)
            {
                RestorePhysicalOutputLocked(targetDeviceId: null);
            }
            StopCaptureLocked();
            StopSpeakerPlaybackLocked();
            UnhookVolumeLocked();
        }
        _enumerator.Dispose();
    }
}
