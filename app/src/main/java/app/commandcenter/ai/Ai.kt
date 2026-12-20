package app.commandcenter.ai

import android.content.Context
import android.net.Uri
import app.commandcenter.core.Approvals
import app.commandcenter.core.Db
import app.commandcenter.core.Net
import app.commandcenter.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

data class Msg(val role: String, val content: String)

fun interface TokenCallback { fun onToken(piece: String): Boolean }

/** JNI bridge to llama.cpp. `available` is false when the APK was built without scripts/setup_llama.sh. */
object LlamaBridge {
    val available: Boolean = try { System.loadLibrary("ccllama"); true } catch (t: Throwable) { false }
    external fun nativeLoad(path: String, nCtx: Int, threads: Int): Long
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, cb: TokenCallback): Int
    external fun nativeStop()
    external fun nativeFree(handle: Long)
}

// ---------------------------------------------------------------- engines

interface Engine {
    val id: String
    val label: String
    val isCloud: Boolean
    fun ready(): Boolean
    fun stream(msgs: List<Msg>, maxTokens: Int): Flow<String>
}

data class ModelSpec(val id: String, val label: String, val url: String, val file: String, val sizeMb: Int, val ctx: Int)

object ModelManager {
    val QWEN = ModelSpec("qwen", "Qwen2.5 0.5B Instruct (offline)",
        "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
        "qwen2.5-0.5b-instruct-q4_k_m.gguf", 400, 1024)
    val SMOL = ModelSpec("smol", "SmolLM2 360M Instruct (offline, lighter)",
        "https://huggingface.co/HuggingFaceTB/SmolLM2-360M-Instruct-GGUF/resolve/main/smollm2-360m-instruct-q8_0.gguf",
        "smollm2-360m-instruct-q8_0.gguf", 386, 1024)
    val CUSTOM = ModelSpec("custom", "Imported GGUF model", "", "custom.gguf", 0, 1024)
    val catalog = listOf(QWEN, SMOL)

    val progress = MutableStateFlow<Map<String, Float>>(emptyMap())

    fun dir(ctx: Context) = File(ctx.filesDir, "models").apply { mkdirs() }
    fun file(ctx: Context, s: ModelSpec) = File(dir(ctx), s.file)
    fun installed(ctx: Context, s: ModelSpec) = file(ctx, s).let { it.exists() && it.length() > 1_000_000 }

    suspend fun download(ctx: Context, s: ModelSpec) = withContext(Dispatchers.IO) {
        val d = dir(ctx)
        if (d.usableSpace < s.sizeMb * 1_300_000L) throw IOException("Not enough free storage (need ~${s.sizeMb * 13 / 10} MB)")
        val part = File(d, s.file + ".part")
        var have = part.length()
        val c = URL(s.url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 30000
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        val code = c.responseCode
        if (code == 200 && have > 0) { part.delete(); have = 0 }
        if (code != 200 && code != 206) throw IOException("Download failed: HTTP $code")
        val total = have + c.contentLengthLong
        var done = have
        var lastPublished = 0L
        publish(s.id, 0f)
        FileOutputStream(part, true).use { out ->
            c.inputStream.use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()      // cancelling keeps the .part file, so the download resumes later
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (done - lastPublished > 256 * 1024) { lastPublished = done; if (total > 0) publish(s.id, done.toFloat() / total) }
                }
            }
        }
        c.disconnect()
        if (!part.renameTo(file(ctx, s))) throw IOException("Could not finalise model file")
        publish(s.id, null)
    }

    private fun publish(id: String, p: Float?) { progress.value = progress.value.toMutableMap().also { if (p == null) it.remove(id) else it[id] = p } }
    fun clearProgress(id: String) = publish(id, null)

    fun delete(ctx: Context, s: ModelSpec) {
        if (LocalRuntime.loadedId == s.id) LocalRuntime.unload()
        file(ctx, s).delete(); File(dir(ctx), s.file + ".part").delete()
    }

    /** Copy a user-picked .gguf (e.g. downloaded on a PC) into app storage. */
    suspend fun importGguf(ctx: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val out = File(dir(ctx), CUSTOM.file + ".part")
        ctx.contentResolver.openInputStream(uri)!!.use { i -> FileOutputStream(out).use { o -> i.copyTo(o) } }
        if (LocalRuntime.loadedId == CUSTOM.id) LocalRuntime.unload()
        out.renameTo(file(ctx, CUSTOM))
    }
}

