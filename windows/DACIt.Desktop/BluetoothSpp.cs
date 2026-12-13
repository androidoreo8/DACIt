using System;
using System.Collections.Generic;
using System.IO;
using System.Net.Sockets;
using System.Runtime.InteropServices;

namespace DACIt.Desktop;

public sealed record BluetoothDeviceItem(string Name, ulong Address, string FormattedAddress);

/// <summary>
/// Pure Winsock2 (AF_BTH / BTHPROTO_RFCOMM) + BluetoothAPIs SPP transport matching
/// DACIt Android's SPP UUID: 8f4b6c10-3a9d-4d2b-9f1a-7c5e2b8a1042.
/// </summary>
public static class BluetoothSpp
{
    public static readonly Guid DacItSppUuid = new("8f4b6c10-3a9d-4d2b-9f1a-7c5e2b8a1042");

    private const int AF_BTH = 32;
    private const int SOCK_STREAM = 1;
    private const int BTHPROTO_RFCOMM = 3;

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    private struct SOCKADDR_BTH
    {
        public ushort addressFamily;
        public ulong btAddr;
        public Guid serviceClassId;
        public uint port;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct BLUETOOTH_DEVICE_SEARCH_PARAMS
    {
        public uint dwSize;
        public bool fReturnAuthenticated;
        public bool fReturnRemembered;
        public bool fReturnUnknown;
        public bool fReturnConnected;
        public bool fIssueInquiry;
        public byte cTimeoutMultiplier;
        public IntPtr hRadio;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct BLUETOOTH_DEVICE_INFO
    {
        public uint dwSize;
        public ulong Address;
        public uint ulClassofDevice;
        public bool fConnected;
        public bool fRemembered;
        public bool fAuthenticated;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 8)]
        public ushort[] stLastSeen;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 8)]
        public ushort[] stLastUsed;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 248)]
        public string szName;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WSAData
    {
        public ushort wVersion;
        public ushort wHighVersion;
        public ushort iMaxSockets;
        public ushort iMaxUdpDg;
        public IntPtr lpVendorInfo;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 257)]
        public string szDescription;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 129)]
        public string szSystemStatus;
    }

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int WSAStartup(ushort wVersionRequired, out WSAData lpWSAData);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern IntPtr socket(int af, int type, int protocol);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int connect(IntPtr s, ref SOCKADDR_BTH name, int namelen);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int bind(IntPtr s, ref SOCKADDR_BTH name, int namelen);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int listen(IntPtr s, int backlog);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern IntPtr accept(IntPtr s, IntPtr addr, IntPtr addrlen);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int send(IntPtr s, byte[] buf, int len, int flags);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int recv(IntPtr s, byte[] buf, int len, int flags);

    [DllImport("ws2_32.dll", SetLastError = true)]
    private static extern int closesocket(IntPtr s);

    [DllImport("bthprops.cpl", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr BluetoothFindFirstDevice(ref BLUETOOTH_DEVICE_SEARCH_PARAMS pbtsp, ref BLUETOOTH_DEVICE_INFO pbtdi);

    [DllImport("bthprops.cpl", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool BluetoothFindNextDevice(IntPtr hFind, ref BLUETOOTH_DEVICE_INFO pbtdi);

    [DllImport("bthprops.cpl", SetLastError = true)]
    private static extern bool BluetoothFindDeviceClose(IntPtr hFind);

    private static bool _wsaReady;
    private static void EnsureWsa()
    {
        if (_wsaReady) return;
        _ = WSAStartup(0x0202, out _);
        _wsaReady = true;
    }

    public static List<BluetoothDeviceItem> ListPairedDevices()
    {
        var list = new List<BluetoothDeviceItem>();
        try
        {
            var search = new BLUETOOTH_DEVICE_SEARCH_PARAMS
            {
                dwSize = (uint)Marshal.SizeOf<BLUETOOTH_DEVICE_SEARCH_PARAMS>(),
                fReturnAuthenticated = true,
                fReturnRemembered = true,
                fReturnUnknown = false,
                fReturnConnected = true,
                fIssueInquiry = false,
                cTimeoutMultiplier = 0,
                hRadio = IntPtr.Zero
            };
            var info = new BLUETOOTH_DEVICE_INFO { dwSize = (uint)Marshal.SizeOf<BLUETOOTH_DEVICE_INFO>() };
            IntPtr h = BluetoothFindFirstDevice(ref search, ref info);
            if (h == IntPtr.Zero) return list;
            try
            {
                do
                {
                    string name = string.IsNullOrWhiteSpace(info.szName) ? "Bluetooth Device" : info.szName;
                    list.Add(new BluetoothDeviceItem(name, info.Address, FormatMac(info.Address)));
                    info = new BLUETOOTH_DEVICE_INFO { dwSize = (uint)Marshal.SizeOf<BLUETOOTH_DEVICE_INFO>() };
                } while (BluetoothFindNextDevice(h, ref info));
            }
            finally { BluetoothFindDeviceClose(h); }
        }
        catch { }
        return list;
    }

    public static RfcommStream? ConnectSpp(ulong btAddress)
    {
        EnsureWsa();
        IntPtr s = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
        if (s == IntPtr.Zero || s == new IntPtr(-1)) return null;
        var addr = new SOCKADDR_BTH
        {
            addressFamily = AF_BTH,
            btAddr = btAddress,
            serviceClassId = DacItSppUuid,
            port = 0
        };
        if (connect(s, ref addr, Marshal.SizeOf<SOCKADDR_BTH>()) != 0)
        {
            closesocket(s);
            return null;
        }
        return new RfcommStream(s);
    }

    public static IntPtr? BindRfcommServer()
    {
        EnsureWsa();
        IntPtr s = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
        if (s == IntPtr.Zero || s == new IntPtr(-1)) return null;
        var addr = new SOCKADDR_BTH
        {
            addressFamily = AF_BTH,
            btAddr = 0,
            serviceClassId = DacItSppUuid,
            port = 0xFFFFFFFF // BT_PORT_ANY
        };
        if (bind(s, ref addr, Marshal.SizeOf<SOCKADDR_BTH>()) != 0 || listen(s, 4) != 0)
        {
            closesocket(s);
            return null;
        }
        return s;
    }

    public static RfcommStream? AcceptRfcommClient(IntPtr serverSock)
    {
        IntPtr client = accept(serverSock, IntPtr.Zero, IntPtr.Zero);
        if (client == IntPtr.Zero || client == new IntPtr(-1)) return null;
        return new RfcommStream(client);
    }

    public static void CloseSocket(IntPtr s)
    {
        if (s != IntPtr.Zero && s != new IntPtr(-1)) closesocket(s);
    }

    private static string FormatMac(ulong addr) =>
        $"{(addr >> 40) & 0xFF:X2}:{(addr >> 32) & 0xFF:X2}:{(addr >> 24) & 0xFF:X2}:{(addr >> 16) & 0xFF:X2}:{(addr >> 8) & 0xFF:X2}:{addr & 0xFF:X2}";

    public sealed class RfcommStream : Stream
    {
        private IntPtr _sock;
        public RfcommStream(IntPtr sock) { _sock = sock; }
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => true;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => 0; set => throw new NotSupportedException(); }
        public override void Flush() { }
        public override int Read(byte[] buffer, int offset, int count)
        {
            byte[] tmp = offset == 0 ? buffer : new byte[count];
            int n = recv(_sock, tmp, count, 0);
            if (n <= 0) return 0;
            if (offset != 0) Buffer.BlockCopy(tmp, 0, buffer, offset, n);
            return n;
        }
        public override void Write(byte[] buffer, int offset, int count)
        {
            int sent = 0;
            while (sent < count)
            {
                byte[] chunk = new byte[count - sent];
                Buffer.BlockCopy(buffer, offset + sent, chunk, 0, chunk.Length);
                int n = send(_sock, chunk, chunk.Length, 0);
                if (n <= 0) throw new IOException("Bluetooth RFCOMM write failed");
                sent += n;
            }
        }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        protected override void Dispose(bool disposing)
        {
            if (_sock != IntPtr.Zero)
            {
                closesocket(_sock);
                _sock = IntPtr.Zero;
            }
            base.Dispose(disposing);
        }
    }
}
