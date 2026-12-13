using System;
using System.Collections.Generic;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using Microsoft.Win32.SafeHandles;

namespace DACIt.Desktop;

/// <summary>
/// Pure Win32 SetupAPI + WinUSB Android Open Accessory (AOA v1/v2) host implementation.
/// Powers Topology 2 (PC -> Android Receiver USB) and Topology 3 (PC -> Android Sender USB Bridge -> Wireless/BT RX).
/// Sends AOA strings: "DapDac", "DAC", "Audio DAC", "1", "", "1" before opening WinUSB bulk pipes.
/// </summary>
public sealed class UsbAoaHost : IDisposable
{
    private static readonly Guid GUID_DEVINTERFACE_USB_DEVICE = new("A5DCBF10-6530-11D2-901F-00C04FB951ED");
    private static readonly Guid GUID_DEVINTERFACE_WINUSB = new("DEE824EF-729B-4A0E-9C14-B7117D33A817");

    private const uint DIGCF_PRESENT = 0x02;
    private const uint DIGCF_DEVICEINTERFACE = 0x10;
    private const uint GENERIC_READ = 0x80000000;
    private const uint GENERIC_WRITE = 0x40000000;
    private const uint FILE_SHARE_READ = 1;
    private const uint FILE_SHARE_WRITE = 2;
    private const uint OPEN_EXISTING = 3;
    private const uint FILE_FLAG_OVERLAPPED = 0x40000000;

