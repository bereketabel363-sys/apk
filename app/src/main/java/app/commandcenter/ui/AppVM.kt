package app.commandcenter.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.commandcenter.agent.Agent
import app.commandcenter.agent.Orchestrator
import app.commandcenter.agent.Workflow
import app.commandcenter.ai.GeminiEngine
import app.commandcenter.ai.Msg
import app.commandcenter.ai.ModelManager
import app.commandcenter.ai.ModelSpec
import app.commandcenter.core.Approvals
import app.commandcenter.core.Db
import app.commandcenter.core.DocRow
import app.commandcenter.core.Net
import app.commandcenter.core.Prefs
import app.commandcenter.voice.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChatMsg(val role: String, text: String, var dbId: Long = 0) {
    var text by mutableStateOf(text)
    var engine by mutableStateOf("")
}

class AppVM(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    val voice = Voice(app)
    val messages = mutableStateListOf<ChatMsg>()
    var convoId by mutableLongStateOf(0L)
    var busy by mutableStateOf(false)
    var status by mutableStateOf("")
    var forcedModel by mutableStateOf<String?>(null)     // null = follow Settings (Auto by default)
    var forcedAgent by mutableStateOf<Agent?>(null)      // null = Personal AI Manager routes automatically
    var pendingNav by mutableStateOf<String?>(null)
    var tick by mutableIntStateOf(0)
    var modelError by mutableStateOf("")
    private var job: Job? = null
    private val downloads = HashMap<String, Job>()

    fun bump() { tick++ }

    // ---------------------------------------------------------------- chat
    private fun snapshot(): List<Msg> = messages.filter { it.text.isNotBlank() }.map { Msg(it.role, it.text) }

    fun send(text: String, via: String = "text", agent: Agent? = forcedAgent) {
        val t = text.trim()
        if (t.isEmpty() || busy) return
        val priv = Prefs.privateMode
        if (!priv && convoId == 0L) convoId = Db.newConvo(t.take(40))
        val u = ChatMsg("user", t)
        if (!priv) u.dbId = Db.addMsg(convoId, "user", t, "", via)
        messages.add(u)
        val hist = snapshot()
        start { h -> Orchestrator.respond(ctx, t, hist, forcedModel, agent, h) }
    }

    fun regenerate() {
        if (busy) return
        val last = messages.lastOrNull { it.role == "user" } ?: return
        while (messages.isNotEmpty() && messages.last().role == "assistant") {
            val m = messages.removeAt(messages.lastIndex); if (m.dbId != 0L) Db.deleteMsg(m.dbId)
        }
        val hist = snapshot()
        start { h -> Orchestrator.respond(ctx, last.text, hist, forcedModel, forcedAgent, h) }
    }

    fun runWorkflow(wf: Workflow, input: String) {
        if (busy) return
        val u = ChatMsg("user", "▶ ${wf.name}: $input")
        if (!Prefs.privateMode) { if (convoId == 0L) convoId = Db.newConvo(wf.name); u.dbId = Db.addMsg(convoId, "user", u.text) }
        messages.add(u)
        start { h -> Orchestrator.runWorkflow(ctx, wf, input, forcedModel, h) }
    }

    /** Summarise / extract notes / flashcards for an indexed document. Output appears in chat. */
    fun docTask(doc: DocRow, instruction: String) {
        if (busy) return
        val u = ChatMsg("user", "📄 ${doc.name}: $instruction")
        messages.add(u)
        start { h ->
            val text = withContext(Dispatchers.IO) { Db.docText(doc.id, 6000) }
            if (text.isBlank()) throw IllegalStateException("No readable text was extracted from this file.")
            Orchestrator.transform(ctx, text, instruction, forcedModel, h)
        }
        pendingNav = "chat"
    }

    fun describeImage(doc: DocRow) {
        if (busy) return
        messages.add(ChatMsg("user", "🖼 Describe image: ${doc.name}"))
        start { h ->
            if (Prefs.secret("gemini").isEmpty() || !Net.online(ctx)) throw IllegalStateException("Image understanding needs a Gemini key and an internet connection (small offline models can't see images).")
            if (!Approvals.request("Upload image to Gemini?", "\"${doc.name}\" will be sent to Google's Gemini API for analysis.", null)) throw IllegalStateException("Cancelled.")
            val bytes = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(Uri.parse(doc.uri))!!.use { it.readBytes() } }
            h.onEngine("Gemini (online)")
            val out = GeminiEngine().describeImage(bytes, "image/" + (doc.name.substringAfterLast('.', "jpeg").lowercase().replace("jpg", "jpeg")), "Describe this image. If it contains text, transcribe it. Be concise.")
            h.onToken(out); out
        }
        pendingNav = "chat"
    }

    private fun start(block: suspend (Orchestrator.Hooks) -> String) {
        val reply = ChatMsg("assistant", "")
        messages.add(reply); busy = true; status = ""
        job = viewModelScope.launch {
            try {
                val hooks = Orchestrator.Hooks({ reply.text += it }, { reply.engine = it }, { status = it })
                val out = block(hooks)
                if (reply.text.isBlank()) reply.text = out
            } catch (e: CancellationException) {
                reply.text += if (reply.text.isBlank()) "(stopped)" else "\n(stopped)"
            } catch (e: Exception) {
                reply.text += (if (reply.text.isBlank()) "" else "\n") + "⚠ " + (e.message ?: e.toString())
            } finally {
                busy = false; status = ""
                if (!Prefs.privateMode && convoId != 0L && reply.text.isNotBlank()) reply.dbId = Db.addMsg(convoId, "assistant", reply.text, reply.engine)
                if (Prefs.speakReplies && reply.text.isNotBlank()) voice.speak(reply.text.take(800))
                tick++
            }
        }
    }

    fun stop() { job?.cancel(); voice.stopSpeaking() }
    fun newChat() { if (busy) return; messages.clear(); convoId = 0 }
    fun loadConvo(id: Long) {
        if (busy) return
        messages.clear(); convoId = id
        Db.msgs(id).forEach { r -> messages.add(ChatMsg(r.role, r.text, r.id).also { it.engine = r.model }) }
    }

    fun exportChat(): String = messages.joinToString("\n\n") { (if (it.role == "user") "You: " else "Assistant: ") + it.text }

    // ---------------------------------------------------------------- models
    fun download(spec: ModelSpec) {
        if (downloads[spec.id]?.isActive == true) return
        modelError = ""
        downloads[spec.id] = viewModelScope.launch {
            try { ModelManager.download(ctx, spec) }
            catch (e: CancellationException) { ModelManager.clearProgress(spec.id) }
            catch (e: Exception) { modelError = "${spec.label}: ${e.message}"; ModelManager.clearProgress(spec.id) }
            tick++
        }
    }
    fun cancelDownload(spec: ModelSpec) { downloads[spec.id]?.cancel() }

    override fun onCleared() { voice.release(); super.onCleared() }
}
