using System;
using System.Buffers.Binary;

namespace DACIt.Desktop;

/// <summary>
/// Handles compressed stream framing ([len:4][payload], negative len = CSD-0 config)
/// and codec capability reporting for DACIt.Desktop (zero-NuGet build).
/// </summary>
public sealed class CompressedCodecState
{
    public int Encoding { get; }
    public int SampleRate { get; }
    public int Channels { get; }
    public byte[]? CachedCsd0 { get; private set; }
    public bool WarnedUnsupported { get; set; }

    public CompressedCodecState(int encoding, int sampleRate, int channels)
    {
        Encoding = encoding;
        SampleRate = sampleRate;
        Channels = channels;
    }

    public static string CodecName(int enc) => enc switch
    {
        Protocol.EncOpus => "Opus",
        Protocol.EncAac => "AAC-LC",
        Protocol.EncFlac => "FLAC",
        Protocol.EncPcmFloat => "32-bit Float PCM",
        Protocol.EncPcm24 => "24-bit PCM",
        Protocol.EncDop64 => "DSD64 DoP",
        _ => "16-bit PCM"
    };

    public static bool IsCompressed(int enc) =>
        enc is Protocol.EncOpus or Protocol.EncAac or Protocol.EncFlac;

    public void UpdateCsd0(byte[] csd)
    {
        if (csd.Length > 0) CachedCsd0 = csd;
    }

    public bool TryParseFramedPacket(ReadOnlySpan<byte> buf, out bool isConfig, out ReadOnlySpan<byte> payload)
    {
        isConfig = false;
        payload = default;
        if (buf.Length < 4) return false;
        int len = BinaryPrimitives.ReadInt32BigEndian(buf[..4]);
        if (len == 0) return false;
        if (len < 0)
        {
            int cfgLen = -len;
            if (cfgLen > buf.Length - 4) return false;
            isConfig = true;
            payload = buf.Slice(4, cfgLen);
            UpdateCsd0(payload.ToArray());
            return true;
        }
        if (len > buf.Length - 4 || len > 131_072) return false;
        payload = buf.Slice(4, len);
        return true;
    }

    public string UnsupportedMessage() =>
        $"{CodecName(Encoding)} compressed stream received (CSD-0 {(CachedCsd0 != null ? $"{CachedCsd0.Length} B cached" : "pending")}). " +
        "This zero-dependency Windows build decodes raw PCM directly — switch source codec to PCM 16-bit for playback on Windows.";
}
