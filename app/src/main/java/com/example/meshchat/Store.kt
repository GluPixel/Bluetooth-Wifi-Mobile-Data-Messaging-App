package com.example.meshchat

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import mesh.Crypto
import mesh.Messenger

class Msg(
    val id: Long,
    val conv: String,
    val mine: Boolean,
    val ts: Long,
    val text: String,
    val priv: Boolean,
    val mid: String?,
    val delivered: Boolean,
    val author: String,
    val afp: String,
    val replyToId: String = "",
    val replyToAuthor: String = "",
    val replyToText: String = "",
    val reactions: String = "",
    val status: String = "",
    val hops: Int = -1,
    val couriers: Int = 0,
    val mediaId: String = "",
    val mediaKind: Int = 0,
    val mediaPath: String = "",
    val mediaDuration: Int = 0,
    val mediaSize: Int = 0,
)

/** A private message waiting for a link or for the peer to come near again. */
class OutboxItem(
    val id: Long,
    val conv: String,
    val fp: String,
    val text: String,
    val replyToId: String,
    val replyToAuthor: String,
    val replyToText: String,
    val created: Long,
    val attempts: Int,
    val nextTry: Long,
    val msgRow: Long,
    val mid: String = "",
    val prov: Boolean = false,
)

class ConvPrefs(
    val saved: Boolean = false,
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val archived: Boolean = false,
    val verified: Boolean = false,
    val typing: Boolean = false,
    val typingLive: Boolean = false,
)

