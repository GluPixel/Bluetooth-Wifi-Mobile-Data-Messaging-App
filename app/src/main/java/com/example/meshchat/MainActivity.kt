package com.example.meshchat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*

class MainActivity : Activity() {
    interface Screen {
        val root: View
        fun refresh()
    }

    private lateinit var pal: Pal
    private var screen: Screen? = null
    private val stack = ArrayList<() -> Screen>()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { screen?.refresh(); handler.postDelayed(this, 20_000) }
    }
    private val ctx: Context get() = this
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    // ---------------- lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pal = Ui.pal(this)
        window.statusBarColor = pal.bar
        window.navigationBarColor = pal.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (pal.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        MeshRuntime.init(this)
        Updater.check(this) { runOnUiThread { screen?.refresh() } }
        push { HomeScreen() }
        handleIntent(intent)
        if (hasBluetoothPermissions()) startMesh() else requestPermissions(needed(), 1)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val conv = i?.getStringExtra("conv") ?: return
        i.removeExtra("conv")
        stack.clear()
        push { HomeScreen() }
        push { ChatScreen(conv) }
    }

    override fun onResume() {
        super.onResume()
        MeshRuntime.ui = { runOnUiThread { screen?.refresh() } }
        screen?.refresh()
        handler.postDelayed(ticker, 20_000)
    }

    override fun onPause() {
        MeshRuntime.ui = null
        MeshRuntime.openConv = null
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (stack.size > 1) pop() else super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 7 && resultCode == RESULT_OK && uri != null) {
            val bytes = Ui.avatarFromUri(this, uri)
            if (bytes != null) MeshRuntime.setProfile(MeshRuntime.name, bytes)
            else Toast.makeText(this, "Couldn't read that photo", Toast.LENGTH_SHORT).show()
            screen?.refresh()
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (hasBluetoothPermissions()) startMesh()
        else Toast.makeText(this, "Bluetooth permission is needed to find nearby phones", Toast.LENGTH_LONG).show()
    }

    // ---------------- navigation ----------------

    private fun push(f: () -> Screen) { stack.add(f); show(f()) }

    private fun pop() {
        if (stack.size > 1) { stack.removeAt(stack.size - 1); show(stack[stack.size - 1]()) }
    }

    private fun show(s: Screen) { screen = s; setContentView(s.root); s.refresh() }

    // ---------------- small view helpers ----------------

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun lp(w: Int, h: Int, wt: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, h, wt).apply { setMargins(l, t, r, b) }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        label(text, 15f, if (primary) Color.WHITE else pal.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(13), dp(18), dp(13))
            background = Ui.round(if (primary) pal.accent else pal.field, dp(14).toFloat())
            setOnClickListener { onClick() }
        }

    private fun card(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = Ui.round(pal.surface, dp(18).toFloat())
        for (v in views) addView(v)
    }

    private fun topBar(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(pal.bar)
        setPadding(dp(6), dp(10), dp(16), dp(10))
        addView(label("‹", 32f, pal.accent).apply {
            setPadding(dp(14), 0, dp(14), dp(4))
            setOnClickListener { pop() }
        })
        addView(label(title, 19f, pal.text, true))
    }

    private fun presenceText(p: mesh.Messenger.Peer?): String {
        if (p == null) return ""
        val since = System.currentTimeMillis() - p.lastSeen
        return when {
            p.lastSeen > 0 && since < 180_000 -> "nearby now"
            p.lastSeen > 0 -> "last seen " + Ui.ago(since)
            else -> "not seen yet"
        }
    }

    private fun copyText(clipLabel: String, value: String, toastMsg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(clipLabel, value))
        Toast.makeText(ctx, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private fun showAddContactDialog() {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val nameInput = EditText(ctx).apply {
            hint = "Contact name (optional)"
            setTextColor(pal.text)
            setHintTextColor(pal.sub)
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(24))
        }
        val keyInput = EditText(ctx).apply {
            hint = "Paste contact public key (hex)"
            setTextColor(pal.text)
            setHintTextColor(pal.sub)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            minLines = 3
            maxLines = 5
        }
        box.addView(nameInput, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(10)))
        box.addView(keyInput, lp(MATCH, WRAP))

        AlertDialog.Builder(ctx)
            .setTitle("Add contact")
            .setMessage("Paste another phone's public key from their Profile screen.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val (ok, msg) = MeshRuntime.addContactByPublicKey(
                    keyInput.text.toString(),
                    nameInput.text.toString(),
                )
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                if (ok) screen?.refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------- mesh start / permissions ----------------

    private fun startMesh() { startForegroundService(Intent(this, MeshService::class.java)) }

    private fun needed(): Array<String> {
        val p = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            p += Manifest.permission.BLUETOOTH_SCAN
            p += Manifest.permission.BLUETOOTH_ADVERTISE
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

    // ================= HOME: conversation list =================

    inner class HomeScreen : Screen {
        private val titleTv = label("MeshChat", 26f, pal.text, true)
        private val statusTv = label("", 13f, pal.sub)
        private val addContactBtn = label("+ Add", 14f, pal.accent, true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { showAddContactDialog() }
        }
        private val me = AvatarView(ctx)
        private val list = ListView(ctx)
        private val empty = label(
            "Nobody nearby yet.\nOpen MeshChat on another phone within Bluetooth range, or tap + Add to save a contact.",
            14f, pal.sub,
        )
        private var items: List<MeshRuntime.Convo> = emptyList()
        private val banner: TextView = button("", true) {
            Updater.install(ctx) { runOnUiThread { screen?.refresh() } }
        }

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int): Any = items[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View = row(items[p])
        }

        override val root: View = build()

        private fun build(): View {
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(20), dp(14), dp(16), dp(14))
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleTv); addView(statusTv)
                }
                addView(col, lp(0, WRAP, 1f))
                addView(addContactBtn, lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                addView(me, lp(dp(44), dp(44)))
            }
            me.setOnClickListener { push { ProfileScreen() } }
            list.divider = null
            list.setSelector(android.R.color.transparent)
            list.adapter = listAdapter
            list.setOnItemClickListener { _, _, pos, _ ->
                val key = items[pos].key
                push { ChatScreen(key) }
            }
            empty.gravity = Gravity.CENTER
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(header)
                addView(banner, lp(MATCH, WRAP, 0f, dp(14), dp(10), dp(14), dp(2)))
                addView(empty, lp(MATCH, WRAP, 0f, dp(24), dp(10), dp(24), dp(8)))
                addView(list, lp(MATCH, 0, 1f))
            }
        }

        private fun row(c: MeshRuntime.Convo): View {
            val av = AvatarView(ctx)
            val peer = c.peer
            if (peer == null) av.special("#", pal.accent) else av.set(peer.name, peer.fingerprint, peer.avatar)
            val nearby = peer != null && System.currentTimeMillis() - peer.lastSeen < 180_000

            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(c.title, 17f, pal.text, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (c.saved) addView(label(" ★", 12f, pal.accent))
                if (nearby) addView(label(" ●", 10f, pal.ok))
            }
            val preview = label(c.preview, 14f, if (c.unread > 0) pal.text else pal.sub).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
            val mid = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleRow); addView(preview)
            }
            val right = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                if (c.ts > 0) addView(label(Ui.timeText(c.ts), 12f, if (c.unread > 0) pal.accent else pal.sub))
                if (c.unread > 0) {
                    addView(label(c.unread.toString(), 12f, Color.WHITE, true).apply {
                        gravity = Gravity.CENTER
                        minWidth = dp(22)
                        setPadding(dp(7), dp(2), dp(7), dp(2))
                        background = Ui.round(pal.accent, dp(11).toFloat())
                    }, lp(WRAP, WRAP, 0f, 0, dp(6), 0, 0))
                }
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(12))
                addView(av, lp(dp(52), dp(52), 0f, 0, 0, dp(14), 0))
                addView(mid, lp(0, WRAP, 1f))
                addView(right, lp(WRAP, WRAP, 0f, dp(8), 0, 0, 0))
            }
        }

        override fun refresh() {
            MeshRuntime.openConv = null
            items = MeshRuntime.conversations()
            listAdapter.notifyDataSetChanged()
            me.set(MeshRuntime.name, MeshRuntime.fingerprint(), MeshRuntime.avatar)
            val now = System.currentTimeMillis()
            val reachable = MeshRuntime.peers().count { now - it.lastSeen < 180_000 }
            val links = MeshRuntime.links
            when {
                !MeshRuntime.running -> { statusTv.text = "● Mesh is off"; statusTv.setTextColor(pal.warn) }
                links == 0 -> { statusTv.text = "● Searching for phones…"; statusTv.setTextColor(pal.warn) }
                else -> { statusTv.text = "● $links connected · $reachable reachable"; statusTv.setTextColor(pal.ok) }
            }
            empty.visibility = if (MeshRuntime.peers().isEmpty()) View.VISIBLE else View.GONE
            val upd = Updater.available(ctx)
            banner.visibility = if (upd) View.VISIBLE else View.GONE
            if (upd) banner.text = if (Updater.busy) Updater.status else "⬆  New version available (build ${Updater.latestBuild}). Tap to update"
        }
    }

    // ================= CHAT =================

    inner class ChatScreen(private val conv: String) : Screen {
        private val isPublic = conv == "public"
        private var msgs: List<Msg> = emptyList()
        private val av = AvatarView(ctx)
        private val titleTv = label("", 17f, pal.text, true)
        private val subTv = label("", 12f, pal.sub)
        private val list = ListView(ctx)
        private val input = EditText(ctx)

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = msgs.size
            override fun getItem(p: Int): Any = msgs[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View = bubble(msgs[p])
        }

        override val root: View = build()

        private fun build(): View {
            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(6), dp(8), dp(16), dp(8))
                addView(label("‹", 32f, pal.accent).apply {
                    setPadding(dp(14), 0, dp(10), dp(4))
                    setOnClickListener { pop() }
                })
                addView(av, lp(dp(40), dp(40), 0f, 0, 0, dp(12), 0))
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleTv); addView(subTv)
                }
                addView(col, lp(0, WRAP, 1f))
                if (!isPublic) setOnClickListener { push { PeerScreen(conv) } }
            }
            list.divider = null
            list.setSelector(android.R.color.transparent)
            list.isStackFromBottom = true
            list.transcriptMode = ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            list.adapter = listAdapter
            list.setOnItemLongClickListener { _, _, pos, _ ->
                copyText("message", msgs[pos].text, "Copied")
                true
            }

            input.hint = "Message"
            input.setTextColor(pal.text)
            input.setHintTextColor(pal.sub)
            input.textSize = 16f
            input.maxLines = 4
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            input.filters = arrayOf(InputFilter.LengthFilter(800))
            input.background = Ui.round(pal.field, dp(24).toFloat())
            input.setPadding(dp(18), dp(11), dp(18), dp(11))

            val sendBtn = label("➤", 20f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = Ui.oval(pal.accent)
                setOnClickListener { doSend() }
            }
            val inputRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                addView(input, lp(0, WRAP, 1f, 0, 0, dp(8), 0))
                addView(sendBtn, lp(dp(46), dp(46)))
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(bar)
                addView(list, lp(MATCH, 0, 1f))
                addView(inputRow)
            }
        }

        private fun bubble(m: Msg): View {
            val max = (resources.displayMetrics.widthPixels * 0.72f).toInt()
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(8), dp(13), dp(6))
                background = Ui.round(if (m.mine) pal.mine else pal.them, dp(18).toFloat())
            }
            if (isPublic && !m.mine) {
                col.addView(
                    label(m.author, 12f, Ui.avatarColor(m.afp), true).apply {
                        maxWidth = max
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    lp(WRAP, WRAP, 0f, 0, 0, 0, dp(2)),
                )
            }
            val msgTv = label(m.text, 16f, if (m.mine) pal.mineText else pal.themText).apply {
                maxWidth = max
                setTextIsSelectable(true)
            }
            col.addView(msgTv, lp(WRAP, WRAP))
            val ticks = if (m.mine && m.priv) (if (m.delivered) "  ✓✓" else "  ✓") else ""
            col.addView(
                label(Ui.timeText(m.ts) + ticks, 11f, if (m.mine) 0xCCFFFFFF.toInt() else pal.sub).apply {
                    gravity = Gravity.END
                },
                lp(WRAP, WRAP, 0f, 0, dp(2), 0, 0).apply { gravity = Gravity.END },
            )
            return LinearLayout(ctx).apply {
                layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
                gravity = if (m.mine) Gravity.END else Gravity.START
                setPadding(dp(10), dp(3), dp(10), dp(3))
                addView(col, lp(WRAP, WRAP))
            }
        }

        private fun doSend() {
            val t = input.text.toString().trim()
            if (t.isEmpty()) return
            val ok = if (isPublic) MeshRuntime.sendPublic(t) else MeshRuntime.sendPrivate(conv, t)
            if (ok) input.setText("")
            else Toast.makeText(ctx, "Mesh is off. Turn it on from your profile.", Toast.LENGTH_SHORT).show()
        }

        override fun refresh() {
            MeshRuntime.openConv = conv
            MeshRuntime.markRead(conv)
            msgs = MeshRuntime.messages(conv)
            listAdapter.notifyDataSetChanged()
            if (isPublic) {
                av.special("#", pal.accent)
                titleTv.text = "Public room"
                subTv.text = "Everyone nearby can read this"
            } else {
                val p = MeshRuntime.peer(conv)
                av.set(p?.name ?: "?", conv, p?.avatar)
                titleTv.text = p?.name ?: "Unknown"
                subTv.text = presenceText(p)
            }
        }
    }

    // ================= CONTACT =================

    inner class PeerScreen(private val fp: String) : Screen {
        private val av = AvatarView(ctx)
        private val nameTv = label("", 24f, pal.text, true)
        private val seenTv = label("", 14f, pal.sub)
        private val fpTv = label("", 12f, pal.sub).apply { typeface = Typeface.MONOSPACE }
        private val saveBtn: TextView = button("", false) { toggleSaved() }

        override val root: View = build()

        private fun build(): View {
            nameTv.gravity = Gravity.CENTER
            seenTv.gravity = Gravity.CENTER
            fpTv.gravity = Gravity.CENTER
            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(24), dp(36), dp(24), dp(24))
                addView(av, lp(dp(120), dp(120)))
                addView(nameTv, lp(WRAP, WRAP, 0f, 0, dp(16), 0, 0))
                addView(seenTv, lp(WRAP, WRAP, 0f, 0, dp(4), 0, dp(8)))
                addView(fpTv, lp(WRAP, WRAP, 0f, 0, 0, 0, dp(24)))
                addView(button("Send a message", true) { pop() }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(12)))
                addView(saveBtn, lp(MATCH, WRAP))
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(topBar("Contact"))
                addView(body)
            }
        }

        private fun toggleSaved() {
            val nowSaved = !MeshRuntime.isSaved(fp)
            MeshRuntime.setSaved(fp, nowSaved)
            Toast.makeText(
                ctx,
                if (nowSaved) "Saved to contacts" else "Removed from saved contacts",
                Toast.LENGTH_SHORT,
            ).show()
            refresh()
        }

        override fun refresh() {
            val p = MeshRuntime.peer(fp)
            av.set(p?.name ?: "?", fp, p?.avatar)
            nameTv.text = p?.name ?: "Unknown"
            seenTv.text = presenceText(p)
            fpTv.text = "ID: ${p?.fingerprint ?: fp}"
            saveBtn.text = if (MeshRuntime.isSaved(fp)) "Saved contact (tap to unsave)" else "Save contact"
        }
    }

    // ================= MY PROFILE =================

    inner class ProfileScreen : Screen {
        private val av = AvatarView(ctx)
        private val nameEt = EditText(ctx)
        private val keyTv = label("", 11f, pal.sub).apply { typeface = Typeface.MONOSPACE }
        private val copyKeyBtn: TextView = button("Copy my public key", false) {
            copyText("public_key", MeshRuntime.publicKeyHex(), "Public key copied")
        }
        private val addContactBtn: TextView = button("Add contact by key", false) {
            showAddContactDialog()
        }
        private val meshStatus = label("", 14f, pal.sub)
        private val toggle: TextView = button("", false) { toggleMesh() }
        private val updStatus = label("", 14f, pal.text)
        private val updBtn: TextView = button("Check for updates", false) { onUpdateClick() }
        private val diagTv = label("", 11f, pal.sub).apply { typeface = Typeface.MONOSPACE; visibility = View.GONE }
        private var diagOpen = false
        private val diagBtn: TextView = button("Show connection log", false) {
            diagOpen = !diagOpen
            refresh()
        }

        override val root: View = build()

        private fun build(): View {
            av.setOnClickListener { pickPhoto() }
            nameEt.setText(MeshRuntime.name)
            nameEt.setTextColor(pal.text)
            nameEt.textSize = 18f
            nameEt.setSingleLine(true)
            nameEt.filters = arrayOf(InputFilter.LengthFilter(24))
            nameEt.background = Ui.round(pal.field, dp(14).toFloat())
            nameEt.setPadding(dp(16), dp(12), dp(16), dp(12))

            val photoBlock = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(av, lp(dp(120), dp(120)))
                addView(label("Change photo", 15f, pal.accent, true).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setOnClickListener { pickPhoto() }
                }, lp(WRAP, WRAP, 0f, 0, dp(6), 0, 0))
            }
            val nameCard = card()
            nameCard.addView(label("Your name", 13f, pal.sub, true))
            nameCard.addView(nameEt, lp(MATCH, WRAP, 0f, 0, dp(8), 0, dp(12)))
            nameCard.addView(button("Save", true) { saveName() }, lp(MATCH, WRAP))

            val contactsCard = card()
            contactsCard.addView(label("Contacts & identity", 13f, pal.sub, true))
            contactsCard.addView(keyTv, lp(WRAP, WRAP, 0f, 0, dp(6), 0, dp(12)))
            contactsCard.addView(copyKeyBtn, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(10)))
            contactsCard.addView(addContactBtn, lp(MATCH, WRAP))

            val meshCard = card()
            meshCard.addView(label("Mesh", 13f, pal.sub, true))
            meshCard.addView(meshStatus, lp(WRAP, WRAP, 0f, 0, dp(6), 0, dp(12)))
            meshCard.addView(toggle, lp(MATCH, WRAP))

            val bgCard = card()
            bgCard.addView(label("Keep it running", 13f, pal.sub, true))
            bgCard.addView(
                label(
                    "MeshChat keeps relaying messages with the screen off. If your phone stops it, set MeshChat to \"Unrestricted\" in battery settings.",
                    14f, pal.text,
                ),
                lp(WRAP, WRAP, 0f, 0, dp(6), 0, dp(12)),
            )
            bgCard.addView(button("Open battery settings", false) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }, lp(MATCH, WRAP))

            val updCard = card()
            updCard.addView(label("App updates", 13f, pal.sub, true))
            updCard.addView(label("You have build ${Updater.currentBuild(ctx)}", 14f, pal.sub), lp(WRAP, WRAP, 0f, 0, dp(4), 0, 0))
            updCard.addView(updStatus, lp(WRAP, WRAP, 0f, 0, dp(2), 0, dp(12)))
            updCard.addView(updBtn, lp(MATCH, WRAP))

            val diagCard = card()
            diagCard.addView(label("Connection log", 13f, pal.sub, true))
            diagCard.addView(diagTv, lp(WRAP, WRAP, 0f, 0, dp(6), 0, dp(6)))
            diagCard.addView(diagBtn, lp(MATCH, WRAP, 0f, 0, dp(6), 0, 0))

            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(24), dp(16), dp(32))
                addView(photoBlock, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(24)))
                addView(nameCard, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(14)))
                addView(contactsCard, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(14)))
                addView(meshCard, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(14)))
                addView(bgCard, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(14)))
                addView(updCard, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(14)))
                addView(diagCard, lp(MATCH, WRAP))
            }
            val scroll = ScrollView(ctx).apply { addView(body) }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(topBar("Profile"))
                addView(scroll, lp(MATCH, 0, 1f))
            }
        }

        private fun pickPhoto() {
            val i = Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*" }
            @Suppress("DEPRECATION")
            startActivityForResult(i, 7)
        }

        private fun onUpdateClick() {
            val again = { runOnUiThread { screen?.refresh() } }
            if (Updater.available(ctx)) Updater.install(ctx, again) else Updater.check(ctx, again)
        }

        private fun saveName() {
            val n = nameEt.text.toString().trim()
            if (n.isEmpty()) { Toast.makeText(ctx, "Pick a name first", Toast.LENGTH_SHORT).show(); return }
            MeshRuntime.setProfile(n, MeshRuntime.avatar)
            Toast.makeText(ctx, "Saved", Toast.LENGTH_SHORT).show()
        }

        private fun toggleMesh() {
            if (MeshRuntime.running) stopService(Intent(ctx, MeshService::class.java))
            else if (hasBluetoothPermissions()) startMesh()
            else requestPermissions(needed(), 1)
        }

        override fun refresh() {
            av.set(MeshRuntime.name, MeshRuntime.fingerprint(), MeshRuntime.avatar)
            keyTv.text = "Fingerprint: ${MeshRuntime.fingerprint()}\nKey: ${MeshRuntime.publicKeyHex()}"
            meshStatus.text = when {
                !MeshRuntime.running -> "Off. You can't send or receive."
                MeshRuntime.links == 0 -> "On. Searching for nearby phones…"
                else -> "On. Connected to ${MeshRuntime.links} phone(s)."
            }
            toggle.text = if (MeshRuntime.running) "Stop mesh" else "Start mesh"
            updStatus.text = Updater.status.ifEmpty { "Not checked yet" }
            updBtn.text = if (Updater.available(ctx)) "Install build ${Updater.latestBuild}" else "Check for updates"
            diagTv.visibility = if (diagOpen) View.VISIBLE else View.GONE
            diagBtn.text = if (diagOpen) "Hide connection log" else "Show connection log"
            if (diagOpen) diagTv.text = MeshRuntime.diag()
        }
    }
}