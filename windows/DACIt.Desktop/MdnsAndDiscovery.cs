using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace DACIt.Desktop;

public sealed record DiscoveredPeer(
    string Name,
    string Host,
    PeerCapabilities? Capabilities,
    bool ViaMdns
);

/// <summary>
/// Dual discovery engine for Windows:
/// 1) UDP broadcast/gateway responder & scanner on port 7346 ("DAPDAC?" / "DAPDAC!Name|capJson")
/// 2) Lightweight RFC 6762 multicast DNS (_dacit._tcp.local.) responder + browser on 224.0.0.251:5353
/// </summary>
public sealed class MdnsAndDiscovery : IDisposable
{
    private static readonly IPAddress MdnsAddr = IPAddress.Parse("224.0.0.251");
    private const int MdnsPort = 5353;

    private volatile bool _running;
    private UdpClient? _discoServer;
    private UdpClient? _mdnsSocket;
    private readonly ConcurrentDictionary<string, DiscoveredPeer> _peers = new();
    private string _hostName = Environment.MachineName;
    private Func<string> _capabilitiesJsonFactory = () => Protocol.BuildCapabilitiesJson("Windows", 384000, new[] { 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000 }, false, "Windows WASAPI");

    public event Action<DiscoveredPeer>? PeerDiscovered;

    public IReadOnlyCollection<DiscoveredPeer> CurrentPeers => _peers.Values.ToArray();

    public void StartResponder(string serviceName, Func<string> capJsonFactory)
    {
        _hostName = string.IsNullOrWhiteSpace(serviceName) ? Environment.MachineName : serviceName;
        _capabilitiesJsonFactory = capJsonFactory;
        if (_running) return;
        _running = true;

        ThreadPool.QueueUserWorkItem(_ => UdpResponderLoop());
        ThreadPool.QueueUserWorkItem(_ => MdnsLoop());
    }

