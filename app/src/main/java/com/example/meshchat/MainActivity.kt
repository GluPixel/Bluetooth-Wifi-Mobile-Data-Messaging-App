package com.example.meshchat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import mesh.Messenger

/** A dependency-free, polished native interface for MeshChat. */
class MainActivity : Activity() {
    private val bg = Color.rgb(10, 15, 28)
    private val panel = Color.rgb(20, 29, 47)
    private val panel2 = Color.rgb(29, 41, 63)
    private val accent = Color.rgb(92, 123, 255)
    private val muted = Color.rgb(151, 165, 190)
    private lateinit var root: LinearLayout
    private lateinit var header: TextView
    private lateinit var logColumn: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var toSpinner: Spinner
    private lateinit var avatar: ImageView
    private lateinit var chatTab: TextView
    private lateinit var peopleTab: TextView
    private lateinit var contentLabel: TextView
    private var shown: List<Messenger.Peer> = emptyList()
    private var selectedFp: String? = null
    private var loadedAvatarUri: String? = null
    private var avatarLoaded = false
    private var currentTab = "chat"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility = 0
        buildShell()
        if (hasBluetoothPermissions()) startMesh() else requestPermissions(needed(), 1)
    }

    override fun onResume() {
        super.onResume()
        MeshRuntime.ui = { runOnUiThread { refresh() } }
        refresh()
    }
    override fun onPause() { MeshRuntime.ui = null; super.onPause() }

    private fun buildShell() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(18), dp(18), dp(18), dp(12)) }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
        avatar = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(accent, 100); clipToOutline = true
            setOnClickListener { chooseAvatar() }
            contentDescription = "Choose profile picture"
        }
        top.addView(avatar, LinearLayout.LayoutParams(dp(48), dp(48)))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        titles.addView(label("MeshChat", 23f, Color.WHITE, true))
        header = label("Bluetooth mesh messenger", 11f, muted)
        titles.addView(header)
        top.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        val settings = textButton("•••") { showSettings() }
        top.addView(settings)
        root.addView(top)

        val status = label("●  MESH NETWORK", 10f, Color.rgb(105, 224, 174), true).apply { setPadding(0, dp(16), 0, dp(10)) }
        root.addView(status)
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(panel, 16); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        chatTab = tabButton("Messages", "chat")
        peopleTab = tabButton("Nearby & contacts", "people")
        nav.addView(chatTab, LinearLayout.LayoutParams(0, dp(42), 1f))
        nav.addView(peopleTab, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(nav)

        contentLabel = label("YOUR CONVERSATION", 10f, muted, true).apply { setPadding(0, dp(18), 0, dp(10)) }
        root.addView(contentLabel)
        scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        logColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(12)) }
        scroll.addView(logColumn)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val compose = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(panel, 18); setPadding(dp(10), dp(8), dp(10), dp(8)) }
        val toLine = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        toLine.addView(label("TO", 10f, muted, true))
        toSpinner = Spinner(this)
        toLine.addView(toSpinner, LinearLayout.LayoutParams(0, dp(38), 1f))
        compose.addView(toLine)
        val sendLine = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply {
            hint = "Write a message…"; setHintTextColor(muted); setTextColor(Color.WHITE); textSize = 15f
            background = null; setPadding(dp(8), dp(8), dp(8), dp(8)); maxLines = 4
        }
        sendLine.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        val send = textButton("➤") { sendMessage() }.apply { background = rounded(accent, 14); setTextColor(Color.WHITE); textSize = 20f }
        sendLine.addView(send, LinearLayout.LayoutParams(dp(46), dp(42)))
        compose.addView(sendLine)
        root.addView(compose, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL }
        actions.addView(textButton("Keep running") { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) })
        actions.addView(label("  ·  ", 12f, muted))
        actions.addView(textButton("Stop mesh") { stopService(Intent(this@MainActivity, MeshService::class.java)); refresh() })
        root.addView(actions)
        setContentView(root)

        toSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { selectedFp = if (pos == 0) null else shown.getOrNull(pos - 1)?.fingerprint }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        loadAvatar()
    }

    private fun tabButton(title: String, tab: String): TextView = textButton(title) {
        currentTab = tab
        renderContent()
    }.apply { gravity = Gravity.CENTER; textSize = 12f; setTextColor(Color.WHITE); background = rounded(if (currentTab == tab) accent else panel, 12) }

    private fun renderContent() {
        if (::chatTab.isInitialized) {
            chatTab.background = rounded(if (currentTab == "chat") accent else panel, 12)
            peopleTab.background = rounded(if (currentTab == "people") accent else panel, 12)
            contentLabel.text = if (currentTab == "chat") "YOUR CONVERSATION" else "YOUR MESH NETWORK"
        }
        logColumn.removeAllViews()
        if (currentTab == "chat") {
            val lines = MeshRuntime.logLines()
            if (lines.isEmpty()) emptyState("No messages yet", "Nearby MeshChat devices will appear here when discovered.")
            lines.takeLast(160).forEach { line ->
                val isMe = line.startsWith("me ")
                val isSystem = line.startsWith("·")
                val bubble = TextView(this).apply {
                    maxWidth = resources.displayMetrics.widthPixels * 4 / 5
                    text = line; textSize = 13f; setTextColor(if (isSystem) muted else Color.WHITE)
                    setPadding(dp(13), dp(10), dp(13), dp(10)); background = rounded(if (isSystem) bg else if (isMe) Color.rgb(45, 62, 112) else panel2, 14)
                }
                val row = LinearLayout(this).apply { gravity = if (isMe) Gravity.END else Gravity.START; setPadding(0, dp(3), 0, dp(3)); addView(bubble, LinearLayout.LayoutParams(-2, -2)) }
                logColumn.addView(row)
            }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        } else {
            val saved = shown.filter { MeshRuntime.isContactSaved(it.fingerprint) }
            section("SAVED CONTACTS", "${MeshRuntime.savedContacts().size} saved")
            if (saved.isEmpty()) emptyState("No saved contacts", "Find a nearby device below and tap Save contact.")
            saved.forEach { peerCard(it, true) }
            val onlineFingerprints = shown.map { it.fingerprint }.toSet()
            MeshRuntime.savedContacts().filterKeys { it !in onlineFingerprints }.forEach { (fp, name) -> offlineContactCard(fp, name) }
            section("NEARBY DEVICES", "${shown.size} found")
            if (shown.isEmpty()) emptyState("Searching for devices", "Keep Bluetooth enabled and bring another MeshChat phone nearby.")
            shown.forEach { peerCard(it, false) }
        }
    }

    private fun peerCard(peer: Messenger.Peer, saved: Boolean) {
        val name = MeshRuntime.contactName(peer.fingerprint, peer.name)
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(panel, 16); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val circle = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(accent, 100); clipToOutline = true
            val bytes = peer.avatar
            if (bytes != null) try { setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) } catch (_: Exception) { setImageResource(android.R.drawable.sym_def_app_icon) }
            else setImageResource(android.R.drawable.sym_def_app_icon)
        }
        line.addView(circle, LinearLayout.LayoutParams(dp(42), dp(42)))
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
        details.addView(label(name, 15f, Color.WHITE, true))
        details.addView(label(peer.fingerprint, 10f, muted))
        line.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        val action = textButton(if (saved) "Edit" else "Save") { editContact(peer) }.apply { setTextColor(if (saved) Color.WHITE else Color.rgb(140, 166, 255)); background = rounded(panel2, 10) }
        line.addView(action)
        card.addView(line)
        val message = textButton("Message privately") {
            selectedFp = peer.fingerprint
            currentTab = "chat"
            refresh()
            input.requestFocus()
        }.apply { gravity = Gravity.CENTER; setTextColor(Color.rgb(180, 195, 255)); background = rounded(panel2, 10) }
        card.addView(message, LinearLayout.LayoutParams(-1, dp(38)).apply { topMargin = dp(10) })
        logColumn.addView(card)
    }


    private fun offlineContactCard(fingerprint: String, name: String) {
        val card = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; background = rounded(panel, 14); setPadding(dp(13), dp(12), dp(13), dp(12)) }
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        details.addView(label(name, 14f, Color.WHITE, true))
        details.addView(label("$fingerprint  ·  Offline", 10f, muted))
        card.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(textButton("Edit") { editOfflineContact(fingerprint, name) }.apply { background = rounded(panel2, 10) })
        card.addView(textButton("Remove") { MeshRuntime.removeContact(fingerprint); refresh() }.apply { background = rounded(panel2, 10) })
        logColumn.addView(card)
    }

    private fun editOfflineContact(fingerprint: String, currentName: String) {
        val field = EditText(this).apply { setText(currentName); setSingleLine(); hint = "Contact name" }
        AlertDialog.Builder(this).setTitle("Edit saved contact").setView(field)
            .setPositiveButton("Save") { _, _ ->
                val value = field.text.toString().trim()
                if (value.isNotBlank()) MeshRuntime.saveContact(fingerprint, value)
                refresh()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun editContact(peer: Messenger.Peer) {
        val old = MeshRuntime.contactName(peer.fingerprint, peer.name)
        val field = EditText(this).apply { setText(old); setSingleLine(); hint = "Contact name" }
        val builder = AlertDialog.Builder(this).setTitle(if (MeshRuntime.isContactSaved(peer.fingerprint)) "Edit contact" else "Save contact")
            .setView(field).setPositiveButton("Save") { _, _ ->
                val value = field.text.toString().trim()
                if (value.isNotBlank()) MeshRuntime.saveContact(peer.fingerprint, value)
                refresh()
            }.setNegativeButton("Cancel", null)
        if (MeshRuntime.isContactSaved(peer.fingerprint)) builder.setNeutralButton("Remove") { _, _ -> MeshRuntime.removeContact(peer.fingerprint); refresh() }
        builder.show()
    }

    private fun showSettings() {
        val field = EditText(this).apply { setText(MeshRuntime.deviceName()); hint = "Device name"; setSingleLine() }
        AlertDialog.Builder(this).setTitle("Your device")
            .setMessage("Choose the name other MeshChat devices see.")
            .setView(field).setPositiveButton("Save name") { _, _ -> MeshRuntime.renameDevice(field.text.toString()); refresh() }
            .setNeutralButton("Change profile picture") { _, _ -> chooseAvatar() }
            .setNegativeButton("Close", null).show()
    }

    private fun chooseAvatar() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) }
        startActivityForResult(intent, 42)
    }
    @Deprecated("Uses the platform document picker for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK) {
            data?.data?.let { uri ->
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                MeshRuntime.setAvatarUri(uri.toString())
                avatarLoaded = false
                try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val bitmap = BitmapFactory.decodeStream(stream)
                        if (bitmap != null) {
                            val scaled = Bitmap.createScaledBitmap(bitmap, 96, 96, true)
                            var quality = 70
                            var encoded: ByteArray
                            do {
                                val out = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                                encoded = out.toByteArray()
                                quality -= 10
                            } while (encoded.size > 3000 && quality >= 20)
                            if (encoded.size <= 3000) MeshRuntime.setAvatarBytes(encoded)
                            else Toast.makeText(this, "That picture is too large to share", Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (_: Exception) {}
                loadAvatar()
            }
        }
    }
    private fun loadAvatar() {
        val uri = MeshRuntime.avatarUri()
        if (avatarLoaded && loadedAvatarUri == uri) return
        avatarLoaded = true
        loadedAvatarUri = uri
        if (uri != null) try {
            contentResolver.openInputStream(Uri.parse(uri))?.use { stream -> avatar.setImageBitmap(BitmapFactory.decodeStream(stream)) }
        } catch (_: Exception) { avatar.setImageDrawable(null) }
        if (avatar.drawable == null) {
            avatar.setImageDrawable(null); avatar.setBackground(rounded(accent, 100))
            avatar.setImageResource(android.R.drawable.ic_menu_camera); avatar.setColorFilter(Color.WHITE)
        } else { avatar.background = rounded(accent, 100); avatar.clearColorFilter() }
    }

    private fun sendMessage() {
        val value = input.text.toString().trim()
        if (value.isEmpty()) return
        val peer = shown.firstOrNull { it.fingerprint == selectedFp }
        if (peer == null) MeshRuntime.sendPublic(value) else MeshRuntime.sendPrivate(peer, value)
        input.text.clear(); refresh()
    }
    private fun refresh() {
        if (!::header.isInitialized) return
        header.text = if (MeshRuntime.running) "${MeshRuntime.deviceName()}  ·  Connected mesh" else "${MeshRuntime.deviceName()}  ·  Mesh stopped"
        loadAvatar()
        shown = MeshRuntime.peers()
        val previous = selectedFp
        toSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Everyone · public") + shown.map { "🔒 ${MeshRuntime.contactName(it.fingerprint, it.name)}" })
        val index = shown.indexOfFirst { it.fingerprint == previous }
        toSpinner.setSelection(if (index >= 0) index + 1 else 0)
        renderContent()
    }

    private fun section(title: String, detail: String) {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(10)) }
        row.addView(label(title, 10f, muted, true), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label(detail, 10f, muted))
        logColumn.addView(row)
    }
    private fun emptyState(title: String, description: String) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = rounded(panel, 18); setPadding(dp(20), dp(28), dp(20), dp(28)) }
        box.addView(label("◎", 30f, Color.rgb(130, 153, 255), true))
        box.addView(label(title, 15f, Color.WHITE, true))
        box.addView(label(description, 12f, muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) })
        logColumn.addView(box)
    }
    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply { this.text = text; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD }
    private fun textButton(text: String, click: () -> Unit) = TextView(this).apply { this.text = text; textSize = 12f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(dp(12), dp(8), dp(12), dp(8)); isClickable = true; isFocusable = true; setOnClickListener { click() } }
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun setMargins(v: View, l: Int, t: Int, r: Int, b: Int) { (v.layoutParams as? ViewGroup.MarginLayoutParams)?.setMargins(l, t, r, b) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun startMesh() { startForegroundService(Intent(this, MeshService::class.java)) }
    private fun needed(): Array<String> {
        val p = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) { p += Manifest.permission.BLUETOOTH_SCAN; p += Manifest.permission.BLUETOOTH_ADVERTISE; p += Manifest.permission.BLUETOOTH_CONNECT }
        else p += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }
    private fun hasBluetoothPermissions(): Boolean {
        val p = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT) else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return p.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasBluetoothPermissions()) startMesh() else Toast.makeText(this, "Bluetooth permissions are needed for MeshChat", Toast.LENGTH_LONG).show()
    }
}
