package app.commandcenter.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

data class Convo(val id: Long, val title: String, val ts: Long)
data class MsgRow(val id: Long, val convo: Long, val role: String, val text: String, val model: String, val via: String, val ts: Long)
data class Mem(val id: Long, val text: String, val ts: Long)
data class Item(
    val id: Long, val kind: String, val title: String, val body: String, val due: Long, val priority: Int,
    val done: Boolean, val recur: String, val streak: Int, val progress: Int, val last: Long, val notified: Boolean, val ts: Long
)
data class Card(val id: Long, val topic: String, val q: String, val a: String, val known: Int, val seen: Int)
data class Act(val id: Long, val ts: Long, val actor: String, val action: String, val detail: String, val status: String)
data class DocRow(val id: Long, val name: String, val uri: String, val category: String, val ts: Long, val chars: Int)
data class Chunk(val docId: Long, val docName: String, val body: String)
data class Source(val id: Long, val ts: Long, val query: String, val title: String, val url: String)
data class Auto(val id: Long, val name: String, val condition: String, val kind: String, val payload: String, val enabled: Boolean, val lastRun: Long)

private fun Cursor.s(i: Int) = getString(i) ?: ""
private inline fun <T> Cursor.mapAll(f: (Cursor) -> T): List<T> { val out = ArrayList<T>(); use { while (moveToNext()) out.add(f(this)) }; return out }

