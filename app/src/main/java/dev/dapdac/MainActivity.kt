package dev.dapdac

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.*

class MainActivity : Activity() {
    private lateinit var ip: EditText

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
        ip = EditText(this).apply { setText("192.168.42.129"); hint = "DAP IP address" }
        fun btn(t: String, a: () -> Unit) = Button(this).apply { text = t; setOnClickListener { a() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48)
            addView(TextView(context).apply { text = "ON THE DAP (acts as the DAC):" })
            addView(btn("Start receiver") { startForegroundService(Intent(context, ReceiverService::class.java)) })
            addView(btn("Stop receiver") { stopService(Intent(context, ReceiverService::class.java)) })
            addView(TextView(context).apply { text = "\nON THE SOURCE PHONE:" })
            addView(ip)
            addView(btn("Start sending") {
                startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 7)
            })
            addView(btn("Stop sending") { stopService(Intent(context, SenderService::class.java)) })
        })
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (req == 7 && res == RESULT_OK) startForegroundService(
            Intent(this, SenderService::class.java)
                .putExtra("host", ip.text.toString().trim()).putExtra("code", res).putExtra("data", data))
    }
}