/** Holds at most ONE local model in RAM (4 GB device). */
object LocalRuntime {
    val mutex = Mutex()
    private var handle = 0L
    var loadedId = ""
    fun ensure(ctx: Context, s: ModelSpec): Long {
        if (!LlamaBridge.available) throw IllegalStateException("The on-device engine was not compiled into this build (run scripts/setup_llama.sh and rebuild).")
        if (handle != 0L && loadedId == s.id) return handle
        unload()
        val h = LlamaBridge.nativeLoad(ModelManager.file(ctx, s).absolutePath, s.ctx, 4)
        if (h == 0L) throw IllegalStateException("Could not load ${s.label} (file corrupt or not enough RAM).")
        handle = h; loadedId = s.id
        return h
    }
    fun unload() { if (handle != 0L) { LlamaBridge.nativeFree(handle); handle = 0; loadedId = "" } }
}

class LocalEngine(private val ctx: Context, val spec: ModelSpec) : Engine {
    override val id = spec.id
    override val label = spec.label
    override val isCloud = false
    override fun ready() = ModelManager.installed(ctx, spec)

    override fun stream(msgs: List<Msg>, maxTokens: Int): Flow<String> = callbackFlow {
        val job = launch(Dispatchers.Default) {
            try {
                LocalRuntime.mutex.withLock {
                    val h = LocalRuntime.ensure(ctx, spec)
                    val rc = LlamaBridge.nativeGenerate(h, chatMl(msgs), maxTokens, TokenCallback { piece -> trySend(piece).isSuccess && isActive })
                    if (rc < 0) throw IOException("Local engine error $rc" + if (rc == -4) " (prompt too long)" else "")
                }
                close()
            } catch (t: Throwable) { close(t) }
        }
        awaitClose { LlamaBridge.nativeStop(); job.cancel() }
    }.buffer(Channel.UNLIMITED)

    /** Qwen2.5 and SmolLM2 both use ChatML. */
    private fun chatMl(msgs: List<Msg>): String {
        val sb = StringBuilder()
        msgs.forEach { sb.append("<|im_start|>").append(it.role).append('\n').append(it.content).append("<|im_end|>\n") }
        return sb.append("<|im_start|>assistant\n").toString()
    }
}

private object Sse {
    fun post(url: String, headers: Map<String, String>, body: String, alive: () -> Boolean, onData: (String) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 15000; c.readTimeout = 60000; c.doOutput = true
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            if (code >= 400) throw IOException("HTTP $code: " + (c.errorStream?.bufferedReader()?.readText()?.take(300) ?: ""))
            c.inputStream.bufferedReader().useLines { lines ->
                for (l in lines) { if (!alive()) break; if (l.startsWith("data:")) onData(l.removePrefix("data:").trim()) }
            }
        } finally { c.disconnect() }
    }
}

class GeminiEngine : Engine {
    override val id = "gemini"
    override val label = "Gemini (online)"
    override val isCloud = true
    override fun ready() = Prefs.secret("gemini").isNotEmpty()

    private fun body(msgs: List<Msg>): JSONObject {
        val root = JSONObject()
        val sys = msgs.filter { it.role == "system" }.joinToString("\n") { it.content }
        if (sys.isNotEmpty()) root.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
        val arr = JSONArray()
        msgs.filter { it.role != "system" }.forEach {
            arr.put(JSONObject().put("role", if (it.role == "assistant") "model" else "user").put("parts", JSONArray().put(JSONObject().put("text", it.content))))
        }
        return root.put("contents", arr)
    }

    override fun stream(msgs: List<Msg>, maxTokens: Int): Flow<String> = callbackFlow {
        val job = launch(Dispatchers.IO) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/${Prefs.geminiModel}:streamGenerateContent?alt=sse"
                Sse.post(url, mapOf("Content-Type" to "application/json", "x-goog-api-key" to Prefs.secret("gemini")), body(msgs).toString(), { isActive }) { data ->
                    val parts = JSONObject(data).optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                    if (parts != null) for (i in 0 until parts.length()) trySend(parts.getJSONObject(i).optString("text"))
                }
                close()
            } catch (t: Throwable) { close(t) }
        }
        awaitClose { job.cancel() }
    }.buffer(Channel.UNLIMITED)

    /** One-shot image understanding (used by the Files screen). */
    suspend fun describeImage(bytes: ByteArray, mime: String, prompt: String): String = withContext(Dispatchers.IO) {
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", mime).put("data", b64))))))
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/${Prefs.geminiModel}:generateContent").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 90000
            c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", Prefs.secret("gemini"))
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode >= 400) throw IOException("HTTP ${c.responseCode}")
            JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).optString("text")
        } finally { c.disconnect() }
    }
}

