using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;

namespace DACIt.Desktop;

public sealed record AudioEndpointInfo(string Id, string FriendlyName, bool IsCapture);

[StructLayout(LayoutKind.Sequential, Pack = 1)]
public struct WaveFormatExtensible
{
    public ushort wFormatTag;      // 0xFFFE = WAVE_FORMAT_EXTENSIBLE, 1 = PCM, 3 = IEEE_FLOAT
    public ushort nChannels;
    public uint nSamplesPerSec;
    public uint nAvgBytesPerSec;
    public ushort nBlockAlign;
    public ushort wBitsPerSample;
    public ushort cbSize;
    public ushort wValidBitsPerSample;
    public uint dwChannelMask;
    public Guid SubFormat;
}

public static class WasapiEngine
{
    private static readonly Guid CLSID_MMDeviceEnumerator = new("BCDE0395-E52F-467C-8E3D-C4579291692E");
    private static readonly Guid IID_IAudioClient = new("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2");
    private static readonly Guid IID_IAudioCaptureClient = new("C8ADBD64-E71E-48A0-A4DE-185C395CD317");
    private static readonly Guid IID_IAudioRenderClient = new("F294ACFC-3146-4483-A7BF-ADDCA7C260E2");

    private static readonly Guid KSDATAFORMAT_SUBTYPE_PCM = new("00000001-0000-0010-8000-00AA00389B71");
    private static readonly Guid KSDATAFORMAT_SUBTYPE_IEEE_FLOAT = new("00000003-0000-0010-8000-00AA00389B71");

    private const uint CLSCTX_ALL = 23;
    private const uint DEVICE_STATE_ACTIVE = 0x00000001;
    private const uint STGM_READ = 0;

    private const uint AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000;
    private const uint AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = 0x80000000;
    private const uint AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000;

    private enum EDataFlow { eRender = 0, eCapture = 1, eAll = 2 }
    private enum ERole { eConsole = 0, eMultimedia = 1, eCommunications = 2 }
    public enum AUDCLNT_SHAREMODE { SHARED = 0, EXCLUSIVE = 1 }

    [StructLayout(LayoutKind.Sequential)]
    private struct PropertyKey
    {
        public Guid fmtid;
        public uint pid;
    }

    private static readonly PropertyKey PKEY_Device_FriendlyName = new()
    {
        fmtid = new Guid("A45C254E-DF1C-4EFD-8020-67D146A850E0"),
        pid = 14
    };

    [StructLayout(LayoutKind.Sequential)]
    private struct PropVariant
    {
        public ushort vt;
        public ushort r1, r2, r3;
        public IntPtr ptr;
        public int extra;
    }

    [DllImport("ole32.dll")]
    private static extern int CoInitializeEx(IntPtr pvReserved, uint dwCoInit);

    [DllImport("ole32.dll")]
    private static extern int PropVariantClear(ref PropVariant pvar);

    public static void EnsureComSta() => _ = CoInitializeEx(IntPtr.Zero, 0x2);
    public static void EnsureComMta() => _ = CoInitializeEx(IntPtr.Zero, 0x0);

    public static List<AudioEndpointInfo> ListRenderEndpoints()
    {
        EnsureComMta();
        var list = new List<AudioEndpointInfo>();
        try
        {
            var enumerator = CreateEnumerator();
            if (enumerator == null) return list;
            enumerator.EnumAudioEndpoints(EDataFlow.eRender, DEVICE_STATE_ACTIVE, out var col);
            col.GetCount(out uint count);
            for (uint i = 0; i < count; i++)
            {
                col.Item(i, out var dev);
                dev.GetId(out string id);
                string name = ReadFriendlyName(dev) ?? $"Output {i + 1}";
                list.Add(new AudioEndpointInfo(id, name, false));
            }
        }
        catch { }
        return list;
    }

    public static AudioEndpointInfo? GetDefaultRenderEndpoint()
    {
        EnsureComMta();
        try
        {
            var enumerator = CreateEnumerator();
            if (enumerator == null) return null;
            enumerator.GetDefaultAudioEndpoint(EDataFlow.eRender, ERole.eMultimedia, out var dev);
            dev.GetId(out string id);
            string name = ReadFriendlyName(dev) ?? "Default Windows Playback";
            return new AudioEndpointInfo(id, name, false);
        }
        catch { return null; }
    }

