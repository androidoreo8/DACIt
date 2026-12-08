    private fun handleCommand(cmd: Int) {
        when (cmd) {
            CMD_PLAY -> { Bus.txStatus = "Remote: play → ${MediaControlListener.play()}" }
            CMD_PAUSE -> { Bus.txStatus = "Remote: pause → ${MediaControlListener.pause()}" }
            CMD_NEXT -> { Bus.txStatus = "Remote: next → ${MediaControlListener.next()}" }
            CMD_PREV -> { Bus.txStatus = "Remote: prev → ${MediaControlListener.prev()}" }
            CMD_VOL_UP, CMD_VOL_DOWN -> {
                val am = getSystemService(AudioManager::class.java)
                val dir = if (cmd == CMD_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                Bus.txStatus = "Remote: source volume ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
            }
            else -> Bus.txStatus = "Remote: unknown($cmd)"
        }
    }
