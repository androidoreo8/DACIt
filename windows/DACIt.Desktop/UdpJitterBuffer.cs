using System;
using System.Collections.Generic;

namespace DACIt.Desktop;

public enum LatencyProfile
{
    UltraLow,
    AutoAdaptive,
    Safe40ms
}

public readonly record struct JitterBufferStats(
    long ReceivedCount,
    long LostCount,
    long ReorderedCount,
    long ConcealedFrames,
    long FragDropCount,
    float JitterMs,
    float TargetBufferMs,
    float PacketLossPct
);

public readonly record struct ReassembledUdpFrame(
    int Seq,
    byte Flags,
    byte[] Data
)
{
    public bool IsCodecConfig => (Flags & Protocol.UdpFlagCodecConfig) != 0;
}

public readonly record struct EmittedUdpFrame(byte[] Data, bool Concealed);

/// <summary>
/// Reassembles multi-datagram MAGIC_UDP_FRAG frames, handling out-of-order and duplicate
/// fragments and evicting stale incomplete frames on timeout.
/// </summary>
public sealed class UdpFragmentReassembler
{
    private sealed class PendingFrame
    {
        public readonly int FragCount;
        public readonly int TotalLen;
        public readonly byte Flags;
        public readonly long CreatedAtMs;
        public readonly byte[]?[] Parts;
        public int ReceivedParts;

        public PendingFrame(int fragCount, int totalLen, byte flags, long createdAtMs)
        {
            FragCount = fragCount;
            TotalLen = totalLen;
            Flags = flags;
            CreatedAtMs = createdAtMs;
            Parts = new byte[fragCount][];
        }
    }

    private readonly Dictionary<int, PendingFrame> _pending = new();
    private readonly List<int> _order = new();
    private readonly long _timeoutMs;
    private readonly int _maxInFlight;

    public long DroppedFrames { get; private set; }

    public UdpFragmentReassembler(long timeoutMs = 140, int maxInFlight = 32)
    {
        _timeoutMs = timeoutMs;
        _maxInFlight = maxInFlight;
    }

    public ReassembledUdpFrame? Offer(ParsedUdpDatagram pkt, long nowMs)
    {
        EvictExpired(nowMs);
        if (!pkt.IsFragmented)
        {
            return new ReassembledUdpFrame(pkt.Seq, pkt.Flags, pkt.Payload);
        }

        if (!_pending.TryGetValue(pkt.Seq, out var frame))
        {
            while (_pending.Count >= _maxInFlight && _order.Count > 0)
            {
                int oldest = _order[0];
                _order.RemoveAt(0);
                if (_pending.Remove(oldest)) DroppedFrames++;
            }
            frame = new PendingFrame(pkt.FragCount, pkt.TotalFrameLen, pkt.Flags, nowMs);
            _pending[pkt.Seq] = frame;
            _order.Add(pkt.Seq);
        }

        if (frame.FragCount != pkt.FragCount || frame.TotalLen != pkt.TotalFrameLen)
        {
            _pending.Remove(pkt.Seq);
            _order.Remove(pkt.Seq);
            DroppedFrames++;
            return null;
        }

        if (frame.Parts[pkt.FragIdx] == null)
        {
            frame.Parts[pkt.FragIdx] = pkt.Payload;
            frame.ReceivedParts++;
        }

        if (frame.ReceivedParts < frame.FragCount) return null;

        _pending.Remove(pkt.Seq);
        _order.Remove(pkt.Seq);

        var merged = new byte[frame.TotalLen];
        int pos = 0;
        for (int i = 0; i < frame.FragCount; i++)
        {
            var part = frame.Parts[i];
            if (part == null)
            {
                DroppedFrames++;
                return null;
            }
            int copy = Math.Min(part.Length, merged.Length - pos);
            if (copy > 0)
            {
                Buffer.BlockCopy(part, 0, merged, pos, copy);
                pos += copy;
            }
        }
        return new ReassembledUdpFrame(pkt.Seq, frame.Flags, merged);
    }

    public void EvictExpired(long nowMs)
    {
        if (_order.Count == 0) return;
        for (int i = _order.Count - 1; i >= 0; i--)
        {
            int seq = _order[i];
            if (_pending.TryGetValue(seq, out var frame) && nowMs - frame.CreatedAtMs > _timeoutMs)
            {
                _pending.Remove(seq);
                _order.RemoveAt(i);
                DroppedFrames++;
            }
        }
    }

