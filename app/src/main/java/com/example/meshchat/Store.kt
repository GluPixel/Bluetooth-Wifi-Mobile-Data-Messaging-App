package com.example.meshchat

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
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
)

/** Saves chat history, reactions, replies, and contacts in SQLite. */
class Store(ctx: Context) : SQLiteOpenHelper(ctx, "mesh.db", null, 3) {
    private val cols = "_id, conv, mine, ts, text, priv, mid, delivered, author, afp, reply_to_id, reply_to_author, reply_to_text, reactions"

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE msgs(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "conv TEXT, mine INTEGER, ts INTEGER, text TEXT, priv INTEGER, " +
                "mid TEXT, delivered INTEGER DEFAULT 0, author TEXT, afp TEXT, " +
                "reply_to_id TEXT DEFAULT '', reply_to_author TEXT DEFAULT '', reply_to_text TEXT DEFAULT '', " +
                "reactions TEXT DEFAULT '', read INTEGER DEFAULT 1)"
        )
        db.execSQL("CREATE INDEX msgs_conv ON msgs(conv)")
        db.execSQL("CREATE INDEX msgs_mid ON msgs(mid)")
        db.execSQL("CREATE TABLE peers(fp TEXT PRIMARY KEY, pub BLOB, name TEXT, avatar BLOB, seen INTEGER, saved INTEGER DEFAULT 0)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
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
    }

    private fun read(c: Cursor) = Msg(
        id = c.getLong(0),
        conv = c.getString(1) ?: "",
        mine = c.getInt(2) == 1,
        ts = c.getLong(3),
        text = c.getString(4) ?: "",
        priv = c.getInt(5) == 1,
        mid = c.getString(6),
        delivered = c.getInt(7) == 1,
        author = c.getString(8) ?: "",
        afp = c.getString(9) ?: "",
        replyToId = c.getString(10) ?: "",
        replyToAuthor = c.getString(11) ?: "",
        replyToText = c.getString(12) ?: "",
        reactions = c.getString(13) ?: "",
    )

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
    ): Long {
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
        }
        return writableDatabase.insert("msgs", null, v)
    }

    fun deleteMsg(msgRowId: Long) {
        writableDatabase.delete("msgs", "_id=?", arrayOf(msgRowId.toString()))
    }

    fun toggleReaction(targetMid: String?, fallbackRowId: Long, emoji: String, reactorFp: String) {
        if (emoji.isBlank()) return
        val row = if (!targetMid.isNullOrBlank()) {
            readableDatabase.rawQuery(
                "SELECT _id, reactions FROM msgs WHERE mid=? ORDER BY _id DESC LIMIT 1",
                arrayOf(targetMid),
            ).use { c -> if (c.moveToFirst()) c.getLong(0) to (c.getString(1) ?: "") else null }
        } else {
            readableDatabase.rawQuery(
                "SELECT _id, reactions FROM msgs WHERE _id=? LIMIT 1",
                arrayOf(fallbackRowId.toString()),
            ).use { c -> if (c.moveToFirst()) c.getLong(0) to (c.getString(1) ?: "") else null }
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
    }

    fun markDelivered(mid: String) {
        writableDatabase.execSQL("UPDATE msgs SET delivered=1 WHERE mid=? AND mine=1", arrayOf<Any>(mid))
    }

    fun messages(conv: String): List<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE conv=? ORDER BY _id DESC LIMIT 300", arrayOf(conv))
            .use { c -> while (c.moveToNext()) out.add(read(c)) }
        out.reverse()
        return out
    }

    fun lastMessage(conv: String): Msg? {
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE conv=? ORDER BY _id DESC LIMIT 1", arrayOf(conv))
            .use { c -> return if (c.moveToFirst()) read(c) else null }
    }

    fun unread(conv: String): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM msgs WHERE conv=? AND read=0 AND mine=0", arrayOf(conv))
            .use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun markRead(conv: String) {
        writableDatabase.execSQL("UPDATE msgs SET read=1 WHERE conv=? AND read=0", arrayOf<Any>(conv))
    }

    fun isSaved(fp: String): Boolean {
        readableDatabase.rawQuery("SELECT saved FROM peers WHERE fp=? LIMIT 1", arrayOf(fp)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) == 1 else false
        }
    }

    fun setSaved(fp: String, saved: Boolean) {
        writableDatabase.execSQL("UPDATE peers SET saved=? WHERE fp=?", arrayOf<Any>(if (saved) 1 else 0, fp))
    }

    fun savedFingerprints(): Set<String> {
        val out = LinkedHashSet<String>()
        readableDatabase.rawQuery("SELECT fp FROM peers WHERE saved=1", null).use { c ->
            while (c.moveToNext()) {
                val fp = c.getString(0)
                if (!fp.isNullOrEmpty()) out.add(fp)
            }
        }
        return out
    }

    fun savePeer(p: Messenger.Peer, savedOverride: Boolean? = null) {
        val existingSaved = savedOverride ?: isSaved(p.fingerprint)
        val v = ContentValues().apply {
            put("fp", p.fingerprint)
            put("pub", p.pub)
            put("name", p.name)
            put("avatar", p.avatar)
            put("seen", p.lastSeen)
            put("saved", if (existingSaved) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("peers", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadPeers(): List<Messenger.Peer> {
        val out = ArrayList<Messenger.Peer>()
        readableDatabase.rawQuery("SELECT pub, name, avatar, seen FROM peers", null).use { c ->
            while (c.moveToNext()) out.add(Messenger.Peer(c.getBlob(0), c.getString(1), c.getBlob(2), c.getLong(3)))
        }
        return out
    }
}