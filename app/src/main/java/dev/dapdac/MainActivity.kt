    private fun play(d: DataInputStream, rate: Int, ch: Int) {
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = 2 * ch
        val burst = rate / 100
        val chunk = burst * frame
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)

        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min * 4, chunk * 16))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        val minFrames = maxOf(min / frame, 1)
        val lowLatency = Bus.lowLatency
        var targetFrames = if (lowLatency) minFrames else maxOf(minFrames * 2, burst * 3)
        if (targetFrames > t.bufferCapacityInFrames) targetFrames = t.bufferCapacityInFrames
        t.setBufferSizeInFrames(targetFrames)

        fun latencyMs(): Int = (t.bufferSizeInFrames.toLong() * 1000 / rate).toInt()

        Bus.rxStatus = "Playing: $rate Hz, $ch ch · buffer ${latencyMs()} ms" + if (lowLatency) " · low-latency" else ""

        val buf = ByteArray(chunk)
        var lastUnder = 0
        var goodStreak = 0
        var drops = 0
        var shrinkAfter = 500
        try {
            t.write(ByteArray(chunk * 2), 0, chunk * 2)
            t.play()
            while (true) {
                var got = 0
                while (got < chunk) {
                    val n = d.read(buf, got, chunk - got)
                    if (n < 0) return
                    got += n
                }
                while (avail(d) > chunk * 20) { d.skipBytes(chunk); drops++ }
                t.write(buf, 0, chunk)

                val co = commandOut
                if (co != null) {
                    while (true) {
                        val cmd = commandQueue.poll() ?: break
                        try {
                            co.write(cmd)
                            co.flush()
                            Bus.rxStatus = "Command sent: $cmd"
                        } catch (t2: Throwable) {
                            Bus.rxStatus = "Command failed: ${t2.javaClass.simpleName}: ${t2.message ?: "no message"}"
                            commandOut = null
                            break
                        }
                    }
                } else if (commandQueue.isNotEmpty()) {
                    val n = commandQueue.size
                    commandQueue.clear()
                    Bus.rxStatus = "Commands unavailable on this transport ($n dropped)."
                }

                if (lowLatency) {
                    // Track underrun count for display only; never grow the buffer.
                    val u = t.underrunCount
                    if (u != lastUnder) {
                        lastUnder = u
                        Bus.rxStatus = "Playing: $rate Hz, $ch ch · buffer ${latencyMs()} ms · low-latency · underruns $u · drops $drops"
                    }
                } else {
                    val u = t.underrunCount
                    if (u != lastUnder) {
                        lastUnder = u
                        goodStreak = 0
                        shrinkAfter = minOf(shrinkAfter * 2, 6000)
                        val current = t.bufferSizeInFrames
                        val grown = minOf(current + burst * 2, t.bufferCapacityInFrames)
                        if (grown > current) t.setBufferSizeInFrames(grown)
                        Bus.rxStatus = "Playing: $rate Hz, $ch ch · buffer ${latencyMs()} ms · underruns $lastUnder · drops $drops (grew)"
                    } else if (++goodStreak > shrinkAfter) {
                        goodStreak = 0
                        val current = t.bufferSizeInFrames
                        val smaller = maxOf(current - burst, minFrames)
                        if (smaller < current) {
                            t.setBufferSizeInFrames(smaller)
                            Bus.rxStatus = "Playing: $rate Hz, $ch ch · buffer ${latencyMs()} ms · underruns $lastUnder · drops $drops"
                        }
                    }
                }
            }
        } catch (e: java.io.EOFException) {
        } finally { t.stop(); t.release() }
    }