    public void Clear()
    {
        _pending.Clear();
        _order.Clear();
    }
}

/// <summary>
/// Wrap-safe adaptive jitter buffer with RFC 3550-style EWMA jitter estimator and
/// PCM decay packet-loss concealment (PLC).
/// </summary>
public sealed class AdaptiveJitterBuffer
{
    private sealed class SeqComparer : IComparer<int>
    {
        public static readonly SeqComparer Instance = new();
        public int Compare(int x, int y) => Protocol.SeqDiff(x, y);
    }

    private readonly SortedDictionary<int, byte[]> _map = new(SeqComparer.Instance);
    private readonly int _encoding;
    private readonly int _sampleRate;
    private readonly int _channels;
    private readonly int _maxQueueFrames;

    private bool _initialized;
    private int _nextExpectedSeq;
    private int _highestSeenSeq;
    private long _lastArrivalMs = -1;
    private float _lastFrameDurationMs = 10f;
    private float _jitterMs = 2f;
    private long _gapWaitStartMs;
    private int _consecutiveLosses;
    private byte[]? _lastGoodFrame;

    public long ReceivedCount { get; private set; }
    public long LostCount { get; private set; }
    public long ReorderedCount { get; private set; }
    public long ConcealedFrames { get; private set; }
    public int BufferedCount => _map.Count;

    public AdaptiveJitterBuffer(int encoding, int sampleRate, int channels, int maxQueueFrames = 96)
    {
        _encoding = encoding;
        _sampleRate = sampleRate;
        _channels = channels;
        _maxQueueFrames = maxQueueFrames;
    }

    public bool Offer(int seq, byte[] payload, long nowMs)
    {
        if (!_initialized)
        {
            _initialized = true;
            _nextExpectedSeq = seq;
            _highestSeenSeq = seq;
            _lastArrivalMs = nowMs;
            _map[seq] = payload;
            UpdateFrameDuration(payload.Length);
            return true;
        }

        if (_lastArrivalMs >= 0)
        {
            float arrivalDelta = Math.Max(0, nowMs - _lastArrivalMs);
            int seqDelta = Protocol.SeqDiff(seq, _highestSeenSeq);
            float expected = seqDelta > 0 ? seqDelta * _lastFrameDurationMs : _lastFrameDurationMs;
            float d = Math.Min(200f, Math.Abs(arrivalDelta - expected));
            _jitterMs += (d - _jitterMs) / 16f;
        }
        _lastArrivalMs = nowMs;
        UpdateFrameDuration(payload.Length);

        if (Protocol.SeqDiff(seq, _nextExpectedSeq) < 0) return false;
        if (Protocol.SeqDiff(seq, _highestSeenSeq) < 0) ReorderedCount++;
        else _highestSeenSeq = seq;

        _map[seq] = payload;
        while (_map.Count > _maxQueueFrames)
        {
            using var en = _map.GetEnumerator();
            if (!en.MoveNext()) break;
            int dropKey = en.Current.Key;
            _map.Remove(dropKey);
            if (Protocol.SeqDiff(dropKey, _nextExpectedSeq) >= 0)
            {
                _nextExpectedSeq = unchecked(dropKey + 1);
                LostCount++;
            }
        }
        return true;
    }

    public float ComputeTargetBufferMs(LatencyProfile profile) => profile switch
    {
        LatencyProfile.UltraLow => Math.Clamp(_jitterMs * 2f + 6f, 10f, 20f),
        LatencyProfile.Safe40ms => Math.Clamp(Math.Max(40f, _jitterMs * 3f + 10f), 40f, 140f),
        _ => Math.Clamp((float)Math.Ceiling(_jitterMs * 3f + 8f), 12f, 140f)
    };