/** Groq and any other OpenAI-compatible provider (OpenRouter, Together, Cerebras, local servers…). */
class OpenAiEngine(override val id: String, override val label: String, private val base: () -> String,
                   private val model: () -> String, private val keyName: String) : Engine {
    override val isCloud = true
    override fun ready() = Prefs.secret(keyName).isNotEmpty() && base().isNotEmpty() && model().isNotEmpty()

    override fun stream(msgs: List<Msg>, maxTokens: Int): Flow<String> = callbackFlow {
        val job = launch(Dispatchers.IO) {
            try {
                val arr = JSONArray(); msgs.forEach { arr.put(JSONObject().put("role", it.role).put("content", it.content)) }
                val body = JSONObject().put("model", model()).put("messages", arr).put("stream", true).put("max_tokens", maxTokens)
                Sse.post(base().trimEnd('/') + "/chat/completions",
                    mapOf("Content-Type" to "application/json", "Authorization" to "Bearer " + Prefs.secret(keyName)), body.toString(), { isActive }) { data ->
                    if (data != "[DONE]") JSONObject(data).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.optString("content")?.let { if (it.isNotEmpty() && it != "null") trySend(it) }
                }
                close()
            } catch (t: Throwable) { close(t) }
        }
        awaitClose { job.cancel() }
    }.buffer(Channel.UNLIMITED)
}

// ---------------------------------------------------------------- router

object Router {
    fun engines(ctx: Context): List<Engine> = listOf(
        LocalEngine(ctx, ModelManager.QWEN), LocalEngine(ctx, ModelManager.SMOL), LocalEngine(ctx, ModelManager.CUSTOM),
        GeminiEngine(),
        OpenAiEngine("groq", "Groq (online)", { "https://api.groq.com/openai/v1" }, { Prefs.groqModel }, "groq"),
        OpenAiEngine("custom_api", "Custom provider (online)", { Prefs.customUrl }, { Prefs.customModel }, "custom")
    )

    private fun autoOrder(ctx: Context): List<Engine> {
        val all = engines(ctx).filter { it.ready() }
        val online = Prefs.onlineEnabled && Net.online(ctx)
        val local = all.filter { !it.isCloud }.sortedBy { if (it.id == "qwen") 0 else if (it.id == "custom") 1 else 2 }
        val cloud = all.filter { it.isCloud }
        return if (online) cloud + local else local          // offline → local only
    }

    fun order(ctx: Context, forced: String?): List<Engine> {
        val auto = autoOrder(ctx)
        val f = forced ?: Prefs.preferredModel
        if (f == "auto") return auto
        val chosen = engines(ctx).firstOrNull { it.id == f && it.ready() } ?: return auto
        return if (Prefs.autoFallback) listOf(chosen) + auto.filter { it.id != chosen.id } else listOf(chosen)
    }

    /** Keeps the system prompt and as many recent turns as fit. ~3 chars per token is a safe estimate for small local models. */
    fun trim(msgs: List<Msg>, maxChars: Int): List<Msg> {
        val sys = msgs.firstOrNull { it.role == "system" }?.let { it.copy(content = it.content.take(maxChars / 2)) }
        var budget = maxChars - (sys?.content?.length ?: 0)
        val keep = ArrayList<Msg>()
        for (m in msgs.filter { it.role != "system" }.asReversed()) {
            val c = if (m.content.length > budget) m.content.takeLast(maxOf(budget, 0)) else m.content
            if (c.isEmpty()) break
            keep.add(0, m.copy(content = c)); budget -= c.length
            if (budget <= 0) break
        }
        return listOfNotNull(sys) + keep
    }

    /** Streams a reply. Falls back to the next engine if one fails before producing text. */
    suspend fun complete(ctx: Context, msgs: List<Msg>, forced: String? = null, maxTokens: Int = 400,
                         onEngine: (String) -> Unit, onToken: (String) -> Unit): String {
        val engines = order(ctx, forced)
        if (engines.isEmpty()) throw IllegalStateException("No AI engine is ready. Open Settings → AI models and download Qwen2.5 0.5B, or add a Gemini/Groq API key.")
        val errors = ArrayList<String>()
        for (e in engines) {
            if (e.isCloud && Prefs.cloudApproval) {
                val ok = Approvals.request("Send to ${e.label}?", "Your message and recent chat context will be sent to this online provider. Nothing is sent without your approval.", "cloud")
                if (!ok) { errors.add("${e.label}: not approved"); continue }
            }
            val local = e as? LocalEngine
            val prepared = trim(msgs, if (local != null) (local.spec.ctx - maxTokens) * 3 else 24000)
            val sb = StringBuilder()
            try {
                onEngine(e.label)
                e.stream(prepared, maxTokens).flowOn(Dispatchers.Default).collect { sb.append(it); onToken(it) }
                Db.logUsage(e.id, prepared.sumOf { it.content.length }, sb.length, true)
                return sb.toString()
            } catch (ce: kotlinx.coroutines.CancellationException) { throw ce
            } catch (t: Throwable) {
                Db.logUsage(e.id, prepared.sumOf { it.content.length }, sb.length, false)
                if (sb.isNotEmpty()) return sb.toString()          // partial answer already shown
                errors.add("${e.label}: ${t.message}")
            }
        }
        throw IllegalStateException("All engines failed.\n" + errors.joinToString("\n"))
    }
}
