using System.Buffers.Binary;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace WaveLink.Desktop.Audio;

public sealed record AudioEndpointInfo(string Id, string Name, bool IsDefault);

public sealed class WasapiAudioEngine : IDisposable
{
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
    private readonly object _captureLock = new();

    private readonly byte[] _pcmAccumulator = new byte[PcmBytesPerPacket * 8];
    private int _accumOffset;
    private uint _sequenceNumber;

    public string ActiveDeviceId { get; private set; } = string.Empty;

    public event Action<byte[], int>? PacketReady;
    public event Action<float, bool>? VolumeChanged;

    public WasapiAudioEngine()
    {
        var defaultDevice = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        SelectDevice(defaultDevice.ID);
    }

    public IReadOnlyList<AudioEndpointInfo> GetOutputDevices()
    {
        var defaultId = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia).ID;
        var collection = _enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
        var list = new List<AudioEndpointInfo>(collection.Count);
        foreach (var dev in collection)
        {
            list.Add(new AudioEndpointInfo(dev.ID, dev.FriendlyName, dev.ID == defaultId));
        }
        return list;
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
        lock (_captureLock)
        {
            var wasCapturing = _capture != null;
            var wasPlaying = _speakerOut != null;
            StopCaptureLocked();
            StopSpeakerPlaybackLocked();
            UnhookVolumeLocked();

            _activeDevice = _enumerator.GetDevice(deviceId);
            ActiveDeviceId = _activeDevice.ID;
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
        _accumOffset = 0;

        _capture = new WasapiLoopbackCapture(_activeDevice);
        _capture.DataAvailable += OnDataAvailable;
        _capture.StartRecording();
    }

    private void StopCaptureLocked()
    {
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

        int srcOffset = 0;
        while (srcOffset < pcm16.Length)
        {
            int toCopy = Math.Min(pcm16.Length - srcOffset, PcmBytesPerPacket - _accumOffset);
            Buffer.BlockCopy(pcm16, srcOffset, _pcmAccumulator, _accumOffset, toCopy);
            _accumOffset += toCopy;
            srcOffset += toCopy;

            if (_accumOffset >= PcmBytesPerPacket)
            {
                EmitPacket(_pcmAccumulator, PcmBytesPerPacket, isSilence: false);
                _accumOffset = 0;
            }
        }
    }

    private void EmitPacket(byte[] pcmData, int pcmLength, bool isSilence)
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
            StopCaptureLocked();
            StopSpeakerPlaybackLocked();
            UnhookVolumeLocked();
        }
        _enumerator.Dispose();
    }
}