    public static IReadOnlyList<int> ProbeEndpointSupportedRates(string? deviceId)
    {
        EnsureComMta();
        int[] candidates = [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000];
        var supported = new List<int>();
        try
        {
            var dev = ResolveEndpoint(deviceId, EDataFlow.eRender);
            if (dev == null) return [44100, 48000, 96000, 192000];
            var iid = IID_IAudioClient;
            dev.Activate(ref iid, CLSCTX_ALL, IntPtr.Zero, out var obj);
            var client = (IAudioClient)obj;
            foreach (int sr in candidates)
            {
                var fmt = MakePcmFormat(sr, 2, 16, floatPcm: false);
                IntPtr mem = Marshal.AllocHGlobal(Marshal.SizeOf<WaveFormatExtensible>());
                try
                {
                    Marshal.StructureToPtr(fmt, mem, false);
                    int hr = client.IsFormatSupported(AUDCLNT_SHAREMODE.SHARED, mem, out IntPtr closest);
                    if (closest != IntPtr.Zero) Marshal.FreeCoTaskMem(closest);
                    if (hr == 0) supported.Add(sr);
                }
                finally { Marshal.FreeHGlobal(mem); }
            }
        }
        catch { }
        if (supported.Count == 0) supported.AddRange([44100, 48000, 88200, 96000, 176400, 192000]);
        return supported;
    }

    public static WasapiLoopbackCapture OpenLoopbackCapture(string? renderDeviceId, int targetRateHz, int bufferDurationMs = 20)
    {
        EnsureComMta();
        var dev = ResolveEndpoint(renderDeviceId, EDataFlow.eRender)
            ?? throw new InvalidOperationException("No Windows audio playback endpoint available for loopback capture.");
        var iid = IID_IAudioClient;
        dev.Activate(ref iid, CLSCTX_ALL, IntPtr.Zero, out var obj);
        var client = (IAudioClient)obj;
        long hnsBuf = Math.Clamp(bufferDurationMs, 10, 200) * 10_000L;

        var requested = MakePcmFormat(targetRateHz, 2, 32, floatPcm: true);
        IntPtr fmtMem = Marshal.AllocHGlobal(Marshal.SizeOf<WaveFormatExtensible>());
        try
        {
            Marshal.StructureToPtr(requested, fmtMem, false);
            Guid sess = Guid.Empty;
            uint flags = AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            int hr = client.Initialize(AUDCLNT_SHAREMODE.SHARED, flags, hnsBuf, 0, fmtMem, ref sess);
            if (hr != 0)
            {
                // Retry without AUTOCONVERT using device native mix format
                Marshal.FreeHGlobal(fmtMem);
                fmtMem = IntPtr.Zero;
                hr = client.GetMixFormat(out IntPtr mixPtr);
                if (hr != 0 || mixPtr == IntPtr.Zero) throw new COMException("GetMixFormat failed", hr);
                try
                {
                    ushort tag = (ushort)Marshal.ReadInt16(mixPtr, 0);
                    ushort mixCh = (ushort)Marshal.ReadInt16(mixPtr, 2);
                    int mixSr = Marshal.ReadInt32(mixPtr, 4);
                    ushort mixBits = (ushort)Marshal.ReadInt16(mixPtr, 14);
                    ushort cbSize = (ushort)Marshal.ReadInt16(mixPtr, 16);
                    bool isFloat = tag == 3;
                    if (tag == 0xFFFE && cbSize >= 22)
                    {
                        var mixExt = Marshal.PtrToStructure<WaveFormatExtensible>(mixPtr);
                        isFloat = mixExt.SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT;
                    }
                    hr = client.Initialize(AUDCLNT_SHAREMODE.SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 200_000, 0, mixPtr, ref sess);
                    if (hr != 0) throw new COMException("WASAPI Loopback Initialize failed", hr);
                    var capIid = IID_IAudioCaptureClient;
                    client.GetService(ref capIid, out var capObj);
                    client.Start();
                    return new WasapiLoopbackCapture(client, (IAudioCaptureClient)capObj, mixSr, mixCh, mixBits, isFloat);
                }
                finally { Marshal.FreeCoTaskMem(mixPtr); }
            }
            else
            {
                var capIid = IID_IAudioCaptureClient;
                client.GetService(ref capIid, out var capObj);
                client.Start();
                return new WasapiLoopbackCapture(client, (IAudioCaptureClient)capObj, targetRateHz, 2, 32, true);
            }
        }
        finally
        {
            if (fmtMem != IntPtr.Zero) Marshal.FreeHGlobal(fmtMem);
        }
    }

