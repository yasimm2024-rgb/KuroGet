package com.kuroget.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val errorText = intent.getStringExtra("error") ?: "Unknown crash occurred."

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050505"))
            setPadding(36, 80, 36, 48)
        }

        val copyBtn = Button(this).apply {
            text = "COPY ERROR"
            setBackgroundColor(Color.parseColor("#00E5FF"))
            setTextColor(Color.parseColor("#050505"))
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("KuroGet Crash", errorText))
                Toast.makeText(this@CrashActivity, "Error copied!", Toast.LENGTH_SHORT).show()
            }
        }

        val tv = TextView(this).apply {
            text = "KuroGet Crash Log:\n\n$errorText"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 12f
            setPadding(0, 32, 0, 32)
        }

        val scroll = ScrollView(this).apply {
            addView(tv)
        }

        root.addView(copyBtn)
        root.addView(scroll)
        setContentView(root)
    }
}
