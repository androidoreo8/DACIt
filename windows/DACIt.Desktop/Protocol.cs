using System;
using System.Buffers.Binary;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Text.Json;

namespace DACIt.Desktop;

public static class Protocol
{
    public const int Port = 7345;
    public const int DiscoPort = 7346;
    public const int CmdPort = 7347;

    public const int Magic = 0x44414331;
    public const int MagicFramed = 0x44414332;
    public const int MagicUdp = 0x44414333;

    public const byte PktAudio = 1;
    public const byte PktCmd = 2;

    public const int EncPcm16 = 1;
    public const int EncPcm24 = 2;
    public const int EncPcmFloat = 3;
    public const int EncOpus = 4;
    public const int EncAac = 5;
    public const int EncFlac = 6;
    public const int EncDop64 = 7;

    public const byte CmdPlay = 0x01;
    public const byte CmdPause = 0x02;
    public const byte CmdNext = 0x03;
    public const byte CmdPrev = 0x04;
    public const byte CmdVolUp = 0x05;
    public const byte CmdVolDown = 0x06;
    public const byte CmdShutdown = 0x07;
    public const byte CmdPauseStream = 0x08;
    public const byte CmdResumeStream = 0x09;
    public const byte CmdStatePlaying = 0x0A;
    public const byte CmdStatePaused = 0x0B;
    public const byte CmdStateNoControl = 0x0C;
    public const byte CmdStateNext = 0x0D;
    public const byte CmdStatePrev = 0x0E;
    public const byte CmdSeekFwd = 0x0F;
    public const byte CmdSeekBack = 0x10;
    public const byte CmdSeekEnd = 0x11;

    public const byte CmdExtPrefix = 0xF0;
    public const byte ExtMeta = 0x01;
    public const byte ExtArt = 0x02;
    public const byte ExtSeekPos = 0x03;
    public const byte ExtPing = 0x04;
    public const byte ExtPong = 0x05;
    public const byte ExtSignalPath = 0x06;
    public const byte ExtCapabilities = 0x07;
    public const byte ExtRateNegotiate = 0x08;
    public const byte ExtClockSync = 0x09;

    public const int UdpHeaderSize = 18;
    public const int UdpMaxPcmPayload = 1344;

    public static byte[] BuildStreamHeader(int magic, int sampleRate, int channels, int enc)
    {
        var hdr = new byte[16];
        BinaryPrimitives.WriteInt32BigEndian(hdr.AsSpan(0, 4), magic);
        BinaryPrimitives.WriteInt32BigEndian(hdr.AsSpan(4, 4), sampleRate);
        BinaryPrimitives.WriteInt32BigEndian(hdr.AsSpan(8, 4), channels);
        BinaryPrimitives.WriteInt32BigEndian(hdr.AsSpan(12, 4), enc);
        return hdr;
    }

    public static (int Magic, int SampleRate, int Channels, int Enc) ParseStreamHeader(ReadOnlySpan<byte> hdr16)
    {
        int magic = BinaryPrimitives.ReadInt32BigEndian(hdr16[..4]);
        int sr = Math.Clamp(BinaryPrimitives.ReadInt32BigEndian(hdr16.Slice(4, 4)), 8000, 768000);
        int ch = Math.Clamp(BinaryPrimitives.ReadInt32BigEndian(hdr16.Slice(8, 4)), 1, 2);
        int enc = BinaryPrimitives.ReadInt32BigEndian(hdr16.Slice(12, 4));
        return (magic, sr, ch, enc);
    }

    public static byte[] BuildFramedPacket(byte pktType, ReadOnlySpan<byte> payload)
    {
        var pkt = new byte[5 + payload.Length];
        pkt[0] = pktType;
        BinaryPrimitives.WriteInt32BigEndian(pkt.AsSpan(1, 4), payload.Length);
        payload.CopyTo(pkt.AsSpan(5));
        return pkt;
    }

    public static byte[] BuildExtFrame(byte extType, ReadOnlySpan<byte> payload)
    {
        int len = Math.Min(payload.Length, 262_144);
        var buf = new byte[6 + len];
        buf[0] = CmdExtPrefix;
        buf[1] = extType;
        BinaryPrimitives.WriteInt32BigEndian(buf.AsSpan(2, 4), len);
        payload[..len].CopyTo(buf.AsSpan(6));
        return buf;
    }

    public static string BuildCapabilitiesJson(string os, int maxRateHz, IReadOnlyList<int> rates, bool bitPerfect, string activeOut)
    {
        return JsonSerializer.Serialize(new
        {
            os,
            maxSr = maxRateHz,
            rates,
            bp = bitPerfect,
            uac = false,
            dop = maxRateHz >= 176400,
            @out = activeOut
        });
    }