    public static WasapiRenderer OpenRenderer(string? renderDeviceId, int sampleRate, int channels, bool exclusive, int bits = 32, bool isFloat = true, int bufferDurationMs = 40)
    {
        EnsureComMta();
        var dev = ResolveEndpoint(renderDeviceId, EDataFlow.eRender)
            ?? throw new InvalidOperationException("No Windows playback device found.");
        var iid = IID_IAudioClient;
        dev.Activate(ref iid, CLSCTX_ALL, IntPtr.Zero, out var obj);
        var client = (IAudioClient)obj;
        long hnsBuf = Math.Clamp(bufferDurationMs, 10, 400) * 10_000L;

        var mode = exclusive ? AUDCLNT_SHAREMODE.EXCLUSIVE : AUDCLNT_SHAREMODE.SHARED;
        var fmt = MakePcmFormat(sampleRate, (ushort)channels, (ushort)(exclusive ? 24 : bits), floatPcm: !exclusive && isFloat);
        IntPtr mem = Marshal.AllocHGlobal(Marshal.SizeOf<WaveFormatExtensible>());
        int actualRate = sampleRate;
        int actualBits = exclusive ? 24 : bits;
        bool actualFloat = !exclusive && isFloat;

        try
        {
            Marshal.StructureToPtr(fmt, mem, false);
            Guid sess = Guid.Empty;
            uint flags = exclusive ? 0u : (AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY);
            int hr = client.Initialize(mode, flags, hnsBuf, 0, mem, ref sess);
            if (hr != 0 && exclusive)
            {
                // Fallback to 16-bit exclusive or shared
                fmt = MakePcmFormat(sampleRate, (ushort)channels, 16, floatPcm: false);
                Marshal.StructureToPtr(fmt, mem, false);
                actualBits = 16;
                actualFloat = false;
                hr = client.Initialize(AUDCLNT_SHAREMODE.EXCLUSIVE, 0, hnsBuf, 0, mem, ref sess);
            }
            if (hr != 0)
            {
                // Shared AutoConvert fallback
                fmt = MakePcmFormat(sampleRate, (ushort)channels, 32, floatPcm: true);
                Marshal.StructureToPtr(fmt, mem, false);
                actualBits = 32;
                actualFloat = true;
                hr = client.Initialize(AUDCLNT_SHAREMODE.SHARED, AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY, Math.Max(hnsBuf, 200_000L), 0, mem, ref sess);
                if (hr != 0) throw new COMException("WASAPI Render Initialize failed", hr);
            }

            client.GetBufferSize(out uint bufFrames);
            var rIid = IID_IAudioRenderClient;
            client.GetService(ref rIid, out var rObj);
            client.Start();
            return new WasapiRenderer(client, (IAudioRenderClient)rObj, actualRate, channels, actualBits, actualFloat, (int)bufFrames);
        }
        finally { Marshal.FreeHGlobal(mem); }
    }

    private static WaveFormatExtensible MakePcmFormat(int rate, ushort channels, ushort bits, bool floatPcm)
    {
        ushort align = (ushort)(channels * (bits / 8));
        return new WaveFormatExtensible
        {
            wFormatTag = 0xFFFE,
            nChannels = channels,
            nSamplesPerSec = (uint)rate,
            nAvgBytesPerSec = (uint)rate * align,
            nBlockAlign = align,
            wBitsPerSample = bits,
            cbSize = 22,
            wValidBitsPerSample = bits,
            dwChannelMask = channels == 1 ? 0x4u : 0x3u,
            SubFormat = floatPcm ? KSDATAFORMAT_SUBTYPE_IEEE_FLOAT : KSDATAFORMAT_SUBTYPE_PCM
        };
    }

    private static IMMDeviceEnumerator? CreateEnumerator()
    {
        var type = Type.GetTypeFromCLSID(CLSID_MMDeviceEnumerator);
        return type == null ? null : Activator.CreateInstance(type) as IMMDeviceEnumerator;
    }

    private static IMMDevice? ResolveEndpoint(string? id, EDataFlow flow)
    {
        var en = CreateEnumerator();
        if (en == null) return null;
        if (!string.IsNullOrWhiteSpace(id))
        {
            try
            {
                en.GetDevice(id, out var dev);
                return dev;
            }
            catch { }
        }
        en.GetDefaultAudioEndpoint(flow, ERole.eMultimedia, out var defDev);
        return defDev;
    }

