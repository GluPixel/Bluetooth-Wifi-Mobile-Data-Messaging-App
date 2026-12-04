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
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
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
        override fun run() {
            try { screen?.refresh() } catch (_: Throwable) {}
            handler.postDelayed(this, 20_000)
        }
    }
    private val ctx: Context get() = this
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        try {
            setup()
        } catch (t: Throwable) {
            showFatal(t)
        }
    }

    /** Builds the first screen. A failure here shows an error screen instead of closing the app. */
    private fun setup() {
        pal = try { Ui.pal(this) } catch (_: Throwable) {
            Pal(
                bg = 0xFF0E131A.toInt(), bar = 0xFF141B24.toInt(), surface = 0xFF1A2330.toInt(),
                surfaceHigh = 0xFF222D3D.toInt(), field = 0xFF243040.toInt(), text = 0xFFF2F6FA.toInt(),
                sub = 0xFF93A3B8.toInt(), accent = 0xFF38BDF8.toInt(), accentSoft = 0xFF17364A.toInt(),
                mine = 0xFF0284C7.toInt(), mineText = 0xFFFFFFFF.toInt(), them = 0xFF1E293B.toInt(),
                themText = 0xFFF1F5F9.toInt(), ok = 0xFF34D399.toInt(), warn = 0xFFFBBF24.toInt(),
                border = 0xFF2B384A.toInt(), dark = true,
            )
        }
        window.statusBarColor = pal.bar
        window.navigationBarColor = pal.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (pal.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        try {
            MeshRuntime.init(this)
        } catch (_: Throwable) {
            Toast.makeText(this, "Resetting local profile data…", Toast.LENGTH_SHORT).show()
            try {
                getSharedPreferences("mesh", Context.MODE_PRIVATE).edit().clear().apply()
                deleteDatabase("mesh.db")
                MeshRuntime.init(this)
            } catch (_: Throwable) {}
        }

        try {
            Updater.check(this) { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
        } catch (_: Throwable) {}

        push { HomeScreen() }
        handleIntent(intent)
        if (hasBluetoothPermissions()) startMesh() else requestPermissions(needed(), 1)
        showLastCrash()
    }

    private fun showFatal(t: Throwable) {
        CrashLog.record("startup", t)
        val detail = "${t.javaClass.name}: ${t.message}\n" + t.stackTrace.take(6).joinToString("\n") { "  at $it" }
        try {
            setContentView(TextView(this).apply {
                setBackgroundColor(Color.WHITE)
                setTextColor(0xFF0F172A.toInt())
                setPadding(dp(24), dp(48), dp(24), dp(24))
                typeface = Typeface.MONOSPACE
                textSize = 12f
                text = "MeshChat could not start.\n\n$detail"
            })
        } catch (_: Throwable) { }
    }

    private fun showLastCrash() {
        val text = CrashLog.takePending()
        if (text.isEmpty()) return
        try {
            AlertDialog.Builder(this)
                .setTitle("MeshChat closed unexpectedly last time")
                .setMessage(text.lines().take(8).joinToString("\n") + "\n\nThe full details are in Profile > Connection log.")
                .setPositiveButton("OK", null)
                .show()
        } catch (_: Throwable) { }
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
        MeshRuntime.ui = { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
        try { screen?.refresh() } catch (_: Throwable) {}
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
            try { screen?.refresh() } catch (_: Throwable) {}
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (hasBluetoothPermissions()) startMesh()
        else Toast.makeText(this, "Bluetooth permission is needed to find nearby phones", Toast.LENGTH_LONG).show()
    }

    private fun push(f: () -> Screen) { stack.add(f); show(f()) }

    private fun pop() {
        if (stack.size > 1) { stack.removeAt(stack.size - 1); show(stack[stack.size - 1]()) }
    }

    private fun show(s: Screen) {
        screen = s
        setContentView(s.root)
        try { s.refresh() } catch (_: Throwable) {}
    }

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
        background = Ui.round(pal.surface, dp(18).toFloat(), pal.border, dp(1))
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
            p.lastSeen > 0 && since < 180_000 -> "Active nearby"
            p.lastSeen > 0 -> "Last seen " + Ui.ago(since)
            else -> "Saved · Not seen yet"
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
                val (ok, msg) = MeshRuntime.addContactByPublicKey(keyInput.text.toString(), nameInput.text.toString())
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                if (ok) screen?.refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startMesh() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(Intent(this, MeshService::class.java))
            } else {
                startService(Intent(this, MeshService::class.java))
            }
        } catch (_: Throwable) {
            try {
                MeshRuntime.start(this)
            } catch (_: Throwable) {
                Toast.makeText(this, "Couldn't start mesh service right now", Toast.LENGTH_SHORT).show()
            }
        }
    }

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

    // ================= HOME: search, filter chips & conversations =================

    inner class HomeScreen : Screen {
        private var filterMode = 0
        private var searchQuery = ""
        private val titleTv = label("MeshChat", 25f, pal.text, true)
        private val statusTv = label("", 12f, pal.sub)
        private val searchEt = EditText(ctx).apply {
            hint = "Search chats or saved contacts"
            setTextColor(pal.text)
            setHintTextColor(pal.sub)
            textSize = 14f
            setSingleLine(true)
            background = Ui.round(pal.field, dp(20).toFloat())
            setPadding(dp(16), dp(9), dp(16), dp(9))
        }
        private val chipAll = TextView(ctx)
        private val chipUnread = TextView(ctx)
        private val chipSaved = TextView(ctx)
        private val chipNearby = TextView(ctx)
        private val chipArchived = TextView(ctx)
        private val addContactBtn = label("+ Add", 14f, pal.accent, true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { showAddContactDialog() }
        }
        private val me = AvatarView(ctx)
        private val list = ListView(ctx)
        private val empty = label(
            "No matching conversations yet.\nOpen MeshChat nearby or tap + Add to save a contact.",
            14f, pal.sub,
        )
        private var items: List<MeshRuntime.Convo> = emptyList()
        private val banner: TextView = button("", true) {
            Updater.install(ctx) { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
        }

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int): Any = items[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View = row(items[p])
        }

        override val root: View = build()

        private fun styleChip(tv: TextView, text: String, selected: Boolean, onTap: () -> Unit) {
            tv.text = text
            tv.textSize = 13f
            tv.typeface = Typeface.DEFAULT_BOLD
            tv.setTextColor(if (selected) Color.WHITE else pal.text)
            tv.background = Ui.round(if (selected) pal.accent else pal.field, dp(16).toFloat())
            tv.setPadding(dp(14), dp(6), dp(14), dp(6))
            tv.setOnClickListener { onTap() }
        }

        private fun build(): View {
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(20), dp(14), dp(16), dp(10))
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleTv); addView(statusTv)
                }
                addView(col, lp(0, WRAP, 1f))
                addView(addContactBtn, lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                addView(me, lp(dp(42), dp(42)))
            }
            me.setOnClickListener { push { ProfileScreen() } }

            searchEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) {}
            })

            val filterBar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(16), dp(2), dp(16), dp(12))
                addView(chipAll, lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                addView(chipUnread, lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                addView(chipSaved, lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                addView(chipNearby, lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                addView(chipArchived, lp(WRAP, WRAP))
            }
            val filterScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(filterBar)
            }
            filterScroll.setBackgroundColor(pal.bar)

            list.divider = null
            list.setSelector(android.R.color.transparent)
            list.adapter = listAdapter
            list.setOnItemClickListener { _, _, pos, _ ->
                if (pos in items.indices) {
                    val key = items[pos].key
                    push { ChatScreen(key) }
                }
            }
            list.setOnItemLongClickListener { _, _, pos, _ ->
                if (pos in items.indices) showConvoActions(items[pos])
                true
            }
            empty.gravity = Gravity.CENTER

            val searchWrap = LinearLayout(ctx).apply {
                setBackgroundColor(pal.bar)
                setPadding(dp(16), dp(2), dp(16), dp(8))
                addView(searchEt, lp(MATCH, WRAP))
            }

            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(header)
                addView(searchWrap)
                addView(filterScroll)
                addView(banner, lp(MATCH, WRAP, 0f, dp(14), dp(10), dp(14), dp(2)))
                addView(empty, lp(MATCH, WRAP, 0f, dp(24), dp(18), dp(24), dp(8)))
                addView(list, lp(MATCH, 0, 1f))
            }
        }

        private fun showConvoActions(c: MeshRuntime.Convo) {
            if (c.peer == null) return
            val fp = c.key
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), dp(4))
            }
            var dialogRef: AlertDialog? = null
            fun item(text: String, action: () -> Unit) {
                box.addView(button(text, false) {
                    action()
                    dialogRef?.dismiss()
                }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
            }
            item(if (c.pinned) "Unpin" else "Pin to top") { MeshRuntime.setPinned(fp, !c.pinned) }
            item(if (c.muted) "Unmute" else "Mute notifications") { MeshRuntime.setMuted(fp, !c.muted) }
            item(if (c.archived) "Move out of archive" else "Archive") { MeshRuntime.setArchived(fp, !c.archived) }
            item(if (c.saved) "Remove from contacts" else "Save contact") { MeshRuntime.setSaved(fp, !c.saved) }

            dialogRef = AlertDialog.Builder(ctx)
                .setTitle(c.title)
                .setView(box)
                .setNegativeButton("Close", null)
                .show()
        }

        private fun applyFilter() {
            val now = System.currentTimeMillis()
            val all = try { MeshRuntime.conversations() } catch (_: Throwable) { emptyList() }
            items = all.filter { c ->
                val isNearby = c.peer != null && (now - c.peer.lastSeen < 180_000)
                val matchesChip = when (filterMode) {
                    1 -> c.unread > 0 && !c.archived
                    2 -> c.saved && !c.archived
                    3 -> (isNearby || c.key == "public") && !c.archived
                    4 -> c.archived
                    else -> !c.archived
                }
                val matchesSearch = searchQuery.isEmpty() ||
                    c.title.lowercase().contains(searchQuery) ||
                    c.preview.lowercase().contains(searchQuery)
                matchesChip && matchesSearch
            }
            listAdapter.notifyDataSetChanged()
            empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        }

        private fun row(c: MeshRuntime.Convo): View {
            val av = AvatarView(ctx)
            val peer = c.peer
            if (peer == null) av.special("#", pal.accent) else av.set(peer.name, peer.fingerprint, peer.avatar)
            val nearby = peer != null && System.currentTimeMillis() - peer.lastSeen < 180_000

            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(c.title, 16f, pal.text, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (c.saved) addView(label(" ★", 12f, pal.accent))
                if (c.pinned) addView(label(" ↑", 12f, pal.accent))
                if (c.muted) addView(label(" mute", 10f, pal.sub))
                if (c.verified) addView(label(" ✓", 11f, pal.ok))
                if (nearby) addView(label(" ●", 10f, pal.ok))
            }
            val preview = label(c.preview, 14f, if (c.unread > 0) pal.text else pal.sub).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
            val mid = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleRow); addView(preview, lp(MATCH, WRAP, 0f, 0, dp(2), 0, 0))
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
                layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                val cardRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = Ui.round(pal.surface, dp(16).toFloat(), pal.border, dp(1))
                    setPadding(dp(14), dp(11), dp(14), dp(11))
                    addView(av, lp(dp(48), dp(48), 0f, 0, 0, dp(12), 0))
                    addView(mid, lp(0, WRAP, 1f))
                    addView(right, lp(WRAP, WRAP, 0f, dp(8), 0, 0, 0))
                }
                addView(cardRow, lp(MATCH, WRAP))
            }
        }

        override fun refresh() {
            MeshRuntime.openConv = null
            me.set(MeshRuntime.name, MeshRuntime.fingerprint(), MeshRuntime.avatar)
            styleChip(chipAll, "All", filterMode == 0) { filterMode = 0; refresh() }
            styleChip(chipUnread, "Unread", filterMode == 1) { filterMode = 1; refresh() }
            styleChip(chipSaved, "Saved", filterMode == 2) { filterMode = 2; refresh() }
            styleChip(chipNearby, "Nearby", filterMode == 3) { filterMode = 3; refresh() }
            styleChip(chipArchived, "Archived", filterMode == 4) { filterMode = 4; refresh() }

            val now = System.currentTimeMillis()
            val reachable = MeshRuntime.peers().count { now - it.lastSeen < 180_000 }
            val links = MeshRuntime.links
            when {
                !MeshRuntime.running -> { statusTv.text = "● Mesh is off"; statusTv.setTextColor(pal.warn) }
                links == 0 -> { statusTv.text = "● Searching for nearby phones…"; statusTv.setTextColor(pal.warn) }
                else -> { statusTv.text = "● $links links · $reachable nearby"; statusTv.setTextColor(pal.ok) }
            }
            val queued = MeshRuntime.queuedCount()
            if (queued > 0) statusTv.text = statusTv.text.toString() + " · $queued queued"
            applyFilter()
            val upd = try { Updater.available(ctx) } catch (_: Throwable) { false }
            banner.visibility = if (upd) View.VISIBLE else View.GONE
            if (upd) banner.text = if (Updater.busy) Updater.status else "⬆  New version available (build ${Updater.latestBuild}). Tap to update"
        }
    }

    // ================= CHAT: grouped bubbles, replies & reactions =================

    inner class ChatScreen(private val conv: String) : Screen {
        private val isPublic = conv == "public"
        private var msgs: List<Msg> = emptyList()
        private var replyTarget: Msg? = null
        private val av = AvatarView(ctx)
        private val titleTv = label("", 17f, pal.text, true)
        private val subTv = label("", 12f, pal.sub)
        private val list = ListView(ctx)
        private val replyBar = LinearLayout(ctx)
        private val replyLabelTv = label("", 12f, pal.sub)
        private val input = EditText(ctx)
        private val typingTv = label("", 12f, pal.accent).apply {
            setPadding(dp(18), dp(4), dp(18), dp(2))
            setBackgroundColor(pal.bar)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = msgs.size
            override fun getItem(p: Int): Any = msgs[p]
            override fun getItemId(p: Int) = msgs[p].id
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View =
                bubble(msgs.getOrNull(p - 1), msgs[p], msgs.getOrNull(p + 1))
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
                if (pos in msgs.indices) showMessageActions(msgs[pos])
                true
            }

            replyBar.orientation = LinearLayout.HORIZONTAL
            replyBar.gravity = Gravity.CENTER_VERTICAL
            replyBar.setBackgroundColor(pal.surfaceHigh)
            replyBar.setPadding(dp(14), dp(8), dp(14), dp(8))
            replyBar.visibility = View.GONE
            replyBar.addView(replyLabelTv, lp(0, WRAP, 1f, 0, 0, dp(8), 0))
            replyBar.addView(label("✕", 16f, pal.sub, true).apply {
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener { setReplyTarget(null) }
            })

            input.hint = "Message"
            input.setTextColor(pal.text)
            input.setHintTextColor(pal.sub)
            input.textSize = 16f
            input.maxLines = 4
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            input.filters = arrayOf(InputFilter.LengthFilter(800))
            input.background = Ui.round(pal.field, dp(24).toFloat())
            input.setPadding(dp(18), dp(11), dp(18), dp(11))
            if (!isPublic) {
                input.addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        MeshRuntime.noteTyping(conv, s?.toString() ?: "")
                    }
                })
            }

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
                addView(typingTv, lp(MATCH, WRAP))
                addView(replyBar)
                addView(inputRow)
            }
        }

        private fun setReplyTarget(m: Msg?) {
            replyTarget = m
            if (m == null) {
                replyBar.visibility = View.GONE
            } else {
                val who = if (m.mine) "You" else m.author
                replyLabelTv.text = "Replying to $who: ${m.text}"
                replyLabelTv.maxLines = 1
                replyLabelTv.ellipsize = TextUtils.TruncateAt.END
                replyBar.visibility = View.VISIBLE
                input.requestFocus()
            }
        }

        private fun showMessageActions(m: Msg) {
            val quickEmojis = arrayOf("👍", "❤️", "😂", "🔥", "👏", "😮")
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(6))
            }
            val emojiRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            var dialogRef: AlertDialog? = null
            for (em in quickEmojis) {
                val chip = label(em, 22f, pal.text).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener {
                        MeshRuntime.sendReaction(conv, m, em)
                        dialogRef?.dismiss()
                    }
                }
                emojiRow.addView(chip, lp(WRAP, WRAP, 1f))
            }
            container.addView(emojiRow, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(12)))
            container.addView(button("Reply", false) {
                setReplyTarget(m)
                dialogRef?.dismiss()
            }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
            container.addView(button("Copy text", false) {
                copyText("message", m.text, "Copied")
                dialogRef?.dismiss()
            }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
            container.addView(button("Delete message", false) {
                MeshRuntime.deleteMessage(m.id)
                dialogRef?.dismiss()
            }, lp(MATCH, WRAP))

            dialogRef = AlertDialog.Builder(ctx)
                .setTitle("Message actions")
                .setView(container)
                .setNegativeButton("Close", null)
                .show()
        }

        private fun bubble(prev: Msg?, m: Msg, next: Msg?): View {
            val max = (resources.displayMetrics.widthPixels * 0.72f).toInt()
            val samePrev = prev != null && prev.mine == m.mine && prev.afp == m.afp && (m.ts - prev.ts) < 90_000L
            val sameNext = next != null && next.mine == m.mine && next.afp == m.afp && (next.ts - m.ts) < 90_000L

            val bigR = dp(18).toFloat()
            val smallR = dp(5).toFloat()
            val bgColor = if (m.mine) pal.mine else pal.them
            val shape = if (m.mine) {
                Ui.bubbleShape(
                    bgColor,
                    topLeft = bigR,
                    topRight = if (samePrev) smallR else bigR,
                    bottomRight = if (sameNext) smallR else dp(4).toFloat(),
                    bottomLeft = bigR,
                )
            } else {
                Ui.bubbleShape(
                    bgColor,
                    topLeft = if (samePrev) smallR else bigR,
                    topRight = bigR,
                    bottomRight = bigR,
                    bottomLeft = if (sameNext) smallR else dp(4).toFloat(),
                )
            }

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(8), dp(13), dp(6))
                background = shape
                setOnLongClickListener { showMessageActions(m); true }
            }

            if (isPublic && !m.mine && !samePrev) {
                col.addView(
                    label(m.author, 12f, Ui.avatarColor(m.afp), true).apply {
                        maxWidth = max
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    lp(WRAP, WRAP, 0f, 0, 0, 0, dp(2)),
                )
            }

            if (m.replyToText.isNotEmpty()) {
                val quoteBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    background = Ui.round(
                        if (m.mine) 0x33000000.toInt() else pal.field,
                        dp(10).toFloat(),
                    )
                }
                val qColor = if (m.mine) 0xEEFFFFFF.toInt() else pal.accent
                val qBodyColor = if (m.mine) 0xCCFFFFFF.toInt() else pal.sub
                quoteBox.addView(label(m.replyToAuthor.ifEmpty { "Message" }, 11f, qColor, true))
                quoteBox.addView(label(m.replyToText, 12f, qBodyColor).apply {
                    maxWidth = max - dp(24)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                col.addView(quoteBox, lp(WRAP, WRAP, 0f, 0, 0, 0, dp(5)))
            }

            val msgTv = label(m.text, 16f, if (m.mine) pal.mineText else pal.themText).apply {
                maxWidth = max
                setTextIsSelectable(true)
            }
            col.addView(msgTv, lp(WRAP, WRAP))

            val showMeta = !sameNext || m.reactions.isNotEmpty()
            if (showMeta) {
                // Single tick = handed to the mesh; double tick = the peer confirmed arrival.
                // Store-and-forward has no read state, so there is deliberately no read receipt.
                val ticks = if (m.mine && m.priv) when {
                    m.delivered || m.status == "delivered" -> "  ✓✓"
                    m.status == "sent" || m.status == "relayed" -> "  ✓"
                    else -> "  ◌"
                } else ""
                val hopText = if (!m.mine && m.hops >= 0) {
                    if (m.hops == 0) "  · direct"
                    else if (m.hops == 1) "  · 1 relay" else "  · ${m.hops} relays"
                } else ""
                col.addView(
                    label(Ui.timeText(m.ts) + ticks + hopText, 11f, if (m.mine) 0xCCFFFFFF.toInt() else pal.sub).apply {
                        gravity = Gravity.END
                    },
                    lp(WRAP, WRAP, 0f, 0, dp(2), 0, 0).apply { gravity = Gravity.END },
                )
            }

            val stackCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (m.mine) Gravity.END else Gravity.START
                addView(col, lp(WRAP, WRAP))
            }

            if (m.reactions.isNotEmpty()) {
                val rxRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (m.mine) Gravity.END else Gravity.START
                }
                for (chunk in m.reactions.split("|")) {
                    val parts = chunk.split(":", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank()) {
                        val count = parts[1].split(",").count { it.isNotBlank() }.coerceAtLeast(1)
                        val pillText = if (count > 1) "${parts[0]} $count" else parts[0]
                        val pill = label(pillText, 12f, pal.text, true).apply {
                            background = Ui.round(pal.surfaceHigh, dp(12).toFloat(), pal.border, dp(1))
                            setPadding(dp(8), dp(2), dp(8), dp(2))
                            setOnClickListener { MeshRuntime.sendReaction(conv, m, parts[0]) }
                        }
                        rxRow.addView(pill, lp(WRAP, WRAP, 0f, 0, 0, dp(4), 0))
                    }
                }
                stackCol.addView(rxRow, lp(WRAP, WRAP, 0f, 0, dp(3), 0, 0))
            }

            return LinearLayout(ctx).apply {
                layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
                orientation = LinearLayout.HORIZONTAL
                gravity = if (m.mine) Gravity.END else Gravity.START
                val topPad = if (samePrev) dp(2) else dp(8)
                val botPad = if (sameNext) dp(2) else dp(6)
                setPadding(dp(12), topPad, dp(12), botPad)
                addView(stackCol, lp(WRAP, WRAP))
            }
        }

        private fun doSend() {
            val t = input.text.toString().trim()
            if (t.isEmpty()) return
            val target = replyTarget
            val ok = if (isPublic) MeshRuntime.sendPublic(t, target) else MeshRuntime.sendPrivate(conv, t, target)
            if (ok) {
                if (!isPublic) MeshRuntime.stopTyping(conv)
                input.setText("")
                setReplyTarget(null)
            } else {
                Toast.makeText(ctx, "Mesh is off. Turn it on from your profile.", Toast.LENGTH_SHORT).show()
            }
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
                typingTv.visibility = View.GONE
            } else {
                val t = MeshRuntime.typingFor(conv)
                if (t != null) {
                    typingTv.text = if (t.isEmpty()) "typing…" else "typing: $t"
                    typingTv.visibility = View.VISIBLE
                } else {
                    typingTv.visibility = View.GONE
                }
                val p = MeshRuntime.peer(conv)
                av.set(p?.name ?: "?", conv, p?.avatar)
                titleTv.text = p?.name ?: "Unknown"
                var sub = presenceText(p)
                if (MeshRuntime.isVerified(conv)) sub += " · safety number verified"
                if (MeshRuntime.isMuted(conv)) sub += " · muted"
                subTv.text = sub
            }
        }
    }

    // ================= CONTACT =================

    inner class PeerScreen(private val fp: String) : Screen {
        private val av = AvatarView(ctx)
        private val nameTv = label("", 24f, pal.text, true)
        private val seenTv = label("", 14f, pal.sub)
        private val fpTv = label("", 12f, pal.sub).apply { typeface = Typeface.MONOSPACE }
        private val safetyLabel = label("Safety number", 12f, pal.sub, true)
        private val safetyTv = label("", 12f, pal.text).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Ui.round(pal.field, dp(12).toFloat())
        }
        private val safetyHint = label(
            "Compare these digits with the other phone in person. If they match, tap verify. " +
                "If they ever change, treat it as a different identity.",
            12f, pal.sub,
        )
        private val verifyBtn: TextView = button("", false) { toggleVerified() }
        private val saveBtn: TextView = button("", false) { toggleSaved() }
        private val typingBtn: TextView = button("", false) { toggleTyping() }
        private val typingLiveBtn: TextView = button("", false) { toggleTypingLive() }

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
                addView(safetyLabel, lp(WRAP, WRAP, 0f, 0, 0, 0, dp(6)))
                addView(safetyTv, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(6)))
                addView(safetyHint, lp(WRAP, WRAP, 0f, 0, 0, 0, dp(10)))
                addView(verifyBtn, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(12)))
                addView(button("Send a message", true) { pop() }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(12)))
                addView(saveBtn, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(10)))
                addView(typingBtn, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(10)))
                addView(typingLiveBtn, lp(MATCH, WRAP))
                addView(
                    label(
                        "Typing indicators are off by default and are never saved. When on without live text, " +
                            "the other phone only sees \"typing…\".",
                        12f, pal.sub,
                    ),
                    lp(WRAP, WRAP, 0f, 0, 0, 0, dp(12)),
                )
            }
            val scroll = ScrollView(ctx).apply { addView(body) }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(topBar("Contact"))
                addView(scroll, lp(MATCH, 0, 1f))
            }
        }

        private fun toggleSaved() {
            val nowSaved = !MeshRuntime.isSaved(fp)
            MeshRuntime.setSaved(fp, nowSaved)
            Toast.makeText(ctx, if (nowSaved) "Saved to contacts" else "Removed from saved contacts", Toast.LENGTH_SHORT).show()
            refresh()
        }

        private fun toggleTyping() {
            val now = !MeshRuntime.isTypingEnabled(fp)
            MeshRuntime.setTypingEnabled(fp, now)
            Toast.makeText(ctx, if (now) "Typing indicators on for this chat" else "Typing indicators off", Toast.LENGTH_SHORT).show()
            refresh()
        }

        private fun toggleTypingLive() {
            val now = !MeshRuntime.isTypingLive(fp)
            MeshRuntime.setTypingLive(fp, now)
            Toast.makeText(
                ctx,
                if (now) "Live typing text on (the other phone sees what you type)" else "Live typing off (masked)",
                Toast.LENGTH_LONG,
            ).show()
            refresh()
        }

        private fun toggleVerified() {
            val now = !MeshRuntime.isVerified(fp)
            if (now) {
                AlertDialog.Builder(ctx)
                    .setTitle("Mark as verified?")
                    .setMessage("Only do this if the safety number on both phones matches exactly.")
                    .setPositiveButton("They match") { _, _ ->
                        MeshRuntime.setVerified(fp, true)
                        Toast.makeText(ctx, "Contact verified", Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                MeshRuntime.setVerified(fp, false)
                Toast.makeText(ctx, "Verification removed", Toast.LENGTH_SHORT).show()
                refresh()
            }
        }

        override fun refresh() {
            val p = MeshRuntime.peer(fp)
            av.set(p?.name ?: "?", fp, p?.avatar)
            nameTv.text = p?.name ?: "Unknown"
            seenTv.text = presenceText(p)
            fpTv.text = "ID: ${p?.fingerprint ?: fp}"
            val sn = MeshRuntime.safetyNumber(fp)
            safetyTv.text = sn.ifEmpty { "Not available until this contact has been seen" }
            verifyBtn.text = if (MeshRuntime.isVerified(fp)) "Verified (tap to remove)" else "Mark as verified"
            saveBtn.text = if (MeshRuntime.isSaved(fp)) "Saved contact (tap to unsave)" else "Save contact"
            typingBtn.text = if (MeshRuntime.isTypingEnabled(fp)) "Typing indicators: on (tap to turn off)" else "Typing indicators: off (tap to turn on)"
            typingLiveBtn.text = if (MeshRuntime.isTypingLive(fp)) "Live typing text: on (tap to mask)" else "Live typing text: off (masked)"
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
            val again = { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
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