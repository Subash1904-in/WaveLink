using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;

namespace WaveLink.Desktop.Audio;

internal enum EPolicyRole
{
    Console = 0,
    Multimedia = 1,
    Communications = 2
}

[Guid("f8679f50-850a-41cf-9c72-430f290290c8")]
[InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IPolicyConfig
{
    [PreserveSig] int GetMixFormat();
    [PreserveSig] int GetDeviceFormat();
    [PreserveSig] int ResetDeviceFormat();
    [PreserveSig] int SetDeviceFormat();
    [PreserveSig] int GetProcessingPeriod();
    [PreserveSig] int SetProcessingPeriod();
    [PreserveSig] int GetShareMode();
    [PreserveSig] int SetShareMode();
    [PreserveSig] int GetPropertyValue();
    [PreserveSig] int SetPropertyValue();

    [PreserveSig]
    int SetDefaultEndpoint(
        [In][MarshalAs(UnmanagedType.LPWStr)] string wszDeviceId,
        [In][MarshalAs(UnmanagedType.U4)] EPolicyRole eRole);

    [PreserveSig] int SetEndpointVisibility();
}

[ComImport]
[Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")]
internal class CPolicyConfigClient
{
}

public static class AudioDeviceSwitcher
{
    private static readonly string[] VirtualKeywords =
    [
        "cable input",
        "vb-audio virtual cable",
        "voicemeeter",
        "wavelink",
        "virtual audio",
        "steam streaming speakers"
    ];

    public static bool TrySetDefaultDevice(string deviceId)
    {
        if (string.IsNullOrWhiteSpace(deviceId)) return false;
        try
        {
            var policyConfig = (IPolicyConfig)new CPolicyConfigClient();
            int hr1 = policyConfig.SetDefaultEndpoint(deviceId, EPolicyRole.Console);
            int hr2 = policyConfig.SetDefaultEndpoint(deviceId, EPolicyRole.Multimedia);
            int hr3 = policyConfig.SetDefaultEndpoint(deviceId, EPolicyRole.Communications);
            return hr1 == 0 || hr2 == 0 || hr3 == 0;
        }
        catch
        {
            return false;
        }
    }

    public static (string Id, string Name)? FindVirtualAudioDevice(MMDeviceEnumerator enumerator)
    {
        try
        {
            var collection = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (var dev in collection)
            {
                string friendly = dev.FriendlyName ?? string.Empty;
                string lower = friendly.ToLowerInvariant();
                if (VirtualKeywords.Any(kw => lower.Contains(kw, StringComparison.Ordinal)))
                {
                    return (dev.ID, friendly);
                }
            }
        }
        catch
        {
        }
        return null;
    }

    public static bool IsVirtualDeviceName(string? name)
    {
        if (string.IsNullOrWhiteSpace(name)) return false;
        string lower = name.ToLowerInvariant();
        return VirtualKeywords.Any(kw => lower.Contains(kw, StringComparison.Ordinal));
    }
}