/** Saves chat history, reactions, replies, contacts, per-conversation flags and the retry outbox. */
class Store(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "mesh.db", null, 7) {
    private val cols =
        "_id, conv, mine, ts, text, priv, mid, delivered, author, afp, reply_to_id, reply_to_author, reply_to_text, reactions, status, hops, couriers, media_id, media_kind, media_path, media_duration, media_size"

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS msgs(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "conv TEXT, mine INTEGER, ts INTEGER, text TEXT, priv INTEGER, " +
                "mid TEXT, delivered INTEGER DEFAULT 0, author TEXT, afp TEXT, " +
                "reply_to_id TEXT DEFAULT '', reply_to_author TEXT DEFAULT '', reply_to_text TEXT DEFAULT '', " +
                "reactions TEXT DEFAULT '', read INTEGER DEFAULT 1, status TEXT DEFAULT '', hops INTEGER DEFAULT -1, " +
                "couriers INTEGER DEFAULT 0, media_id TEXT DEFAULT '', media_kind INTEGER DEFAULT 0, " +
                "media_path TEXT DEFAULT '', media_duration INTEGER DEFAULT 0, media_size INTEGER DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS msgs_conv ON msgs(conv)")
        db.execSQL("CREATE INDEX IF NOT EXISTS msgs_mid ON msgs(mid)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS peers(fp TEXT PRIMARY KEY, pub BLOB, name TEXT, avatar BLOB, " +
                "seen INTEGER, saved INTEGER DEFAULT 0, pin INTEGER DEFAULT 0, mute INTEGER DEFAULT 0, " +
                "archived INTEGER DEFAULT 0, verified INTEGER DEFAULT 0, " +
                "typing INTEGER DEFAULT 0, typing_live INTEGER DEFAULT 0, relay TEXT DEFAULT '')"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS outbox(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT, conv TEXT, fp TEXT, text TEXT, " +
                "reply_to_id TEXT DEFAULT '', reply_to_author TEXT DEFAULT '', reply_to_text TEXT DEFAULT '', " +
                "created INTEGER, attempts INTEGER DEFAULT 0, next_try INTEGER DEFAULT 0, msg_row INTEGER DEFAULT -1, " +
                "mid TEXT DEFAULT '', prov INTEGER DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS outbox_fp ON outbox(fp)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
        if (oldVersion < 2) {
            try { db.execSQL("ALTER TABLE peers ADD COLUMN saved INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        if (oldVersion < 3) {
            for (ddl in listOf(
                "ALTER TABLE msgs ADD COLUMN reply_to_id TEXT DEFAULT ''",
                "ALTER TABLE msgs ADD COLUMN reply_to_author TEXT DEFAULT ''",
                "ALTER TABLE msgs ADD COLUMN reply_to_text TEXT DEFAULT ''",
                "ALTER TABLE msgs ADD COLUMN reactions TEXT DEFAULT ''",
            )) {
                try { db.execSQL(ddl) } catch (_: Exception) {}
            }
            try { db.execSQL("CREATE INDEX IF NOT EXISTS msgs_mid ON msgs(mid)") } catch (_: Exception) {}
        }
        if (oldVersion < 4) {
            for (ddl in listOf(
                "ALTER TABLE msgs ADD COLUMN status TEXT DEFAULT ''",
                "ALTER TABLE peers ADD COLUMN pin INTEGER DEFAULT 0",
                "ALTER TABLE peers ADD COLUMN mute INTEGER DEFAULT 0",
                "ALTER TABLE peers ADD COLUMN archived INTEGER DEFAULT 0",
                "ALTER TABLE peers ADD COLUMN verified INTEGER DEFAULT 0",
            )) {
                try { db.execSQL(ddl) } catch (_: Exception) {}
            }
        }
        if (oldVersion < 5) {
            for (ddl in listOf(
                "ALTER TABLE msgs ADD COLUMN hops INTEGER DEFAULT -1",
                "ALTER TABLE peers ADD COLUMN typing INTEGER DEFAULT 0",
                "ALTER TABLE peers ADD COLUMN typing_live INTEGER DEFAULT 0",
            )) {
                try { db.execSQL(ddl) } catch (_: Exception) {}
            }
        }
        if (oldVersion < 6) {
            for (ddl in listOf(
                "ALTER TABLE msgs ADD COLUMN couriers INTEGER DEFAULT 0",
                "ALTER TABLE peers ADD COLUMN relay TEXT DEFAULT ''",
                "ALTER TABLE outbox ADD COLUMN mid TEXT DEFAULT ''",
                "ALTER TABLE outbox ADD COLUMN prov INTEGER DEFAULT 0",
            )) {
                try { db.execSQL(ddl) } catch (_: Exception) {}
            }
        }
        if (oldVersion < 7) {
            for (ddl in listOf(
                "ALTER TABLE msgs ADD COLUMN media_id TEXT DEFAULT ''",
                "ALTER TABLE msgs ADD COLUMN media_kind INTEGER DEFAULT 0",
                "ALTER TABLE msgs ADD COLUMN media_path TEXT DEFAULT ''",
                "ALTER TABLE msgs ADD COLUMN media_duration INTEGER DEFAULT 0",
                "ALTER TABLE msgs ADD COLUMN media_size INTEGER DEFAULT 0",
            )) {
                try { db.execSQL(ddl) } catch (_: Exception) {}
            }
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    private fun read(c: Cursor): Msg? {
        return try {
            Msg(
                id = c.getLong(0),
                conv = if (c.isNull(1)) "" else (c.getString(1) ?: ""),
                mine = c.getInt(2) == 1,
                ts = c.getLong(3),
                text = if (c.isNull(4)) "" else (c.getString(4) ?: ""),
                priv = c.getInt(5) == 1,
                mid = if (c.isNull(6)) null else c.getString(6),
                delivered = c.getInt(7) == 1,
                author = if (c.isNull(8)) "" else (c.getString(8) ?: ""),
                afp = if (c.isNull(9)) "" else (c.getString(9) ?: ""),
                replyToId = if (c.isNull(10)) "" else (c.getString(10) ?: ""),
                replyToAuthor = if (c.isNull(11)) "" else (c.getString(11) ?: ""),
                replyToText = if (c.isNull(12)) "" else (c.getString(12) ?: ""),
                reactions = if (c.isNull(13)) "" else (c.getString(13) ?: ""),
                status = if (c.isNull(14)) "" else (c.getString(14) ?: ""),
                hops = if (c.isNull(15)) -1 else c.getInt(15),
                couriers = if (c.isNull(16)) 0 else c.getInt(16),
                mediaId = if (c.isNull(17)) "" else (c.getString(17) ?: ""),
                mediaKind = if (c.isNull(18)) 0 else c.getInt(18),
                mediaPath = if (c.isNull(19)) "" else (c.getString(19) ?: ""),
                mediaDuration = if (c.isNull(20)) 0 else c.getInt(20),
                mediaSize = if (c.isNull(21)) 0 else c.getInt(21),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun addMsg(
        conv: String,
        mine: Boolean,
        ts: Long,
        text: String,
        priv: Boolean,
        mid: String?,
        author: String,
        afp: String,
        read: Boolean,
        replyToId: String = "",
        replyToAuthor: String = "",
        replyToText: String = "",
        status: String = "",
        hops: Int = -1,
        mediaId: String = "",
        mediaKind: Int = 0,
        mediaPath: String = "",
        mediaDuration: Int = 0,
        mediaSize: Int = 0,
    ): Long {
        return try {
            val v = ContentValues().apply {
                put("conv", conv)
                put("mine", if (mine) 1 else 0)
                put("ts", ts)
                put("text", text)
                put("priv", if (priv) 1 else 0)
                put("mid", mid)
                put("author", author)
                put("afp", afp)
                put("reply_to_id", replyToId)
                put("reply_to_author", replyToAuthor)
                put("reply_to_text", replyToText)
                put("reactions", "")
                put("read", if (read) 1 else 0)
                put("status", status)
                put("hops", hops)
                put("media_id", mediaId)
                put("media_kind", mediaKind)
                put("media_path", mediaPath)
                put("media_duration", mediaDuration)
                put("media_size", mediaSize)
            }
            writableDatabase.insert("msgs", null, v)
        } catch (_: Exception) {
            -1L
        }
    }

    fun deleteMsg(msgRowId: Long) {
        try {
            writableDatabase.delete("msgs", "_id=?", arrayOf(msgRowId.toString()))
        } catch (_: Exception) {
        }
    }

    fun setStatus(rowId: Long, status: String) {
        try { writableDatabase.execSQL("UPDATE msgs SET status=? WHERE _id=?", arrayOf<Any>(status, rowId)) } catch (_: Exception) {}
    }

    fun setMid(rowId: Long, mid: String) {
        try { writableDatabase.execSQL("UPDATE msgs SET mid=? WHERE _id=?", arrayOf<Any>(mid, rowId)) } catch (_: Exception) {}
    }

    /** How many relays are carrying this outgoing message. */
    fun setCouriers(mid: String, couriers: Int) {
        try {
            writableDatabase.execSQL("UPDATE msgs SET couriers=? WHERE mid=? AND mine=1", arrayOf<Any>(couriers, mid))
        } catch (_: Exception) {}
    }

    fun toggleReaction(targetMid: String?, fallbackRowId: Long, emoji: String, reactorFp: String) {
        if (emoji.isBlank()) return
        try {
            val row = if (!targetMid.isNullOrBlank()) {
                readableDatabase.rawQuery(
                    "SELECT _id, reactions FROM msgs WHERE mid=? ORDER BY _id DESC LIMIT 1",
                    arrayOf(targetMid),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) to (if (c.isNull(1)) "" else (c.getString(1) ?: "")) else null }
            } else {
                readableDatabase.rawQuery(
                    "SELECT _id, reactions FROM msgs WHERE _id=? LIMIT 1",
                    arrayOf(fallbackRowId.toString()),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) to (if (c.isNull(1)) "" else (c.getString(1) ?: "")) else null }
            } ?: return

            val (rowId, raw) = row
            val entries = LinkedHashMap<String, LinkedHashSet<String>>()
            if (raw.isNotBlank()) {
                for (chunk in raw.split("|")) {
                    val parts = chunk.split(":", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank()) {
                        val actors = LinkedHashSet<String>()
                        if (parts[1].isNotBlank()) actors.addAll(parts[1].split(",").filter { it.isNotBlank() })
                        entries[parts[0]] = actors
                    }
                }
            }
            val actors = entries.getOrPut(emoji) { LinkedHashSet() }
            if (!actors.add(reactorFp)) {
                actors.remove(reactorFp)
                if (actors.isEmpty()) entries.remove(emoji)
            }
            val serialized = entries.entries.joinToString("|") { (em, set) ->
                "$em:${set.joinToString(",")}"
            }
            writableDatabase.execSQL("UPDATE msgs SET reactions=? WHERE _id=?", arrayOf<Any>(serialized, rowId))
        } catch (_: Exception) {
        }
    }

    fun markDelivered(mid: String) {
        try {
            writableDatabase.execSQL(
                "UPDATE msgs SET delivered=1, status='delivered' WHERE mid=? AND mine=1",
                arrayOf<Any>(mid),
            )
        } catch (_: Exception) {
        }
    }

    fun messages(conv: String): List<Msg> {
        val out = ArrayList<Msg>()
        try {
            readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE conv=? ORDER BY _id DESC LIMIT 300", arrayOf(conv))
                .use { c ->
                    while (c.moveToNext()) {
                        read(c)?.let { out.add(it) }
                    }
                }
        } catch (_: Exception) {
        }
        out.reverse()
        return out
    }

    fun lastMessage(conv: String): Msg? {
        return try {
            readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE conv=? ORDER BY _id DESC LIMIT 1", arrayOf(conv))
                .use { c -> if (c.moveToFirst()) read(c) else null }
        } catch (_: Exception) {
            null
        }
    }

    fun unread(conv: String): Int {
        return try {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM msgs WHERE conv=? AND read=0 AND mine=0", arrayOf(conv))
                .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
    }

    fun markRead(conv: String) {
        try {
            writableDatabase.execSQL("UPDATE msgs SET read=1 WHERE conv=? AND read=0", arrayOf<Any>(conv))
        } catch (_: Exception) {
        }
    }

    fun isSaved(fp: String): Boolean {
        return try {
            readableDatabase.rawQuery("SELECT saved FROM peers WHERE fp=? LIMIT 1", arrayOf(fp)).use { c ->
                if (c.moveToFirst()) c.getInt(0) == 1 else false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun setSaved(fp: String, saved: Boolean) = setPeerFlag(fp, "saved", if (saved) 1 else 0)
    fun setPinned(fp: String, v: Boolean) = setPeerFlag(fp, "pin", if (v) 1 else 0)
    fun setMuted(fp: String, v: Boolean) = setPeerFlag(fp, "mute", if (v) 1 else 0)
    fun setArchived(fp: String, v: Boolean) = setPeerFlag(fp, "archived", if (v) 1 else 0)
    fun setVerified(fp: String, v: Boolean) = setPeerFlag(fp, "verified", if (v) 1 else 0)
    fun setTyping(fp: String, v: Boolean) = setPeerFlag(fp, "typing", if (v) 1 else 0)
    fun setTypingLive(fp: String, v: Boolean) = setPeerFlag(fp, "typing_live", if (v) 1 else 0)

    private fun setPeerFlag(fp: String, col: String, value: Int) {
        try {
            val v = ContentValues().apply { put(col, value) }
            val n = writableDatabase.update("peers", v, "fp=?", arrayOf(fp))
            if (n == 0) {
                val ins = ContentValues().apply { put("fp", fp); put(col, value) }
                writableDatabase.insertWithOnConflict("peers", null, ins, SQLiteDatabase.CONFLICT_IGNORE)
            }
        } catch (_: Exception) {
        }
    }

    /** Reads per-peer flags in a single query. */
    fun convPrefs(fp: String): ConvPrefs {
        return try {
            readableDatabase.rawQuery(
                "SELECT saved, pin, mute, archived, verified, typing, typing_live FROM peers WHERE fp=? LIMIT 1",
                arrayOf(fp),
            ).use { c ->
                if (!c.moveToFirst()) return ConvPrefs()
                ConvPrefs(
                    c.getInt(0) == 1, c.getInt(1) == 1, c.getInt(2) == 1, c.getInt(3) == 1,
                    c.getInt(4) == 1, c.getInt(5) == 1, c.getInt(6) == 1,
                )
            }
        } catch (_: Exception) {
            ConvPrefs()
        }
    }

    fun savedFingerprints(): Set<String> {
        val out = LinkedHashSet<String>()
        try {
            readableDatabase.rawQuery("SELECT fp FROM peers WHERE saved=1", null).use { c ->
                while (c.moveToNext()) {
                    val fp = if (c.isNull(0)) null else c.getString(0)
                    if (!fp.isNullOrEmpty()) out.add(fp)
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Phones that have only a short-lived key are never stored: their key expires in 15 minutes. */
    fun savePeer(p: Messenger.Peer, savedOverride: Boolean? = null, relay: String? = null) {
        if (p.pub == null || p.pub.size != Crypto.PUB_LEN || p.provisional) return
        try {
            val flags = convPrefs(p.fingerprint)
            val keepSaved = savedOverride ?: flags.saved
            val v = ContentValues().apply {
                put("fp", p.fingerprint)
                put("pub", p.pub)
                put("name", p.name)
                put("avatar", p.avatar)
                put("seen", p.lastSeen)
                if (relay != null) put("relay", relay)
                put("saved", if (keepSaved) 1 else 0)
                put("pin", if (flags.pinned) 1 else 0)
                put("mute", if (flags.muted) 1 else 0)
                put("archived", if (flags.archived) 1 else 0)
                put("verified", if (flags.verified) 1 else 0)
                put("typing", if (flags.typing) 1 else 0)
                put("typing_live", if (flags.typingLive) 1 else 0)
            }
            writableDatabase.insertWithOnConflict("peers", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {
        }
    }

    fun peerRelay(fp: String): String {
        return try {
            readableDatabase.rawQuery("SELECT relay FROM peers WHERE fp=? LIMIT 1", arrayOf(fp)).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) ?: "" else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    /** A first-contact chat moves from the short-lived key to the contact's real identity. */
    fun rekeyConv(oldFp: String, newFp: String) {
        try {
            writableDatabase.execSQL("UPDATE msgs SET conv=? WHERE conv=?", arrayOf<Any>(newFp, oldFp))
            writableDatabase.execSQL("UPDATE outbox SET conv=?, fp=? WHERE fp=?", arrayOf<Any>(newFp, newFp, oldFp))
            writableDatabase.delete("peers", "fp=?", arrayOf(oldFp))
        } catch (_: Exception) {}
    }

    fun loadPeers(): List<Messenger.Peer> {
        val out = ArrayList<Messenger.Peer>()
        try {
            readableDatabase.rawQuery("SELECT pub, name, avatar, seen FROM peers", null).use { c ->
                while (c.moveToNext()) {
                    val pub = if (c.isNull(0)) null else c.getBlob(0)
                    if (pub == null || pub.size != Crypto.PUB_LEN) continue
                    val peerName = if (c.isNull(1)) "unknown" else (c.getString(1) ?: "unknown")
                    val av = if (c.isNull(2)) null else c.getBlob(2)
                    val seen = if (c.isNull(3)) 0L else c.getLong(3)
                    out.add(Messenger.Peer(pub, peerName, av, seen))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    // ---- persistent outbox ----

    fun outboxCount(fp: String): Int {
        return try {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox WHERE fp=?", arrayOf(fp))
                .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
    }

    fun outboxTotal(): Int {
        return try {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox", null)
                .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
    }

    fun outboxEnqueue(
        conv: String,
        fp: String,
        text: String,
        replyToId: String,
        replyToAuthor: String,
        replyToText: String,
        created: Long,
        msgRow: Long,
        mid: String = "",
        prov: Boolean = false,
    ): Long {
        return try {
            val v = ContentValues().apply {
                put("conv", conv)
                put("fp", fp)
                put("text", text)
                put("reply_to_id", replyToId)
                put("reply_to_author", replyToAuthor)
                put("reply_to_text", replyToText)
                put("created", created)
                put("attempts", 0)
                put("next_try", created)
                put("msg_row", msgRow)
                put("mid", mid)
                put("prov", if (prov) 1 else 0)
            }
            writableDatabase.insert("outbox", null, v)
        } catch (_: Exception) {
            -1L
        }
    }

    /** First-contact messages cannot outlive the short-lived key they were sealed to. */
    fun outboxPurge(cutoff: Long) {
        try { writableDatabase.execSQL("DELETE FROM outbox WHERE prov=1 AND created<?", arrayOf<Any>(cutoff)) } catch (_: Exception) {}
    }

    fun outboxDue(now: Long, limit: Int = 20): List<OutboxItem> {
        val out = ArrayList<OutboxItem>()
        try {
            readableDatabase.rawQuery(
                "SELECT _id, conv, fp, text, reply_to_id, reply_to_author, reply_to_text, created, attempts, next_try, msg_row, mid, prov " +
                    "FROM outbox WHERE next_try<=? ORDER BY _id ASC LIMIT ?",
                arrayOf(now.toString(), limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        OutboxItem(
                            id = c.getLong(0),
                            conv = if (c.isNull(1)) "" else (c.getString(1) ?: ""),
                            fp = if (c.isNull(2)) "" else (c.getString(2) ?: ""),
                            text = if (c.isNull(3)) "" else (c.getString(3) ?: ""),
                            replyToId = if (c.isNull(4)) "" else (c.getString(4) ?: ""),
                            replyToAuthor = if (c.isNull(5)) "" else (c.getString(5) ?: ""),
                            replyToText = if (c.isNull(6)) "" else (c.getString(6) ?: ""),
                            created = if (c.isNull(7)) 0L else c.getLong(7),
                            attempts = if (c.isNull(8)) 0 else c.getInt(8),
                            nextTry = if (c.isNull(9)) 0L else c.getLong(9),
                            msgRow = if (c.isNull(10)) -1L else c.getLong(10),
                            mid = if (c.isNull(11)) "" else (c.getString(11) ?: ""),
                            prov = !c.isNull(12) && c.getInt(12) == 1,
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun outboxReschedule(id: Long, attempts: Int, now: Long) {
        val delay = minOf(2_000L * (1L shl minOf(attempts, 6)), 300_000L)
        try {
            writableDatabase.execSQL(
                "UPDATE outbox SET attempts=?, next_try=? WHERE _id=?",
                arrayOf<Any>(attempts + 1, now + delay, id),
            )
        } catch (_: Exception) {
        }
    }

    fun outboxDone(id: Long) {
        try { writableDatabase.delete("outbox", "_id=?", arrayOf(id.toString())) } catch (_: Exception) {}
    }
}
