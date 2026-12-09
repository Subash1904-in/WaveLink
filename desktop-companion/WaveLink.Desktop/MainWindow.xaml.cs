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
    private readonly WaveProtocolServer _wifiServer;
    private readonly BluetoothRfcommServer _bluetoothServer;
    private bool _suppressUiEvents;
    private List<AudioEndpointInfo> _devices = new();

    public MainWindow()
    {
        InitializeComponent();

        _audioEngine = new WasapiAudioEngine();
        _wifiServer = new WaveProtocolServer(_audioEngine);
        _bluetoothServer = new BluetoothRfcommServer(
            _audioEngine,
            () => _wifiServer.PairingPin,
            _wifiServer.BuildStateJson
        );

        _audioEngine.VolumeChanged += OnEngineVolumeChanged;
        _wifiServer.ClientConnectionChanged += OnClientConnectionChanged;
        _wifiServer.StreamingDirectionChanged += OnStreamingDirectionChanged;
        _bluetoothServer.ClientConnectionChanged += OnClientConnectionChanged;
        _bluetoothServer.StreamingDirectionChanged += OnStreamingDirectionChanged;

        RefreshDevices();
        SyncVolumeUi(_audioEngine.GetMasterVolume(), _audioEngine.GetMuted());
        RefreshPairingUi();

        _wifiServer.Start();
        _ = StartBluetoothAsync();

        Closed += (_, _) =>
        {
            _bluetoothServer.Dispose();
            _wifiServer.Dispose();
            _audioEngine.Dispose();
        };
    }

    private async Task StartBluetoothAsync()
    {
        bool ready = await _bluetoothServer.StartAsync();
        Dispatcher.Invoke(() =>
        {
            BluetoothBadge.Text = ready ? "BT RFCOMM READY" : "BT UNAVAILABLE";
            BluetoothBadge.Foreground = new SolidColorBrush(
                ready ? Color.FromRgb(0xC8, 0xCC, 0xD4) : Color.FromRgb(0x8A, 0x8E, 0x98)
            );
        });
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
        PinText.Text = _wifiServer.PairingPin;
        AddressText.Text = $"{_wifiServer.LocalIpAddress}:{WaveProtocolServer.ControlPort}";

        using var generator = new QRCodeGenerator();
        using var qrData = generator.CreateQrCode(_wifiServer.BuildQrPayload(), QRCodeGenerator.ECCLevel.M);
        var pngQr = new PngByteQRCode(qrData);
        byte[] pngBytes = pngQr.GetGraphic(10);

        using var ms = new MemoryStream(pngBytes);
        var bmp = new BitmapImage();
        bmp.BeginInit();
        bmp.CacheOption = BitmapCacheOption.OnLoad;
        bmp.StreamSource = ms;
        bmp.EndInit();
        bmp.Freeze();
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
                DirectionText.Text = "STANDBY (WI-FI / BT)";
            }
            else
            {
                StatusLabel.Text = $"PAIRED • {clientName.ToUpperInvariant()}";
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(0xC8, 0xCC, 0xD4));
            }
        });
    }

    private void OnStreamingDirectionChanged(string direction)
    {
        Dispatcher.Invoke(() =>
        {
            switch (direction)
            {
                case "PC_TO_PHONE":
                    StatusLabel.Text = "STREAMING PC → PHONE";
                    StatusDot.Fill = Brushes.White;
                    DirectionText.Text = "PC → PHONE SPEAKER";
                    break;
                case "PHONE_TO_PC":
                    StatusLabel.Text = "PLAYING PHONE → PC";
                    StatusDot.Fill = Brushes.White;
                    DirectionText.Text = "PHONE → PC SPEAKER";
                    break;
                default:
                    StatusLabel.Text = "CONNECTED STANDBY";
                    StatusDot.Fill = new SolidColorBrush(Color.FromRgb(0xC8, 0xCC, 0xD4));
                    DirectionText.Text = "STANDBY (WI-FI / BT)";
                    break;
            }
        });
    }

    private void OnRegeneratePinClick(object sender, RoutedEventArgs e)
    {
        _wifiServer.RegeneratePin();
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
            await _wifiServer.BroadcastStateAsync();
            await _bluetoothServer.BroadcastStateAsync();
        }
    }
}