    public static PeerCapabilities? ParseCapabilitiesJson(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            string os = root.TryGetProperty("os", out var oEl) ? (oEl.GetString() ?? "Android") : "Android";
            int maxSr = root.TryGetProperty("maxSr", out var mEl) ? mEl.GetInt32() : 192000;
            string outLbl = root.TryGetProperty("out", out var outEl) ? (outEl.GetString() ?? "") : "";
            bool bp = root.TryGetProperty("bp", out var bpEl) && bpEl.GetBoolean();
            var rates = new List<int>();
            if (root.TryGetProperty("rates", out var rEl) && rEl.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in rEl.EnumerateArray())
                {
                    if (item.TryGetInt32(out int v) && v is >= 8000 and <= 768000) rates.Add(v);
                }
            }
            if (rates.Count == 0) rates.AddRange([44100, 48000, 88200, 96000, 176400, 192000]);
            return new PeerCapabilities(os, maxSr, rates, bp, outLbl);
        }
        catch
        {
            return null;
        }
    }

    public static byte[] BuildPongFromPing(ReadOnlySpan<byte> pingPayload, long rxOffsetNs = 0)
    {
        if (pingPayload.Length < 8) return Array.Empty<byte>();
        long senderNs = BinaryPrimitives.ReadInt64BigEndian(pingPayload[..8]);
        long rxNs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1_000_000L + rxOffsetNs;
        Span<byte> p = stackalloc byte[16];
        BinaryPrimitives.WriteInt64BigEndian(p[..8], senderNs);
        BinaryPrimitives.WriteInt64BigEndian(p.Slice(8, 8), rxNs);
        return BuildExtFrame(ExtPong, p);
    }

    public static int BytesPerSampleFrame(int enc, int channels) => enc switch
    {
        EncPcm24 or EncDop64 => 3 * channels,
        EncPcmFloat => 4 * channels,
        _ => 2 * channels
    };

    public static void WriteUdpHeader(Span<byte> dst, int streamId, int seq, int sampleRate, int channels, int enc)
    {
        BinaryPrimitives.WriteInt32BigEndian(dst[..4], MagicUdp);
        BinaryPrimitives.WriteInt32BigEndian(dst.Slice(4, 4), streamId);
        BinaryPrimitives.WriteInt32BigEndian(dst.Slice(8, 4), seq);
        BinaryPrimitives.WriteInt32BigEndian(dst.Slice(12, 4), sampleRate);
        dst[16] = (byte)channels;
        dst[17] = (byte)enc;
    }

    public static (int StreamId, int Seq, int Rate, int Channels, int Enc)? ParseUdpHeader(ReadOnlySpan<byte> pkt)
    {
        if (pkt.Length < UdpHeaderSize) return null;
        int magic = BinaryPrimitives.ReadInt32BigEndian(pkt[..4]);
        if (magic != MagicUdp) return null;
        int sid = BinaryPrimitives.ReadInt32BigEndian(pkt.Slice(4, 4));
        int seq = BinaryPrimitives.ReadInt32BigEndian(pkt.Slice(8, 4));
        int sr = Math.Clamp(BinaryPrimitives.ReadInt32BigEndian(pkt.Slice(12, 4)), 8000, 768000);
        int ch = Math.Clamp((int)pkt[16], 1, 2);
        int enc = pkt[17];
        return (sid, seq, sr, ch, enc);
    }

    public static bool ReadFully(Stream s, byte[] buf, int offset, int count)
    {
        int read = 0;
        while (read < count)
        {
            int n = s.Read(buf, offset + read, count - read);
            if (n <= 0) return false;
            read += n;
        }
        return true;
    }
}

public sealed record PeerCapabilities(
    string Os,
    int MaxRateHz,
    IReadOnlyList<int> SupportedRates,
    bool SupportsBitPerfect,
    string ActiveOutLabel
);

public sealed class ControlStreamParser
{
    private readonly Action<byte> _onSingleByte;
    private readonly Action<byte, byte[]> _onExtFrame;
    private int _state;
    private byte _extType;
    private int _extLen;
    private byte[] _payload = Array.Empty<byte>();
    private int _pos;

    public ControlStreamParser(Action<byte> onSingleByte, Action<byte, byte[]> onExtFrame)
    {
        _onSingleByte = onSingleByte;
        _onExtFrame = onExtFrame;
    }

    public void FeedBytes(ReadOnlySpan<byte> data)
    {
        foreach (byte b in data) Feed(b);
    }

    public void Feed(byte b)
    {
        switch (_state)
        {
            case 0:
                if (b == Protocol.CmdExtPrefix) _state = 1;
                else _onSingleByte(b);
                break;
            case 1:
                _extType = b;
                _extLen = 0;
                _state = 2;
                break;
            case 2:
            case 3:
            case 4:
                _extLen = (_extLen << 8) | b;
                _state++;
                break;
            case 5:
                _extLen = (_extLen << 8) | b;
                if (_extLen < 0 || _extLen > 262_144) _state = 0;
                else if (_extLen == 0)
                {
                    _state = 0;
                    _onExtFrame(_extType, Array.Empty<byte>());
                }
                else
                {
                    _payload = new byte[_extLen];
                    _pos = 0;
                    _state = 6;
                }
                break;
            case 6:
                _payload[_pos++] = b;
                if (_pos >= _extLen)
                {
                    var t = _extType;
                    var p = _payload;
                    _payload = Array.Empty<byte>();
                    _state = 0;
                    _onExtFrame(t, p);
                }
                break;
        }
    }
}