    [StructLayout(LayoutKind.Sequential)]
    private struct SP_DEVICE_INTERFACE_DATA
    {
        public int cbSize;
        public Guid InterfaceClassGuid;
        public int Flags;
        public IntPtr Reserved;
    }

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    private struct WINUSB_SETUP_PACKET
    {
        public byte RequestType;
        public byte Request;
        public ushort Value;
        public ushort Index;
        public ushort Length;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct USB_INTERFACE_DESCRIPTOR
    {
        public byte bLength, bDescriptorType, bInterfaceNumber, bAlternateSetting, bNumEndpoints, bInterfaceClass, bInterfaceSubClass, bInterfaceProtocol, iInterface;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WINUSB_PIPE_INFORMATION
    {
        public int PipeType;
        public byte PipeId;
        public ushort MaximumPacketSize;
        public byte Interval;
    }

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr SetupDiGetClassDevs(ref Guid classGuid, IntPtr enumerator, IntPtr hwndParent, uint flags);

    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern bool SetupDiEnumDeviceInterfaces(IntPtr deviceInfoSet, IntPtr deviceInfoData, ref Guid interfaceClassGuid, uint memberIndex, ref SP_DEVICE_INTERFACE_DATA deviceInterfaceData);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool SetupDiGetDeviceInterfaceDetail(IntPtr deviceInfoSet, ref SP_DEVICE_INTERFACE_DATA deviceInterfaceData, IntPtr detailData, int detailSize, out int requiredSize, IntPtr deviceInfoData);

    [DllImport("setupapi.dll")]
    private static extern bool SetupDiDestroyDeviceInfoList(IntPtr deviceInfoSet);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern SafeFileHandle CreateFile(string fileName, uint desiredAccess, uint shareMode, IntPtr secAttr, uint creationDisposition, uint flagsAndAttributes, IntPtr templateFile);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_Initialize(SafeFileHandle deviceHandle, out IntPtr interfaceHandle);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_Free(IntPtr interfaceHandle);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_ControlTransfer(IntPtr interfaceHandle, WINUSB_SETUP_PACKET setupPacket, byte[]? buffer, uint bufferLength, out uint lengthTransferred, IntPtr overlapped);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_QueryInterfaceSettings(IntPtr interfaceHandle, byte altSettingNumber, out USB_INTERFACE_DESCRIPTOR usbAltInterfaceDescriptor);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_QueryPipe(IntPtr interfaceHandle, byte altSettingNumber, byte pipeIndex, out WINUSB_PIPE_INFORMATION pipeInformation);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_WritePipe(IntPtr interfaceHandle, byte pipeId, byte[] buffer, uint bufferLength, out uint lengthTransferred, IntPtr overlapped);

    [DllImport("winusb.dll", SetLastError = true)]
    private static extern bool WinUsb_ReadPipe(IntPtr interfaceHandle, byte pipeId, byte[] buffer, uint bufferLength, out uint lengthTransferred, IntPtr overlapped);

    private SafeFileHandle? _fileHandle;
    private IntPtr _winUsbHandle = IntPtr.Zero;
    private byte _pipeOut;
    private byte _pipeIn;

    public bool IsConnected => _winUsbHandle != IntPtr.Zero && _pipeOut != 0;
    public string Status { get; private set; } = "Not attached";

    public static List<string> EnumerateWinUsbPaths()
    {
        var paths = new List<string>();
        foreach (var guid in new[] { GUID_DEVINTERFACE_WINUSB, GUID_DEVINTERFACE_USB_DEVICE })
        {
            var g = guid;
            IntPtr hInfo = SetupDiGetClassDevs(ref g, IntPtr.Zero, IntPtr.Zero, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE);
            if (hInfo == IntPtr.Zero || hInfo == new IntPtr(-1)) continue;
            try
            {
                var ifData = new SP_DEVICE_INTERFACE_DATA { cbSize = Marshal.SizeOf<SP_DEVICE_INTERFACE_DATA>() };
                for (uint i = 0; SetupDiEnumDeviceInterfaces(hInfo, IntPtr.Zero, ref g, i, ref ifData); i++)
                {
                    SetupDiGetDeviceInterfaceDetail(hInfo, ref ifData, IntPtr.Zero, 0, out int req, IntPtr.Zero);
                    if (req <= 8) continue;
                    IntPtr detailMem = Marshal.AllocHGlobal(req);
                    try
                    {
                        Marshal.WriteInt32(detailMem, IntPtr.Size == 8 ? 8 : 6);
                        if (SetupDiGetDeviceInterfaceDetail(hInfo, ref ifData, detailMem, req, out _, IntPtr.Zero))
                        {
                            string? devPath = Marshal.PtrToStringUni(detailMem + 4);
                            if (!string.IsNullOrWhiteSpace(devPath) && !paths.Contains(devPath, StringComparer.OrdinalIgnoreCase))
                                paths.Add(devPath);
                        }
                    }
                    finally { Marshal.FreeHGlobal(detailMem); }
                }
            }
            finally { SetupDiDestroyDeviceInfoList(hInfo); }
        }
        return paths;
    }

    public bool TryAttachAndroidAoa()
    {
        Dispose();
        var paths = EnumerateWinUsbPaths();
        if (paths.Count == 0)
        {
            Status = "No WinUSB Android device found (ensure WinUSB driver or Zadig/AOA driver is installed, or use USB Tether RNDIS).";
            return false;
        }

        // 1) Look for already-switched Google AOA PID (VID_18D1 & PID_2D00/2D01)
        foreach (var p in paths)
        {
            if (p.Contains("VID_18D1", StringComparison.OrdinalIgnoreCase) &&
                (p.Contains("PID_2D00", StringComparison.OrdinalIgnoreCase) || p.Contains("PID_2D01", StringComparison.OrdinalIgnoreCase)))
            {
                if (OpenBulkPipes(p)) return true;
            }
        }

        // 2) Try initiating AOA 51/52/53 handshake on any WinUSB candidate
        foreach (var p in paths)
        {
            if (TryInitiateAoaOnPath(p))
            {
                for (int attempt = 0; attempt < 25; attempt++)
                {
                    Thread.Sleep(200);
                    foreach (var p2 in EnumerateWinUsbPaths())
                    {
                        if (p2.Contains("VID_18D1", StringComparison.OrdinalIgnoreCase) &&
                            (p2.Contains("PID_2D00", StringComparison.OrdinalIgnoreCase) || p2.Contains("PID_2D01", StringComparison.OrdinalIgnoreCase)))
                        {
                            if (OpenBulkPipes(p2)) return true;
                        }
                    }
                }
            }
        }

        Status = "Android device found, but did not enter WinUSB AOA mode. Tip: Install Google/WinUSB AOA driver via Zadig or enable Android USB Tethering.";
        return false;
    }

    private static bool TryInitiateAoaOnPath(string path)
    {
        try
        {
            using var fh = CreateFile(path, GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, IntPtr.Zero, OPEN_EXISTING, FILE_FLAG_OVERLAPPED, IntPtr.Zero);
            if (fh.IsInvalid) return false;
            if (!WinUsb_Initialize(fh, out IntPtr wuh)) return false;
            try
            {
                byte[] proto = new byte[2];
                var getProto = new WINUSB_SETUP_PACKET { RequestType = 0xC0, Request = 51, Value = 0, Index = 0, Length = 2 };
                if (!WinUsb_ControlTransfer(wuh, getProto, proto, 2, out _, IntPtr.Zero) || proto[0] < 1) return false;

                string[] strs = ["DapDac", "DAC", "Audio DAC", "1", "", "1"];
                for (ushort i = 0; i < strs.Length; i++)
                {
                    byte[] payload = Encoding.UTF8.GetBytes(strs[i] + "\0");
                    var sendStr = new WINUSB_SETUP_PACKET { RequestType = 0x40, Request = 52, Value = 0, Index = i, Length = (ushort)payload.Length };
                    WinUsb_ControlTransfer(wuh, sendStr, payload, (uint)payload.Length, out _, IntPtr.Zero);
                }
                var startAoa = new WINUSB_SETUP_PACKET { RequestType = 0x40, Request = 53, Value = 0, Index = 0, Length = 0 };
                return WinUsb_ControlTransfer(wuh, startAoa, null, 0, out _, IntPtr.Zero);
            }
            finally { WinUsb_Free(wuh); }
        }
        catch { return false; }
    }

    private bool OpenBulkPipes(string path)
    {
        var fh = CreateFile(path, GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, IntPtr.Zero, OPEN_EXISTING, FILE_FLAG_OVERLAPPED, IntPtr.Zero);
        if (fh.IsInvalid) return false;
        if (!WinUsb_Initialize(fh, out IntPtr wuh))
        {
            fh.Dispose();
            return false;
        }
        if (!WinUsb_QueryInterfaceSettings(wuh, 0, out var desc))
        {
            WinUsb_Free(wuh);
            fh.Dispose();
            return false;
        }
        byte outEp = 0, inEp = 0;
        for (byte i = 0; i < desc.bNumEndpoints; i++)
        {
            if (!WinUsb_QueryPipe(wuh, 0, i, out var pipe)) continue;
            if (pipe.PipeType != 2) continue; // UsbdPipeTypeBulk = 2
            if ((pipe.PipeId & 0x80) != 0) inEp = pipe.PipeId;
            else outEp = pipe.PipeId;
        }
        if (outEp == 0)
        {
            WinUsb_Free(wuh);
            fh.Dispose();
            return false;
        }
        _fileHandle = fh;
        _winUsbHandle = wuh;
        _pipeOut = outEp;
        _pipeIn = inEp;
        Status = $"AOA WinUSB connected (OUT=0x{outEp:X2}, IN=0x{inEp:X2})";
        return true;
    }

    public bool WriteBulk(byte[] data, int length)
    {
        if (_winUsbHandle == IntPtr.Zero || _pipeOut == 0) return false;
        return WinUsb_WritePipe(_winUsbHandle, _pipeOut, data, (uint)length, out _, IntPtr.Zero);
    }

    public int ReadBulk(byte[] buffer)
    {
        if (_winUsbHandle == IntPtr.Zero || _pipeIn == 0) return 0;
        return WinUsb_ReadPipe(_winUsbHandle, _pipeIn, buffer, (uint)buffer.Length, out uint rx, IntPtr.Zero) ? (int)rx : -1;
    }

    public void Dispose()
    {
        if (_winUsbHandle != IntPtr.Zero)
        {
            WinUsb_Free(_winUsbHandle);
            _winUsbHandle = IntPtr.Zero;
        }
        _fileHandle?.Dispose();
        _fileHandle = null;
        _pipeOut = 0;
        _pipeIn = 0;
    }
}
