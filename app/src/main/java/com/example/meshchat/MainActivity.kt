package com.example.meshchat

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.*
import mesh.Messenger

class MainActivity : Activity() {
    private lateinit var header: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var toSpinner: Spinner
    private var shown: List<Messenger.Peer> = emptyList()
    private var shownKey = ""
    private var selectedFp: String? = null // null = everyone (public)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        header = TextView(this).apply { textSize = 13f }
        logView = TextView(this).apply { textSize = 15f }
        scroll = ScrollView(this).apply { addView(logView) }
        toSpinner = Spinner(this)
        val input = EditText(this).apply { hint = "message" }
        val send = Button(this).apply { text = "Send" }
        val keep = Button(this).apply { text = "Keep running" }
        val stop = Button(this).apply { text = "Stop" }

        val toRow = LinearLayout(this).apply {
            addView(TextView(context).apply { text = "To: " })
            addView(toSpinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val sendRow = LinearLayout(this).apply {
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(send)
        }
        val btnRow = LinearLayout(this).apply { addView(keep); addView(stop) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 80, 24, 24)
            addView(header)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(toRow); addView(sendRow); addView(btnRow)
        })

        toSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selectedFp = if (pos == 0) null else shown.getOrNull(pos - 1)?.fingerprint
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        send.setOnClickListener {
            val t = input.text.toString()
            if (t.isBlank()) return@setOnClickListener
            val peer = shown.firstOrNull { it.fingerprint == selectedFp }
            if (peer == null) MeshRuntime.sendPublic(t) else MeshRuntime.sendPrivate(peer, t)
            input.text.clear()
        }
        // Battery optimisation is what most often kills background Bluetooth, especially on Oppo/Xiaomi/Samsung.
        keep.setOnClickListener { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        stop.setOnClickListener { stopService(Intent(this, MeshService::class.java)) }

        if (hasBluetoothPermissions()) startMesh() else requestPermissions(needed(), 1)
    }

    override fun onResume() {
        super.onResume()
        MeshRuntime.ui = { runOnUiThread { refresh() } }
        refresh()
    }

    override fun onPause() { MeshRuntime.ui = null; super.onPause() }

    private fun refresh() {
        header.text = MeshRuntime.header()
        logView.text = MeshRuntime.logLines().joinToString("\n")
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        val peers = MeshRuntime.peers()
        val key = peers.joinToString { it.fingerprint + it.name }
        if (key != shownKey) {
            shownKey = key; shown = peers
            toSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                listOf("Everyone (public, not private)") + peers.map { "🔒 $it" })
            val idx = peers.indexOfFirst { it.fingerprint == selectedFp }
            toSpinner.setSelection(if (idx >= 0) idx + 1 else 0)
        }
    }

    private fun startMesh() { startForegroundService(Intent(this, MeshService::class.java)) }

    private fun needed(): Array<String> {
        val p = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            p += Manifest.permission.BLUETOOTH_SCAN; p += Manifest.permission.BLUETOOTH_ADVERTISE
            p += Manifest.permission.BLUETOOTH_CONNECT
        } else p += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }

    private fun hasBluetoothPermissions(): Boolean {
        val bt = if (Build.VERSION.SDK_INT >= 31) listOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        ) else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return bt.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (hasBluetoothPermissions()) startMesh() else logView.append("· permissions denied, Bluetooth can't start\n")
    }
}