    private static string? ReadFriendlyName(IMMDevice dev)
    {
        try
        {
            dev.OpenPropertyStore(STGM_READ, out var props);
            var key = PKEY_Device_FriendlyName;
            props.GetValue(ref key, out var pv);
            string? str = pv.vt == 31 && pv.ptr != IntPtr.Zero ? Marshal.PtrToStringUni(pv.ptr) : null;
            PropVariantClear(ref pv);
            return str;
        }
        catch { return null; }
    }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDeviceEnumerator
    {
        [PreserveSig] int EnumAudioEndpoints(EDataFlow dataFlow, uint dwStateMask, out IMMDeviceCollection ppDevices);
        [PreserveSig] int GetDefaultAudioEndpoint(EDataFlow dataFlow, ERole role, out IMMDevice ppEndpoint);
        [PreserveSig] int GetDevice([MarshalAs(UnmanagedType.LPWStr)] string pwstrId, out IMMDevice ppDevice);
    }

    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDeviceCollection
    {
        [PreserveSig] int GetCount(out uint pcDevices);
        [PreserveSig] int Item(uint nDevice, out IMMDevice ppDevice);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDevice
    {
        [PreserveSig] int Activate(ref Guid iid, uint dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        [PreserveSig] int OpenPropertyStore(uint stgmAccess, out IPropertyStore ppProperties);
        [PreserveSig] int GetId([MarshalAs(UnmanagedType.LPWStr)] out string ppstrId);
        [PreserveSig] int GetState(out uint pdwState);
    }

    [ComImport, Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPropertyStore
    {
        [PreserveSig] int GetCount(out uint cProps);
        [PreserveSig] int GetAt(uint iProp, out PropertyKey pkey);
        [PreserveSig] int GetValue(ref PropertyKey key, out PropVariant pv);
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IAudioClient
    {
        [PreserveSig] int Initialize(AUDCLNT_SHAREMODE ShareMode, uint StreamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, ref Guid AudioSessionGuid);
        [PreserveSig] int GetBufferSize(out uint pNumBufferFrames);
        [PreserveSig] int GetStreamLatency(out long phnsLatency);
        [PreserveSig] int GetCurrentPadding(out uint pNumPaddingFrames);
        [PreserveSig] int IsFormatSupported(AUDCLNT_SHAREMODE ShareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
        [PreserveSig] int GetMixFormat(out IntPtr ppDeviceFormat);
        [PreserveSig] int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
        [PreserveSig] int Start();
        [PreserveSig] int Stop();
        [PreserveSig] int Reset();
        [PreserveSig] int SetEventHandle(IntPtr eventHandle);
        [PreserveSig] int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
    }

    [ComImport, Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IAudioCaptureClient
    {
        [PreserveSig] int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
        [PreserveSig] int ReleaseBuffer(uint NumFramesRead);
        [PreserveSig] int GetNextPacketSize(out uint pNumFramesInNextPacket);
    }

    [ComImport, Guid("F294ACFC-3146-4483-A7BF-ADDCA7C260E2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IAudioRenderClient
    {
        [PreserveSig] int GetBuffer(uint NumFramesRequested, out IntPtr ppData);
        [PreserveSig] int ReleaseBuffer(uint NumFramesWritten, uint dwFlags);
    }
}

public sealed class WasapiLoopbackCapture : IDisposable
{
    private readonly WasapiEngine.IAudioClient _client;
    private readonly WasapiEngine.IAudioCaptureClient _cap;

    public int SampleRate { get; }
    public int Channels { get; }
    public int BitsPerSample { get; }
    public bool IsFloat { get; }

    public WasapiLoopbackCapture(WasapiEngine.IAudioClient client, WasapiEngine.IAudioCaptureClient cap, int sr, int ch, int bits, bool isFloat)
    {
        _client = client;
        _cap = cap;
        SampleRate = sr;
        Channels = ch;
        BitsPerSample = bits;
        IsFloat = isFloat;
    }

    public int ReadStereoFloat(float[] dstInterleaved, int maxSamples)
    {
        _cap.GetNextPacketSize(out uint pktFrames);
        if (pktFrames == 0) return 0;
        _cap.GetBuffer(out IntPtr dataPtr, out uint frames, out uint flags, out _, out _);
        int f = (int)Math.Min(frames, (uint)(maxSamples / 2));
        bool silent = (flags & 0x2) != 0;
        unsafe
        {
            if (silent)
            {
                Array.Clear(dstInterleaved, 0, f * 2);
            }
            else if (IsFloat && BitsPerSample == 32)
            {
                float* src = (float*)dataPtr;
                for (int i = 0; i < f; i++)
                {
                    float l = src[i * Channels];
                    float r = Channels > 1 ? src[i * Channels + 1] : l;
                    dstInterleaved[i * 2] = l;
                    dstInterleaved[i * 2 + 1] = r;
                }
            }
            else
            {
                short* src = (short*)dataPtr;
                for (int i = 0; i < f; i++)
                {
                    float l = src[i * Channels] / 32768f;
                    float r = Channels > 1 ? src[i * Channels + 1] / 32768f : l;
                    dstInterleaved[i * 2] = l;
                    dstInterleaved[i * 2 + 1] = r;
                }
            }
        }
        _cap.ReleaseBuffer(frames);
        return f * 2;
    }

    public void Dispose()
    {
        try { _client.Stop(); } catch { }
    }
}

public sealed class WasapiRenderer : IDisposable
{
    private readonly WasapiEngine.IAudioClient _client;
    private readonly WasapiEngine.IAudioRenderClient _render;
    private readonly int _bufferFrames;

    public int SampleRate { get; }
    public int Channels { get; }
    public int BitsPerSample { get; }
    public bool IsFloat { get; }

    public WasapiRenderer(WasapiEngine.IAudioClient client, WasapiEngine.IAudioRenderClient render, int sr, int ch, int bits, bool isFloat, int bufferFrames)
    {
        _client = client;
        _render = render;
        SampleRate = sr;
        Channels = ch;
        BitsPerSample = bits;
        IsFloat = isFloat;
        _bufferFrames = bufferFrames;
    }

    public void WriteStereoFloat(float[] interleaved, int floatCount, float softwareGain)
    {
        int totalFrames = floatCount / 2;
        int offset = 0;
        while (offset < totalFrames)
        {
            _client.GetCurrentPadding(out uint pad);
            int avail = _bufferFrames - (int)pad;
            if (avail <= 0)
            {
                System.Threading.Thread.Sleep(2);
                continue;
            }
            int chunk = Math.Min(avail, totalFrames - offset);
            _render.GetBuffer((uint)chunk, out IntPtr dstPtr);
            unsafe
            {
                if (IsFloat && BitsPerSample == 32)
                {
                    float* dst = (float*)dstPtr;
                    for (int i = 0; i < chunk; i++)
                    {
                        float l = Math.Clamp(interleaved[(offset + i) * 2] * softwareGain, -1f, 0.999999f);
                        float r = Math.Clamp(interleaved[(offset + i) * 2 + 1] * softwareGain, -1f, 0.999999f);
                        if (Channels == 1) dst[i] = (l + r) * 0.5f;
                        else { dst[i * 2] = l; dst[i * 2 + 1] = r; }
                    }
                }
                else if (BitsPerSample == 24)
                {
                    byte* dst = (byte*)dstPtr;
                    for (int i = 0; i < chunk; i++)
                    {
                        float l = Math.Clamp(interleaved[(offset + i) * 2] * softwareGain, -1f, 0.999999f);
                        float r = Math.Clamp(interleaved[(offset + i) * 2 + 1] * softwareGain, -1f, 0.999999f);
                        int li = (int)(l * 8388607f);
                        int ri = (int)(r * 8388607f);
                        int o = i * 3 * Channels;
                        dst[o] = (byte)li; dst[o + 1] = (byte)(li >> 8); dst[o + 2] = (byte)(li >> 16);
                        if (Channels > 1)
                        {
                            dst[o + 3] = (byte)ri; dst[o + 4] = (byte)(ri >> 8); dst[o + 5] = (byte)(ri >> 16);
                        }
                    }
                }
                else
                {
                    short* dst = (short*)dstPtr;
                    for (int i = 0; i < chunk; i++)
                    {
                        short ls = (short)(Math.Clamp(interleaved[(offset + i) * 2] * softwareGain, -1f, 0.999999f) * 32767f);
                        short rs = (short)(Math.Clamp(interleaved[(offset + i) * 2 + 1] * softwareGain, -1f, 0.999999f) * 32767f);
                        if (Channels == 1) dst[i] = (short)((ls + rs) / 2);
                        else { dst[i * 2] = ls; dst[i * 2 + 1] = rs; }
                    }
                }
            }
            _render.ReleaseBuffer((uint)chunk, 0);
            offset += chunk;
        }
    }

    public void Dispose()
    {
        try { _client.Stop(); } catch { }
    }
}
