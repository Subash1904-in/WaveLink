using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using QRCoder;
using WaveLink.Desktop.Audio;
using WaveLink.Desktop.Network;

namespace WaveLink.Desktop;

public partial class MainWindow : Window
{
    private readonly WasapiAudioEngine _audioEngine;
    private readonly WaveProtocolServer _server;
    private bool _suppressUiEvents;
    private List<AudioEndpointInfo> _devices = new();

    public MainWindow()
    {
        InitializeComponent();

        _audioEngine = new WasapiAudioEngine();
        _server = new WaveProtocolServer(_audioEngine);

        _audioEngine.VolumeChanged += OnEngineVolumeChanged;
        _server.ClientConnectionChanged += OnClientConnectionChanged;
        _server.StreamingStateChanged += OnStreamingStateChanged;

        RefreshDevices();
        SyncVolumeUi(_audioEngine.GetMasterVolume(), _audioEngine.GetMuted());
        RefreshPairingUi();

        _server.Start();
        Closed += (_, _) =>
        {
            _server.Dispose();
            _audioEngine.Dispose();
        };
    }

    private void RefreshDevices()
    {
        _suppressUiEvents = true;
        try
        {
            _devices = _audioEngine.GetOutputDevices().ToList();
            DeviceComboBox.ItemsSource = _devices.Select(d => d.Name).ToList();
            int idx = _devices.FindIndex(d => d.Id == _audioEngine.ActiveDeviceId);
            if (idx >= 0) DeviceComboBox.SelectedIndex = idx;
        }
        finally
        {
            _suppressUiEvents = false;
        }
    }

    private void RefreshPairingUi()
    {
        PinText.Text = _server.PairingPin;
        AddressText.Text = $"{_server.LocalIpAddress}:{WaveProtocolServer.ControlPort}";

        using var generator = new QRCodeGenerator();
        using var qrData = generator.CreateQrCode(_server.BuildQrPayload(), QRCodeGenerator.ECCLevel.M);
        var pngQr = new PngByteQRCode(qrData);
        byte[] pngBytes = pngQr.GetGraphic(10);

        using var ms = new MemoryStream(pngBytes);
        var bmp = new BitmapImage();
        bmp.BeginInit();
        bmp.CacheOption = BitmapCacheOption.OnLoad;
        bmp.StreamSource = ms;
        bmp.EndInit();
        QrImage.Source = bmp;
    }

    private void SyncVolumeUi(float volume, bool muted)
    {
        _suppressUiEvents = true;
        try
        {
            VolumeSlider.Value = volume;
            int pct = (int)Math.Round(volume * 100);
            VolumePercentText.Text = muted ? $"MUTED ({pct}%)" : $"{pct}%";
            MuteButton.Content = muted ? "Unmute Windows Output" : "Mute Windows Output";
        }
        finally
        {
            _suppressUiEvents = false;
        }
    }

    private void OnEngineVolumeChanged(float volume, bool muted)
    {
        Dispatcher.Invoke(() => SyncVolumeUi(volume, muted));
    }

    private void OnClientConnectionChanged(string? clientName)
    {
        Dispatcher.Invoke(() =>
        {
            if (string.IsNullOrWhiteSpace(clientName))
            {
                StatusLabel.Text = "WAITING FOR ANDROID";
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(0x8A, 0x8E, 0x98));
            }
            else
            {
                StatusLabel.Text = $"PAIRED • {clientName.ToUpperInvariant()}";
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(0xC8, 0xCC, 0xD4));
            }
        });
    }

    private void OnStreamingStateChanged(bool streaming)
    {
        Dispatcher.Invoke(() =>
        {
            if (streaming)
            {
                StatusLabel.Text = "STREAMING LIVE";
                StatusDot.Fill = Brushes.White;
            }
        });
    }

    private void OnRegeneratePinClick(object sender, RoutedEventArgs e)
    {
        _server.RegeneratePin();
        RefreshPairingUi();
    }

    private void OnVolumeSliderChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_suppressUiEvents) return;
        float val = (float)e.NewValue;
        _audioEngine.SetMasterVolume(val);
        int pct = (int)Math.Round(val * 100);
        VolumePercentText.Text = _audioEngine.GetMuted() ? $"MUTED ({pct}%)" : $"{pct}%";
    }

    private void OnMuteClick(object sender, RoutedEventArgs e)
    {
        bool nextMuted = !_audioEngine.GetMuted();
        _audioEngine.SetMuted(nextMuted);
        SyncVolumeUi(_audioEngine.GetMasterVolume(), nextMuted);
    }

    private async void OnDeviceSelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents) return;
        int idx = DeviceComboBox.SelectedIndex;
        if (idx >= 0 && idx < _devices.Count)
        {
            _audioEngine.SelectDevice(_devices[idx].Id);
            SyncVolumeUi(_audioEngine.GetMasterVolume(), _audioEngine.GetMuted());
            await _server.BroadcastStateAsync();
        }
    }
}