/** SQLite store. Sensitive text columns (messages, memory, notes, task titles/bodies) are AES-GCM encrypted at field level. */
object Db {
    private lateinit var h: Helper
    fun init(ctx: Context) { h = Helper(ctx.applicationContext) }
    private val w: SQLiteDatabase get() = h.writableDatabase

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "cc.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE convos(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT, ts INTEGER)")
            db.execSQL("CREATE TABLE msgs(id INTEGER PRIMARY KEY AUTOINCREMENT, convo INTEGER, role TEXT, text TEXT, model TEXT, via TEXT, ts INTEGER)")
            db.execSQL("CREATE INDEX msgs_convo ON msgs(convo)")
            db.execSQL("CREATE TABLE memory(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, ts INTEGER)")
            db.execSQL("CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT, title TEXT, body TEXT, due INTEGER, priority INTEGER, done INTEGER, recur TEXT, streak INTEGER, progress INTEGER, last INTEGER, notified INTEGER, ts INTEGER)")
            db.execSQL("CREATE TABLE cards(id INTEGER PRIMARY KEY AUTOINCREMENT, topic TEXT, q TEXT, a TEXT, known INTEGER, seen INTEGER)")
            db.execSQL("CREATE TABLE activity(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, actor TEXT, action TEXT, detail TEXT, status TEXT)")
            db.execSQL("CREATE TABLE usage(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, provider TEXT, inChars INTEGER, outChars INTEGER, ok INTEGER)")
            db.execSQL("CREATE TABLE docs(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, uri TEXT UNIQUE, category TEXT, ts INTEGER, chars INTEGER)")
            db.execSQL("CREATE VIRTUAL TABLE chunks USING fts4(docid_ref, body)")
            db.execSQL("CREATE TABLE sources(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, query TEXT, title TEXT, url TEXT)")
            db.execSQL("CREATE TABLE autos(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, cond TEXT, kind TEXT, payload TEXT, enabled INTEGER, lastRun INTEGER)")
        }
        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
    }

    private fun now() = System.currentTimeMillis()

    // ----- conversations -----
    fun newConvo(title: String): Long = w.insert("convos", null, ContentValues().apply { put("title", Crypto.enc(title)); put("ts", now()) })
    fun convos(): List<Convo> = w.rawQuery("SELECT id,title,ts FROM convos ORDER BY ts DESC LIMIT 100", null).mapAll { Convo(it.getLong(0), Crypto.dec(it.s(1)), it.getLong(2)) }
    fun touchConvo(id: Long) { w.execSQL("UPDATE convos SET ts=? WHERE id=?", arrayOf(now(), id)) }
    fun deleteConvo(id: Long) { w.delete("msgs", "convo=?", arrayOf("$id")); w.delete("convos", "id=?", arrayOf("$id")) }
    fun addMsg(convo: Long, role: String, text: String, model: String = "", via: String = "text"): Long {
        touchConvo(convo)
        return w.insert("msgs", null, ContentValues().apply {
            put("convo", convo); put("role", role); put("text", Crypto.enc(text)); put("model", model); put("via", via); put("ts", now())
        })
    }
    fun updateMsg(id: Long, text: String, model: String) { w.update("msgs", ContentValues().apply { put("text", Crypto.enc(text)); put("model", model) }, "id=?", arrayOf("$id")) }
    fun deleteMsg(id: Long) { w.delete("msgs", "id=?", arrayOf("$id")) }
    fun msgs(convo: Long): List<MsgRow> = w.rawQuery("SELECT id,convo,role,text,model,via,ts FROM msgs WHERE convo=? ORDER BY id", arrayOf("$convo"))
        .mapAll { MsgRow(it.getLong(0), it.getLong(1), it.s(2), Crypto.dec(it.s(3)), it.s(4), it.s(5), it.getLong(6)) }
    fun voiceHistory(): List<MsgRow> = w.rawQuery("SELECT id,convo,role,text,model,via,ts FROM msgs WHERE via='voice' ORDER BY id DESC LIMIT 100", null)
        .mapAll { MsgRow(it.getLong(0), it.getLong(1), it.s(2), Crypto.dec(it.s(3)), it.s(4), it.s(5), it.getLong(6)) }

    // ----- long-term memory (explicitly saved only) -----
    fun addMemory(text: String): Long = w.insert("memory", null, ContentValues().apply { put("text", Crypto.enc(text)); put("ts", now()) })
    fun memories(): List<Mem> = w.rawQuery("SELECT id,text,ts FROM memory ORDER BY ts DESC", null).mapAll { Mem(it.getLong(0), Crypto.dec(it.s(1)), it.getLong(2)) }
    fun updateMemory(id: Long, text: String) { w.update("memory", ContentValues().apply { put("text", Crypto.enc(text)) }, "id=?", arrayOf("$id")) }
    fun deleteMemory(id: Long) { w.delete("memory", "id=?", arrayOf("$id")) }
    fun searchMemory(q: String, limit: Int = 3): List<Mem> {
        val toks = tokens(q); if (toks.isEmpty()) return emptyList()
        return memories().map { m -> m to toks.count { m.text.contains(it, ignoreCase = true) } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    // ----- items: task / reminder / habit / goal / note / shopping / report / summary / template -----
    private fun item(c: Cursor) = Item(c.getLong(0), c.s(1), Crypto.dec(c.s(2)), Crypto.dec(c.s(3)), c.getLong(4), c.getInt(5), c.getInt(6) == 1, c.s(7), c.getInt(8), c.getInt(9), c.getLong(10), c.getInt(11) == 1, c.getLong(12))
    private const val ICOLS = "id,kind,title,body,due,priority,done,recur,streak,progress,last,notified,ts"

    fun addItem(kind: String, title: String, body: String = "", due: Long = 0, priority: Int = 1, recur: String = ""): Long =
        w.insert("items", null, ContentValues().apply {
            put("kind", kind); put("title", Crypto.enc(title)); put("body", Crypto.enc(body)); put("due", due); put("priority", priority)
            put("done", 0); put("recur", recur); put("streak", 0); put("progress", 0); put("last", 0); put("notified", 0); put("ts", now())
        })
    fun items(kind: String): List<Item> = w.rawQuery("SELECT $ICOLS FROM items WHERE kind=? ORDER BY done, CASE WHEN due=0 THEN 9e18 ELSE due END, priority DESC, id DESC", arrayOf(kind)).mapAll { item(it) }
    fun item(id: Long): Item? = w.rawQuery("SELECT $ICOLS FROM items WHERE id=?", arrayOf("$id")).mapAll { item(it) }.firstOrNull()
    fun openTasks(): List<Item> = w.rawQuery("SELECT $ICOLS FROM items WHERE kind IN ('task','reminder') AND done=0 ORDER BY CASE WHEN due=0 THEN 9e18 ELSE due END", null).mapAll { item(it) }
    fun overdueUnnotified(): List<Item> = w.rawQuery("SELECT $ICOLS FROM items WHERE kind IN ('task','reminder') AND done=0 AND notified=0 AND due>0", null).mapAll { item(it) }
    fun updateItem(id: Long, title: String, body: String) { w.update("items", ContentValues().apply { put("title", Crypto.enc(title)); put("body", Crypto.enc(body)) }, "id=?", arrayOf("$id")) }
    fun setProgress(id: Long, p: Int) { w.execSQL("UPDATE items SET progress=? WHERE id=?", arrayOf(p.coerceIn(0, 100), id)) }
    fun setItemDue(id: Long, due: Long, notified: Boolean) { w.execSQL("UPDATE items SET due=?, notified=? WHERE id=?", arrayOf(due, if (notified) 1 else 0, id)) }
    fun markNotified(id: Long) { w.execSQL("UPDATE items SET notified=1 WHERE id=?", arrayOf(id)) }
    fun deleteItem(id: Long) { w.delete("items", "id=?", arrayOf("$id")) }
    fun toggleDone(it: Item) {
        if (it.kind == "habit") { habitDone(it); return }
        if (!it.done && it.recur.isNotEmpty() && it.due > 0) {
            setItemDue(it.id, advance(it.due, it.recur), false); return          // recurring task: roll to next occurrence
        }
        w.execSQL("UPDATE items SET done=? WHERE id=?", arrayOf(if (it.done) 0 else 1, it.id))
    }
    fun advance(due: Long, recur: String): Long {
        val c = Calendar.getInstance().apply { timeInMillis = due }
        while (c.timeInMillis <= now()) when (recur) { "daily" -> c.add(Calendar.DAY_OF_YEAR, 1); "weekly" -> c.add(Calendar.WEEK_OF_YEAR, 1); else -> c.add(Calendar.MONTH, 1) }
        return c.timeInMillis
    }
    private fun sameDay(a: Long, b: Long): Boolean { val x = Calendar.getInstance().apply { timeInMillis = a }; val y = Calendar.getInstance().apply { timeInMillis = b }; return x.get(Calendar.YEAR) == y.get(Calendar.YEAR) && x.get(Calendar.DAY_OF_YEAR) == y.get(Calendar.DAY_OF_YEAR) }
    fun habitDoneToday(it: Item) = it.last > 0 && sameDay(it.last, now())
    private fun habitDone(it: Item) {
        if (habitDoneToday(it)) { w.execSQL("UPDATE items SET last=0, streak=MAX(streak-1,0) WHERE id=?", arrayOf(it.id)); return }
        val yesterday = now() - 86_400_000L
        val streak = if (it.last > 0 && sameDay(it.last, yesterday)) it.streak + 1 else 1
        w.execSQL("UPDATE items SET last=?, streak=? WHERE id=?", arrayOf(now(), streak, it.id))
    }

    // ----- flashcards -----
    fun addCard(topic: String, q: String, a: String) { w.insert("cards", null, ContentValues().apply { put("topic", topic); put("q", q); put("a", a); put("known", 0); put("seen", 0) }) }
    fun cards(): List<Card> = w.rawQuery("SELECT id,topic,q,a,known,seen FROM cards ORDER BY known*1.0/(seen+1), id DESC", null).mapAll { Card(it.getLong(0), it.s(1), it.s(2), it.s(3), it.getInt(4), it.getInt(5)) }
    fun markCard(id: Long, known: Boolean) { w.execSQL("UPDATE cards SET seen=seen+1, known=known+? WHERE id=?", arrayOf(if (known) 1 else 0, id)) }
    fun deleteCard(id: Long) { w.delete("cards", "id=?", arrayOf("$id")) }

    // ----- activity & usage -----
    fun log(actor: String, action: String, detail: String = "", status: String = "ok") {
        val d = if (Prefs.privateMode) "" else detail.take(300)
        w.insert("activity", null, ContentValues().apply { put("ts", now()); put("actor", actor); put("action", action); put("detail", Crypto.enc(d)); put("status", status) })
    }
    fun activity(n: Int = 100, actorPrefix: String? = null): List<Act> {
        val sql = "SELECT id,ts,actor,action,detail,status FROM activity" + (if (actorPrefix != null) " WHERE actor LIKE ?" else "") + " ORDER BY id DESC LIMIT $n"
        return w.rawQuery(sql, if (actorPrefix != null) arrayOf("$actorPrefix%") else null).mapAll { Act(it.getLong(0), it.getLong(1), it.s(2), it.s(3), Crypto.dec(it.s(4)), it.s(5)) }
    }
    fun clearActivity() { w.delete("activity", null, null) }
    fun logUsage(provider: String, inChars: Int, outChars: Int, ok: Boolean) {
        w.insert("usage", null, ContentValues().apply { put("ts", now()); put("provider", provider); put("inChars", inChars); put("outChars", outChars); put("ok", if (ok) 1 else 0) })
    }
    /** provider, calls, failures, ~tokens (chars/4) over last 30 days */
    fun usageSummary(): List<List<String>> = w.rawQuery(
        "SELECT provider, COUNT(*), SUM(1-ok), (SUM(inChars)+SUM(outChars))/4 FROM usage WHERE ts>? GROUP BY provider", arrayOf("${now() - 30L * 86_400_000L}")
    ).mapAll { listOf(it.s(0), it.getInt(1).toString(), it.getInt(2).toString(), it.getLong(3).toString()) }

    // ----- documents (+ full-text search) -----
    fun docs(): List<DocRow> = w.rawQuery("SELECT id,name,uri,category,ts,chars FROM docs ORDER BY ts DESC", null).mapAll { DocRow(it.getLong(0), it.s(1), it.s(2), it.s(3), it.getLong(4), it.getInt(5)) }
    fun hasDoc(uri: String) = w.rawQuery("SELECT 1 FROM docs WHERE uri=?", arrayOf(uri)).use { it.moveToFirst() }
    fun addDoc(name: String, uri: String, category: String, chunks: List<String>): Long {
        w.beginTransaction()
        try {
            val id = w.insertWithOnConflict("docs", null, ContentValues().apply { put("name", name); put("uri", uri); put("category", category); put("ts", now()); put("chars", chunks.sumOf { it.length }) }, SQLiteDatabase.CONFLICT_REPLACE)
            chunks.forEach { c -> w.insert("chunks", null, ContentValues().apply { put("docid_ref", "d$id"); put("body", c) }) }
            w.setTransactionSuccessful()
            return id
        } finally { w.endTransaction() }
    }
    fun deleteDoc(id: Long) { w.delete("chunks", "docid_ref=?", arrayOf("d$id")); w.delete("docs", "id=?", arrayOf("$id")) }
    fun docByName(q: String): List<DocRow> = w.rawQuery("SELECT id,name,uri,category,ts,chars FROM docs WHERE name LIKE ? ORDER BY ts DESC LIMIT 50", arrayOf("%$q%")).mapAll { DocRow(it.getLong(0), it.s(1), it.s(2), it.s(3), it.getLong(4), it.getInt(5)) }
    fun docText(id: Long, maxChars: Int = 8000): String {
        val sb = StringBuilder()
        w.rawQuery("SELECT body FROM chunks WHERE docid_ref=?", arrayOf("d$id")).use { while (it.moveToNext() && sb.length < maxChars) sb.append(it.s(0)).append('\n') }
        return sb.toString().take(maxChars)
    }
    fun searchChunks(q: String, limit: Int = 4): List<Chunk> {
        val toks = tokens(q); if (toks.isEmpty()) return emptyList()
        val match = toks.joinToString(" OR ") { "\"$it\"" }
        val names = docs().associate { "d${it.id}" to it.name }
        val rows = try {
            w.rawQuery("SELECT docid_ref, body FROM chunks WHERE chunks MATCH ? LIMIT 60", arrayOf(match)).mapAll { it.s(0) to it.s(1) }
        } catch (e: Exception) { emptyList() }
        return rows.map { (ref, body) -> Triple(ref, body, toks.count { body.contains(it, true) }) }
            .sortedByDescending { it.third }.take(limit)
            .map { Chunk(it.first.removePrefix("d").toLongOrNull() ?: 0, names[it.first] ?: "document", it.second) }
    }

    // ----- research sources -----
    fun addSource(query: String, title: String, url: String) { w.insert("sources", null, ContentValues().apply { put("ts", now()); put("query", query); put("title", title); put("url", url) }) }
    fun sources(n: Int = 60): List<Source> = w.rawQuery("SELECT id,ts,query,title,url FROM sources ORDER BY id DESC LIMIT $n", null).mapAll { Source(it.getLong(0), it.getLong(1), it.s(2), it.s(3), it.s(4)) }

    // ----- automations (conditional workflows) -----
    fun addAuto(name: String, cond: String, kind: String, payload: String): Long = w.insert("autos", null, ContentValues().apply { put("name", name); put("cond", cond); put("kind", kind); put("payload", payload); put("enabled", 1); put("lastRun", 0) })
    fun autos(): List<Auto> = w.rawQuery("SELECT id,name,cond,kind,payload,enabled,lastRun FROM autos ORDER BY id DESC", null).mapAll { Auto(it.getLong(0), it.s(1), it.s(2), it.s(3), it.s(4), it.getInt(5) == 1, it.getLong(6)) }
    fun setAutoEnabled(id: Long, on: Boolean) { w.execSQL("UPDATE autos SET enabled=? WHERE id=?", arrayOf(if (on) 1 else 0, id)) }
    fun autoRan(id: Long) { w.execSQL("UPDATE autos SET lastRun=? WHERE id=?", arrayOf(now(), id)) }
    fun deleteAuto(id: Long) { w.delete("autos", "id=?", arrayOf("$id")) }

    // ----- export / wipe -----
    fun exportJson(): String {
        val root = org.json.JSONObject()
        root.put("exportedAt", now())
        root.put("memory", org.json.JSONArray(memories().map { it.text }))
        root.put("items", org.json.JSONArray(listOf("task", "reminder", "habit", "goal", "note", "shopping", "report", "summary", "template").flatMap { k -> items(k) }.map {
            org.json.JSONObject().put("kind", it.kind).put("title", it.title).put("body", it.body).put("due", it.due).put("done", it.done) }))
        root.put("conversations", org.json.JSONArray(convos().map { c ->
            org.json.JSONObject().put("title", c.title).put("messages", org.json.JSONArray(msgs(c.id).map { m -> org.json.JSONObject().put("role", m.role).put("text", m.text).put("ts", m.ts) })) }))
        return root.toString(2)
    }
    fun wipeAll() {
        listOf("convos", "msgs", "memory", "items", "cards", "activity", "usage", "docs", "chunks", "sources", "autos").forEach { w.delete(it, null, null) }
    }

    fun tokens(q: String): List<String> = Regex("[\\p{L}\\p{N}]+").findAll(q.lowercase()).map { it.value }.filter { it.length >= 3 && it !in STOP }.distinct().take(8).toList()
    private val STOP = setOf("the", "and", "for", "with", "that", "this", "what", "how", "are", "you", "can", "please", "about", "from", "have", "find", "all", "my", "tell", "give", "show")
}
