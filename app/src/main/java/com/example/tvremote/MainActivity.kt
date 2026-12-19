package com.example.tvremote

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var tv: TvClient
    private lateinit var status: TextView
    private lateinit var ipField: EditText
    private val io = Executors.newSingleThreadExecutor()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun say(t: String) = runOnUiThread { status.text = t }
    private fun send(code: String) = io.execute { tv.send(code) { say(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("tv", MODE_PRIVATE)
        tv = TvClient(prefs)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(24), dp(12), dp(24))
            setBackgroundColor(Color.parseColor("#101418"))
        }

        ipField = EditText(this).apply {
            hint = "IP التلفزيون مثال 192.168.1.20"
            setText(prefs.getString("ip", ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter { src, _, _, _, _, _ -> src.filter { it.isDigit() || it == '.' } })
            maxLines = 1
        }
        val connectBtn = Button(this).apply {
            text = "اتصال"
            setOnClickListener {
                val ip = ipField.text.toString().trim()
                prefs.edit().putString("ip", ip).apply()
                io.execute { tv.connect(ip) { say(it) } }
            }
        }
        val connRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(ipField, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
            addView(connectBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(connRow)

        status = TextView(this).apply {
            text = "اكتب الـ IP واضغط اتصال"
            setTextColor(Color.LTGRAY)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        root.addView(status)

        root.addView(row(key("Power", "KEY_POWER"), key("Source", "KEY_SOURCE"), key("Mute", "KEY_MUTE")))
        root.addView(row(key("Vol +", "KEY_VOLUP"), key("Home", "KEY_HOME"), key("CH +", "KEY_CHUP")))
        root.addView(row(key("Vol −", "KEY_VOLDOWN"), key("Menu", "KEY_MENU"), key("CH −", "KEY_CHDOWN")))
        root.addView(row(Space(this), key("▲", "KEY_UP"), Space(this)))
        root.addView(row(key("◀", "KEY_LEFT"), key("OK", "KEY_ENTER"), key("▶", "KEY_RIGHT")))
        root.addView(row(Space(this), key("▼", "KEY_DOWN"), Space(this)))
        root.addView(row(key("Back", "KEY_RETURN"), key("Tools", "KEY_TOOLS"), key("Exit", "KEY_EXIT")))
        root.addView(row(key("1", "KEY_1"), key("2", "KEY_2"), key("3", "KEY_3")))
        root.addView(row(key("4", "KEY_4"), key("5", "KEY_5"), key("6", "KEY_6")))
        root.addView(row(key("7", "KEY_7"), key("8", "KEY_8"), key("9", "KEY_9")))
        root.addView(row(Space(this), key("0", "KEY_0"), key("Info", "KEY_INFO")))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#101418"))
            addView(root)
        })

        val savedIp = prefs.getString("ip", "").orEmpty()
        if (savedIp.isNotBlank()) io.execute { tv.connect(savedIp) { say(it) } }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach {
            addView(it, LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        }
    }

    private fun key(label: String, code: String) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            send(code)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.execute { tv.close() }
        io.shutdown()
    }
}
