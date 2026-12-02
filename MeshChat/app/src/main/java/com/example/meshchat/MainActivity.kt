package com.example.meshchat

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import java.security.SecureRandom

/** Minimal test screen: open it on two phones with no internet and send messages back and forth. */
class MainActivity : Activity() {
    private lateinit var logView: TextView
    private lateinit var mesh: BleMesh
    private lateinit var myName: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("mesh", MODE_PRIVATE)
        var id = prefs.getString("id", null)
        if (id == null) {
            val r = ByteArray(4); SecureRandom().nextBytes(r)
            id = r.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("id", id).apply()
        }
        myName = id
        val myHash = id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        logView = TextView(this).apply { textSize = 15f }
        val scroll = ScrollView(this).apply { addView(logView) }
        val input = EditText(this).apply { hint = "message" }
        val send = Button(this).apply { text = "Send" }
        val row = LinearLayout(this).apply {
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(send)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 80, 24, 24)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(row)
        }
        setContentView(root)

        mesh = BleMesh(
            this, myHash,
            onMessage = { p -> runOnUiThread { append(String(p.payload)) } },
            onStatus = { s -> runOnUiThread { append("· $s") } },
        )
        send.setOnClickListener {
            val t = input.text.toString()
            if (t.isNotBlank()) {
                mesh.broadcast("$myName: $t".toByteArray())
                append("me: $t")
                input.text.clear()
            }
        }
        append("· your id is $myName")
        if (hasPermissions()) mesh.start() else requestPermissions(needed(), 1)
    }

    private fun needed(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = needed().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (hasPermissions()) mesh.start() else append("· permissions denied, Bluetooth can't start")
    }

    override fun onDestroy() { super.onDestroy(); mesh.stop() }

    private fun append(s: String) { logView.append(s + "\n") }
}