    public EmittedUdpFrame? PollNext(long nowMs, LatencyProfile profile)
    {
        if (!_initialized) return null;
        float targetMs = ComputeTargetBufferMs(profile);

        if (_map.TryGetValue(_nextExpectedSeq, out var exact))
        {
            _map.Remove(_nextExpectedSeq);
            _nextExpectedSeq = unchecked(_nextExpectedSeq + 1);
            _gapWaitStartMs = 0;
            _consecutiveLosses = 0;
            ReceivedCount++;
            _lastGoodFrame = exact;
            return new EmittedUdpFrame(exact, false);
        }

        if (_map.Count == 0) return null;

        int earliest = 0;
        foreach (var k in _map.Keys) { earliest = k; break; }
        if (Protocol.SeqDiff(earliest, _nextExpectedSeq) < 0)
        {
            _map.Remove(earliest);
            return null;
        }

        if (_gapWaitStartMs == 0) _gapWaitStartMs = nowMs;
        long waited = nowMs - _gapWaitStartMs;
        int depthThreshold = Math.Max(3, (int)(targetMs / Math.Max(4f, _lastFrameDurationMs)) + 1);

        if (waited >= (long)targetMs || _map.Count >= depthThreshold)
        {
            LostCount++;
            _consecutiveLosses++;
            _nextExpectedSeq = unchecked(_nextExpectedSeq + 1);
            _gapWaitStartMs = 0;
            var plc = ConcealPacketLoss();
            if (plc != null)
            {
                ConcealedFrames++;
                return new EmittedUdpFrame(plc, true);
            }
        }
        return null;
    }

    public JitterBufferStats GetStats(LatencyProfile profile, long fragDrops)
    {
        long total = ReceivedCount + LostCount;
        float lossPct = total > 0 ? (LostCount * 100f) / total : 0f;
        return new JitterBufferStats(ReceivedCount, LostCount, ReorderedCount, ConcealedFrames, fragDrops, _jitterMs, ComputeTargetBufferMs(profile), lossPct);
    }

    public void Clear()
    {
        _map.Clear();
        _initialized = false;
        _gapWaitStartMs = 0;
        _consecutiveLosses = 0;
        _lastGoodFrame = null;
    }

    private void UpdateFrameDuration(int payloadLen)
    {
        if (payloadLen <= 0) return;
        int bytesPerSec = _encoding switch
        {
            Protocol.EncPcmFloat => _sampleRate * _channels * 4,
            Protocol.EncPcm24 or Protocol.EncDop64 => _sampleRate * _channels * 3,
            Protocol.EncPcm16 => _sampleRate * _channels * 2,
            _ => 0
        };
        if (bytesPerSec > 0)
        {
            float ms = (payloadLen * 1000f) / bytesPerSec;
            if (ms is >= 1f and <= 100f) _lastFrameDurationMs = _lastFrameDurationMs * 0.8f + ms * 0.2f;
        }
        else
        {
            _lastFrameDurationMs = 20f;
        }
    }

    private byte[]? ConcealPacketLoss()
    {
        if (_encoding is not (Protocol.EncPcm16 or Protocol.EncPcm24 or Protocol.EncPcmFloat)) return null;
        if (_lastGoodFrame == null) return null;
        if (_consecutiveLosses > 6) return new byte[_lastGoodFrame.Length];
        float gain = _consecutiveLosses switch
        {
            1 => 0.65f,
            2 => 0.40f,
            3 => 0.22f,
            _ => 0.10f
        };
        return AttenuatePcm(_lastGoodFrame, _encoding, gain);
    }

    private static byte[] AttenuatePcm(byte[] src, int enc, float gain)
    {
        var dst = new byte[src.Length];
        if (enc == Protocol.EncPcm16)
        {
            for (int i = 0; i + 1 < src.Length; i += 2)
            {
                short s = (short)((src[i] & 0xFF) | (src[i + 1] << 8));
                int v = Math.Clamp((int)(s * gain), -32768, 32767);
                dst[i] = (byte)v;
                dst[i + 1] = (byte)(v >> 8);
            }
        }
        else if (enc == Protocol.EncPcm24)
        {
            for (int i = 0; i + 2 < src.Length; i += 3)
            {
                int s = (src[i] & 0xFF) | ((src[i + 1] & 0xFF) << 8) | ((sbyte)src[i + 2] << 16);
                int v = Math.Clamp((int)(s * gain), -8388608, 8388607);
                dst[i] = (byte)v;
                dst[i + 1] = (byte)(v >> 8);
                dst[i + 2] = (byte)(v >> 16);
            }
        }
        else if (enc == Protocol.EncPcmFloat)
        {
            for (int i = 0; i + 3 < src.Length; i += 4)
            {
                float f = BitConverter.ToSingle(src, i) * gain;
                BitConverter.GetBytes(f).CopyTo(dst, i);
            }
        }
        return dst;
    }
}