    public void ScanOnce(Action<DiscoveredPeer>? onFound = null)
    {
        ThreadPool.QueueUserWorkItem(_ =>
        {
            var targets = new HashSet<IPAddress> { IPAddress.Broadcast };
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                var props = ni.GetIPProperties();
                foreach (var gw in props.GatewayAddresses)
                {
                    if (gw.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(gw.Address))
                        targets.Add(gw.Address);
                }
                foreach (var ua in props.UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    byte[] ip = ua.Address.GetAddressBytes();
                    byte[] mask = ua.IPv4Mask?.GetAddressBytes() ?? new byte[] { 255, 255, 255, 0 };
                    byte[] bcast = new byte[4];
                    for (int i = 0; i < 4; i++) bcast[i] = (byte)(ip[i] | ~mask[i]);
                    targets.Add(new IPAddress(bcast));
                }
            }

            try
            {
                using var udp = new UdpClient { EnableBroadcast = true };
                udp.Client.ReceiveTimeout = 350;
                byte[] query = Encoding.UTF8.GetBytes("DAPDAC?");
                for (int round = 0; round < 3; round++)
                {
                    foreach (var ep in targets)
                    {
                        try { udp.Send(query, query.Length, new IPEndPoint(ep, Protocol.DiscoPort)); } catch { }
                    }
                    long until = Environment.TickCount64 + 550;
                    while (Environment.TickCount64 < until)
                    {
                        try
                        {
                            var remote = new IPEndPoint(IPAddress.Any, 0);
                            byte[] rx = udp.Receive(ref remote);
                            string txt = Encoding.UTF8.GetString(rx);
                            if (!txt.StartsWith("DAPDAC!", StringComparison.Ordinal)) continue;
                            string host = remote.Address.ToString();
                            string raw = txt.Substring(7);
                            int sep = raw.IndexOf('|');
                            string name = sep > 0 ? raw.Substring(0, sep) : raw;
                            if (string.IsNullOrWhiteSpace(name)) name = host;
                            PeerCapabilities? cap = sep > 0 ? Protocol.ParseCapabilitiesJson(raw.Substring(sep + 1)) : null;
                            var peer = new DiscoveredPeer(name, host, cap, ViaMdns: false);
                            _peers[host] = peer;
                            PeerDiscovered?.Invoke(peer);
                            onFound?.Invoke(peer);
                        }
                        catch (SocketException)
                        {
                            break;
                        }
                    }
                }
            }
            catch { }

            try
            {
                SendMdnsPtrQuery();
            }
            catch { }
        });
    }

    public static List<string> GetLocalIpv4Addresses()
    {
        var list = new List<string>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ua.Address))
                {
                    string s = ua.Address.ToString();
                    if (!s.StartsWith("169.254.")) list.Add(s);
                }
            }
        }
        return list;
    }

    private void UdpResponderLoop()
    {
        try
        {
            _discoServer = new UdpClient(Protocol.DiscoPort) { EnableBroadcast = true };
            while (_running)
            {
                var remote = new IPEndPoint(IPAddress.Any, 0);
                byte[] pkt = _discoServer.Receive(ref remote);
                string msg = Encoding.UTF8.GetString(pkt);
                if (msg.StartsWith("DAPDAC?", StringComparison.Ordinal))
                {
                    string reply = $"DAPDAC!{_hostName}|{_capabilitiesJsonFactory()}";
                    byte[] outBytes = Encoding.UTF8.GetBytes(reply);
                    _discoServer.Send(outBytes, outBytes.Length, remote);
                }
            }
        }
        catch { }
    }

    private void MdnsLoop()
    {
        try
        {
            var udp = new UdpClient();
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            udp.Client.Bind(new IPEndPoint(IPAddress.Any, MdnsPort));
            udp.JoinMulticastGroup(MdnsAddr);
            _mdnsSocket = udp;

            while (_running)
            {
                var remote = new IPEndPoint(IPAddress.Any, 0);
                byte[] buf = udp.Receive(ref remote);
                if (buf.Length < 12) continue;
                ushort flags = (ushort)((buf[2] << 8) | buf[3]);
                bool isResponse = (flags & 0x8000) != 0;
                string ascii = Encoding.ASCII.GetString(buf);
                if (!isResponse && ascii.Contains("_dacit", StringComparison.OrdinalIgnoreCase))
                {
                    SendMdnsAnnouncement(remote.Address);
                }
                else if (isResponse && ascii.Contains("maxSr=", StringComparison.Ordinal))
                {
                    string host = remote.Address.ToString();
                    string os = ExtractTxt(ascii, "os=") ?? "Android";
                    int maxSr = int.TryParse(ExtractTxt(ascii, "maxSr="), out int r) ? r : 192000;
                    string lbl = ExtractTxt(ascii, "out=") ?? host;
                    var cap = new PeerCapabilities(os, maxSr, new[] { 44100, 48000, 88200, 96000, 176400, 192000, maxSr }.Distinct().OrderBy(x => x).ToArray(), false, lbl);
                    var peer = new DiscoveredPeer(lbl, host, cap, ViaMdns: true);
                    _peers[host] = peer;
                    PeerDiscovered?.Invoke(peer);
                }
            }
        }
        catch { }
    }

    private void SendMdnsPtrQuery()
    {
        using var udp = _mdnsSocket == null ? new UdpClient() : null;
        var sock = _mdnsSocket ?? udp!;
        // Minimal DNS query for _dacit._tcp.local (PTR=12)
        var ms = new System.IO.MemoryStream();
        ms.Write(new byte[] { 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0 });
        WriteDnsLabel(ms, "_dacit");
        WriteDnsLabel(ms, "_tcp");
        WriteDnsLabel(ms, "local");
        ms.WriteByte(0);
        ms.Write(new byte[] { 0, 12, 0, 1 }); // PTR IN
        byte[] pkt = ms.ToArray();
        sock.Send(pkt, pkt.Length, new IPEndPoint(MdnsAddr, MdnsPort));
    }

    private void SendMdnsAnnouncement(IPAddress? replyIp)
    {
        if (_mdnsSocket == null) return;
        try
        {
            string localIp = GetLocalIpv4Addresses().FirstOrDefault() ?? "127.0.0.1";
            var cap = Protocol.ParseCapabilitiesJson(_capabilitiesJsonFactory());
            int maxSr = cap?.MaxRateHz ?? 384000;
            var txts = new[] { "os=Windows", $"maxSr={maxSr}", $"out={_hostName}" };

            var ms = new System.IO.MemoryStream();
            ms.Write(new byte[] { 0, 0, 0x84, 0x00, 0, 0, 0, 1, 0, 0, 0, 0 });
            WriteDnsLabel(ms, _hostName.Replace(".", "_"));
            WriteDnsLabel(ms, "_dacit");
            WriteDnsLabel(ms, "_tcp");
            WriteDnsLabel(ms, "local");
            ms.WriteByte(0);
            ms.Write(new byte[] { 0, 16, 0, 1, 0, 0, 0, 120 }); // TXT IN TTL 120
            var txtPayload = new System.IO.MemoryStream();
            foreach (var t in txts)
            {
                byte[] tb = Encoding.UTF8.GetBytes(t);
                txtPayload.WriteByte((byte)Math.Min(255, tb.Length));
                txtPayload.Write(tb, 0, Math.Min(255, tb.Length));
            }
            byte[] tp = txtPayload.ToArray();
            ms.WriteByte((byte)(tp.Length >> 8));
            ms.WriteByte((byte)(tp.Length & 0xFF));
            ms.Write(tp, 0, tp.Length);
            byte[] pkt = ms.ToArray();
            _mdnsSocket.Send(pkt, pkt.Length, new IPEndPoint(MdnsAddr, MdnsPort));
            if (replyIp != null)
            {
                // Also notify peer UDP disco listener if unicast
                _ = localIp;
            }
        }
        catch { }
    }

    private static void WriteDnsLabel(System.IO.Stream s, string lbl)
    {
        byte[] b = Encoding.UTF8.GetBytes(lbl);
        s.WriteByte((byte)b.Length);
        s.Write(b, 0, b.Length);
    }

    private static string? ExtractTxt(string ascii, string key)
    {
        int i = ascii.IndexOf(key, StringComparison.Ordinal);
        if (i < 0) return null;
        int start = i + key.Length;
        int end = start;
        while (end < ascii.Length && ascii[end] >= 32 && ascii[end] < 127 && ascii[end] != '\0') end++;
        return end > start ? ascii.Substring(start, end - start) : null;
    }

    public void Dispose()
    {
        _running = false;
        try { _discoServer?.Close(); } catch { }
        try { _mdnsSocket?.Close(); } catch { }
    }
}
