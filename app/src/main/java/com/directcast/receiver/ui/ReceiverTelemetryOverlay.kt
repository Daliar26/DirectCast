package com.directcast.receiver.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.AttributeSet
import android.widget.TextView
import org.json.JSONObject
import java.util.Locale

class ReceiverTelemetryOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextView(context, attrs) {

    init {
        setTextColor(Color.WHITE)
        setBackgroundColor(0x99000000.toInt())
        typeface = Typeface.MONOSPACE
        textSize = 12f
        setPadding(16, 10, 16, 10)
        text = "FPS: -- | BR: --/-- kbps | RTT: -- ms | DROP: 0"
    }

    fun updateFromJson(jsonString: String) {
        val obj = JSONObject(jsonString)
        val fps = obj.optDouble("fps", 0.0)
        val br = obj.optInt("br", 0)
        val tbr = obj.optInt("tbr", 0)
        val rtt = obj.optLong("rtt", 0L)
        val drop = obj.optLong("drop", 0L)
        val q = obj.optInt("q", 0)

        post {
            text = "FPS: ${"%.1f".format(Locale.US, fps)} | " +
                "BR: $br/$tbr kbps | RTT: ${rtt}ms | DROP: $drop | Q:$q"
        }
    }
}
