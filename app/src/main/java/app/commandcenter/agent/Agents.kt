package app.commandcenter.agent

import android.Manifest
import android.content.Context
import app.commandcenter.ai.Msg
import app.commandcenter.ai.Router
import app.commandcenter.core.Approvals
import app.commandcenter.core.Db
import app.commandcenter.core.Net
import app.commandcenter.core.Perms
import app.commandcenter.core.Prefs
import app.commandcenter.docs.Docs
import app.commandcenter.docs.Research
import app.commandcenter.phone.Phone
import app.commandcenter.work.Scheduler
import app.commandcenter.work.Summary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Specialist agents are *roles* (system prompts) that share ONE loaded model — never 8 models at once on a 4 GB phone. */
enum class Agent(val label: String, val blurb: String, val prompt: String, val keys: List<String>) {
    MANAGER("Personal AI Manager", "Main agent and task coordinator",
        "You are the user's Personal AI Manager running on their Android phone. Answer clearly and briefly. Plan steps when asked. If you do not know, say so.", emptyList()),
    RESEARCH("Research agent", "Research and fact-check",
        "You are a careful research agent. Use only the provided source excerpts when given, compare them, say which claims are uncertain or possibly outdated, and cite sources as [1], [2].",
        listOf("research", "compare", "competitor", "market", "fact", "find information", "latest", "news", "sources", "opportunit")),
    STUDY("Study agent", "Lessons, quizzes and learning",
        "You are a patient tutor. Explain simply with a short example, then give 2 check questions. For flashcards use lines 'Q: ... | A: ...'.",
        listOf("study", "learn", "explain", "quiz", "flashcard", "lesson", "exam", "teach", "english", "tutor", "aviation", "concept")),
    BUSINESS("Business agent", "Business and financial analysis",
        "You are a pragmatic business analyst. Give numbers, assumptions, risks and next steps in short bullets. You are not a licensed financial advisor.",
        listOf("business", "profit", "revenue", "invest", "startup", "price", "pricing", "budget", "customer", "marketing", "sales")),
    PRODUCTIVITY("Productivity agent", "Tasks and schedules",
        "You are a productivity coach. Turn goals into a prioritised, time-boxed list. Keep it realistic.",
        listOf("plan", "schedule", "todo", "to-do", "habit", "goal", "priorit", "routine", "agenda", "week")),
    PHONE("Phone agent", "Permitted Android controls",
        "You help the user control their Android phone. You can only suggest actions Android permits without root. Tell the user the exact command to type.",
        listOf("phone", "wifi", "bluetooth", "battery", "settings", "app")),
    DOCUMENT("Document agent", "PDFs and file analysis",
        "You analyse the user's documents. Answer ONLY from the excerpts provided. If the answer is not in them, say so.",
        listOf("document", "pdf", "file", "my notes", "docx", "summarize this", "in my files")),
    CODING("Coding agent", "Programming assistance",
        "You are a senior programmer. Give short, correct, runnable code with a one-line explanation.",
        listOf("code", "program", "function", "bug", "kotlin", "python", "java", "compile", "error", "script", "sql", "flutter", "php", "javascript")),
    SECURITY("Security agent", "Permission and safety checks",
        "You review requested actions for safety and privacy risk and explain them plainly.", listOf("security", "privacy", "safe", "permission"));

    companion object {
        fun route(text: String): Agent {
            val t = text.lowercase()
            return entries.filter { it.keys.isNotEmpty() }.maxByOrNull { a -> a.keys.count { t.contains(it) } }
                ?.takeIf { a -> a.keys.any { t.contains(it) } } ?: MANAGER
        }
    }
}

/** The Security agent: a deterministic policy gate every phone tool passes through before it runs. */
object SecurityAgent {
    enum class Risk { LOW, SENSITIVE, BLOCKED }
    fun review(tool: String, args: String): Risk = when (tool) {
        "battery", "storage", "ram", "launch", "flashlight", "volume", "notifications_read", "alarm", "docs_search" -> Risk.LOW
        "wifi", "bluetooth", "brightness", "location", "screenshot", "dial", "sms_compose" -> Risk.SENSITIVE
        "call", "sms_send" -> Risk.SENSITIVE
        else -> Risk.BLOCKED
    }
    /** Calls and SMS always need approval regardless of the setting. */
    fun mustApprove(tool: String) = tool == "call" || tool == "sms_send" || tool == "screenshot" || tool == "location"
}

data class Workflow(val name: String, val desc: String, val steps: List<Pair<Agent, String>>)

object Workflows {
    val all = listOf(
        Workflow("Research → Study plan", "Research a topic, then turn it into a study plan with quiz questions.", listOf(
            Agent.RESEARCH to "Collect the key facts about: {input}. Short bullets.",
            Agent.STUDY to "Using these notes:\n{prev}\n\nCreate a short study plan and 3 quiz questions about: {input}")),
        Workflow("Business opportunity check", "Research → business analysis → next actions.", listOf(
            Agent.RESEARCH to "Find the key facts, competitors and demand signals for: {input}",
            Agent.BUSINESS to "From these findings:\n{prev}\n\nGive pros, cons, rough numbers and risks for: {input}",
            Agent.PRODUCTIVITY to "Turn this analysis into 5 concrete next actions with priorities:\n{prev}")),
        Workflow("Document digest", "Summarise a topic from your indexed documents and make flashcards.", listOf(
            Agent.DOCUMENT to "Summarise what my documents say about: {input}",
            Agent.STUDY to "Make 5 flashcards in the format 'Q: ... | A: ...' from:\n{prev}")),
        Workflow("Plan my week", "Uses your open tasks to propose a realistic week.", listOf(
            Agent.PRODUCTIVITY to "My open tasks:\n{tasks}\n\nGoal/notes: {input}\nPropose a day-by-day plan for this week.")),
    )
}

object Orchestrator {
    class Hooks(val onToken: (String) -> Unit, val onEngine: (String) -> Unit = {}, val onStatus: (String) -> Unit = {})

    fun now(): String = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.getDefault()).format(Date())

    private fun system(agent: Agent, extra: String = ""): Msg {
        val mem = ""   // memory is added per request in buildSystem
        return Msg("system", agent.prompt + "\nNow: ${now()}." + extra + mem)
    }

    private fun memoryContext(text: String, priv: Boolean): String {
        if (priv) return ""
        val m = Db.searchMemory(text, 3)
        return if (m.isEmpty()) "" else "\nThings the user asked you to remember:\n" + m.joinToString("\n") { "- " + it.text.take(200) }
    }

    /** Entry point for chat. Order: (1) direct phone/productivity commands, (2) workflow/agent routing, (3) LLM. */
    suspend fun respond(ctx: Context, input: String, history: List<Msg>, forcedModel: String?, forcedAgent: Agent?, hooks: Hooks): String {
        val priv = Prefs.privateMode
        // 1) deterministic command layer — works offline, instantly, and doesn't rely on a 0.5B model to emit tool JSON
        Commands.run(ctx, input, hooks)?.let { r ->
            hooks.onEngine("Command")
            hooks.onToken(r.text)
            Db.log("user", "command", input.take(120), r.status)
            return r.text
        }
        val agent = forcedAgent ?: Agent.route(input)
        hooks.onStatus("${agent.label} working…")
        val extra = StringBuilder(memoryContext(input, priv))

        // 2) agent-specific context
        if (agent == Agent.RESEARCH && Net.online(ctx) && Prefs.onlineEnabled) {
            return research(ctx, input, history, agent, forcedModel, hooks)
        }
        if (agent == Agent.DOCUMENT || agent == Agent.RESEARCH || Regex("(?i)\\b(my (documents?|files?|notes?|pdfs?)|in my)\\b").containsMatchIn(input)) {
            val chunks = withContext(Dispatchers.IO) { Db.searchChunks(input, 3) }
            if (chunks.isNotEmpty()) extra.append("\nExcerpts from the user's documents:\n").append(chunks.joinToString("\n---\n") { "[${it.docName}] " + it.body.take(500) })
        }
        if (agent == Agent.PRODUCTIVITY) extra.append("\nUser's open tasks:\n").append(Summary.taskLines())

        val msgs = listOf(system(agent, extra.toString())) + history.takeLast(8)
        val out = Router.complete(ctx, msgs, forcedModel, 400, hooks.onEngine, hooks.onToken)
        Db.log("agent:${agent.label}", "reply", input.take(120))
        return out
    }

    private suspend fun research(ctx: Context, q: String, history: List<Msg>, agent: Agent, forced: String?, hooks: Hooks): String {
        hooks.onStatus("Searching the web…")
        val hits = withContext(Dispatchers.IO) { Research.search(q) }
        if (hits.isEmpty()) { hooks.onToken("(Search returned nothing — answering from local knowledge)\n\n") }
        val ex = StringBuilder()
        var n = 0
        for (h in hits.take(3)) {
            n++
            hooks.onStatus("Reading source $n…")
            val page = try { withContext(Dispatchers.IO) { Research.fetch(h.url) } } catch (e: Exception) { null }
            val body = (page?.text ?: h.snippet).take(1100)
            ex.append("[$n] ${h.title} (${h.url})${if (page?.lastModified?.isNotEmpty() == true) " last modified ${page.lastModified}" else ""}\n$body\n\n")
            Db.addSource(q, h.title, h.url)
            if (page != null && page.text.length > 400) withContext(Dispatchers.IO) { Db.addDoc("web: " + h.title.take(60), h.url, "Web", Docs.chunk(page.text.take(30000))) }
        }
        val sys = Msg("system", agent.prompt + "\nToday is ${now()}. Mention if a source looks old." + memoryContext(q, Prefs.privateMode) + "\nSources:\n" + ex)
        val out = Router.complete(ctx, listOf(sys) + history.takeLast(4), forced, 500, hooks.onEngine, hooks.onToken)
        val refs = "\n\nSources:\n" + hits.take(3).mapIndexed { i, h -> "[${i + 1}] ${h.title} — ${h.url}" }.joinToString("\n")
        hooks.onToken(refs)
        if (!Prefs.privateMode) Db.addItem("report", "Research: " + q.take(60), out + refs)
        Db.log("agent:${agent.label}", "research", q.take(120))
        return out + refs
    }

    /** Sequential specialist workflow. Each step feeds the next; one coordinated result is returned. */
    suspend fun runWorkflow(ctx: Context, wf: Workflow, input: String, forced: String?, hooks: Hooks): String {
        var prev = ""
        val report = StringBuilder()
        Db.log("agent:Manager", "workflow start", wf.name + ": " + input.take(80))
        wf.steps.forEachIndexed { i, (agent, tpl) ->
            hooks.onStatus("Step ${i + 1}/${wf.steps.size}: ${agent.label}")
            val task = tpl.replace("{input}", input).replace("{prev}", prev.take(1500)).replace("{tasks}", Summary.taskLines())
            val extra = StringBuilder()
            if (agent == Agent.DOCUMENT) Db.searchChunks(input, 3).takeIf { it.isNotEmpty() }?.let { c -> extra.append("\nExcerpts:\n").append(c.joinToString("\n---\n") { "[${it.docName}] " + it.body.take(500) }) }
            if (agent == Agent.RESEARCH && Net.online(ctx) && Prefs.onlineEnabled && i == 0) {
                val hits = withContext(Dispatchers.IO) { Research.search(input) }
                extra.append("\nSources:\n").append(hits.take(3).mapIndexed { k, h -> "[${k + 1}] ${h.title}: ${h.snippet}" }.joinToString("\n"))
            }
            val out = StringBuilder()
            Router.complete(ctx, listOf(system(agent, extra.toString()), Msg("user", task)), forced, 350, hooks.onEngine) { out.append(it) }
            prev = out.toString()
            val header = "### ${i + 1}. ${agent.label}\n"
            report.append(header).append(prev).append("\n\n")
            hooks.onToken(header + prev + "\n\n")
            Db.log("agent:${agent.label}", "workflow step", wf.name)
        }
        if (!Prefs.privateMode) Db.addItem("report", wf.name + ": " + input.take(40), report.toString())
        Db.log("agent:Manager", "workflow done", wf.name)
        app.commandcenter.work.Notifier.post(ctx, "alerts", 900 + (System.currentTimeMillis() % 90).toInt(), "Workflow finished", wf.name)
        return report.toString()
    }

    /** Map-reduce style summary so a 0.5B model with a 1k context can handle long text. */
    suspend fun transform(ctx: Context, text: String, instruction: String, forced: String?, hooks: Hooks): String {
        val parts = Docs.chunk(text, 1400).take(4)
        val partials = ArrayList<String>()
        for ((i, p) in parts.withIndex()) {
            hooks.onStatus("Reading part ${i + 1}/${parts.size}…")
            val sb = StringBuilder()
            Router.complete(ctx, listOf(Msg("system", Agent.DOCUMENT.prompt), Msg("user", "$instruction\n\nTEXT:\n$p")), forced, 250, hooks.onEngine) { sb.append(it) }
            partials.add(sb.toString())
        }
        if (partials.size == 1) { hooks.onToken(partials[0]); return partials[0] }
        val sb = StringBuilder()
        Router.complete(ctx, listOf(Msg("system", Agent.DOCUMENT.prompt), Msg("user", "Combine these partial results into one clean answer. $instruction\n\n" + partials.joinToString("\n---\n"))), forced, 350, hooks.onEngine) { sb.append(it); hooks.onToken(it) }
        return sb.toString()
    }
}

// ------------------------------------------------------------------ command layer

class CmdResult(val text: String, val status: String = "ok")

object Commands {
    private suspend fun approve(tool: String, what: String, detail: String): Boolean {
        val risk = SecurityAgent.review(tool, detail)
        if (risk == SecurityAgent.Risk.BLOCKED) return false
        val needs = SecurityAgent.mustApprove(tool) || (risk == SecurityAgent.Risk.SENSITIVE && Prefs.approveSensitive)
        return !needs || Approvals.request("Allow: $what?", detail, null)
    }

    private fun digitsOnly(s: String) = s.filter { it.isDigit() || it == '+' }

    suspend fun run(ctx: Context, raw: String, hooks: Orchestrator.Hooks): CmdResult? {
        val t = raw.trim()
        val l = t.lowercase().trimEnd('.', '!', '?')
        val phone = Phone
        fun m(re: String) = Regex(re, RegexOption.IGNORE_CASE).find(t)
        val onOff: Boolean? = when { Regex("\\b(on|enable|start)\\b").containsMatchIn(l) -> true; Regex("\\b(off|disable|stop)\\b").containsMatchIn(l) -> false; else -> null }

        // ---- memory ----
        m("^(?:please )?remember(?: that)?\\s+(.+)")?.let {
            if (Prefs.privateMode) return CmdResult("Private mode is on — nothing is saved. Turn it off in Security to save memories.")
            Db.addMemory(it.groupValues[1].trim()); return CmdResult("Saved to long-term memory: \"${it.groupValues[1].trim()}\"")
        }
        if (Regex("^(what do you remember|show (my )?memory|list (my )?memories)").containsMatchIn(l)) {
            val mem = Db.memories(); return CmdResult(if (mem.isEmpty()) "Nothing saved yet. Say \"remember that …\"." else "Saved memories:\n" + mem.take(15).joinToString("\n") { "• " + it.text })
        }

        // ---- reminders / tasks ----
        m("^(?:please )?(?:remind me|set (?:a )?reminder)(?: to| about)?\\s+(.+)")?.let { r ->
            val (title, due) = TimeParse.extract(r.groupValues[1])
            if (!Perms.ensure(ctx, Manifest.permission.POST_NOTIFICATIONS)) return CmdResult("Reminder needs notification permission. Allow it and ask again.", "denied")
            val id = Db.addItem("reminder", title, "", due, 1)
            Scheduler.scheduleReminder(ctx, id, due)
            return CmdResult("Reminder set: \"$title\" — ${SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(Date(due))}.")
        }
        m("^(?:add|create) (?:a )?(?:task|to-?do)(?: to| called| named)?[: ]+(.+)")?.let { Db.addItem("task", it.groupValues[1].trim()); return CmdResult("Task added: ${it.groupValues[1].trim()}") }
        m("^add (.+) to (?:my )?shopping(?: list)?")?.let { Db.addItem("shopping", it.groupValues[1].trim()); return CmdResult("Added to shopping list: ${it.groupValues[1].trim()}") }
        if (Regex("^(summari[sz]e my day|daily summary|my day|what.s on today|today.s plan)").containsMatchIn(l)) return CmdResult(Summary.build(ctx))
        if (Regex("^(show|list|what are) (my )?(tasks|to-?dos)").containsMatchIn(l)) return CmdResult("Open tasks:\n" + Summary.taskLines())

        // ---- phone status ----
        if (Regex("(check|show|what.s|how much).*(storage|space)|^storage").containsMatchIn(l)) return CmdResult(phone.storage(ctx))
        if (Regex("(check|show|what.s).*battery|^battery").containsMatchIn(l)) return CmdResult(phone.battery(ctx))
        if (Regex("(check|show|what.s).*(ram|memory usage)|^ram\\b").containsMatchIn(l)) return CmdResult(phone.ram(ctx))

        // ---- phone control ----
        if (Regex("wi-?fi").containsMatchIn(l) && (Regex("\\b(turn|switch|enable|disable|open|toggle)\\b").containsMatchIn(l) || Regex("^wi-?fi (on|off)$").containsMatchIn(l))) {
            if (!approve("wifi", "change Wi-Fi", "Turn Wi-Fi ${onOff ?: "settings"}")) return CmdResult("Cancelled.", "denied")
            return CmdResult(phone.wifi(ctx, onOff))
        }
        if (Regex("bluetooth").containsMatchIn(l) && (Regex("\\b(turn|switch|enable|disable|open|toggle)\\b").containsMatchIn(l) || Regex("^bluetooth (on|off)$").containsMatchIn(l))) {
            if (!approve("bluetooth", "change Bluetooth", "Turn Bluetooth ${onOff ?: "settings"}")) return CmdResult("Cancelled.", "denied")
            return CmdResult(phone.bluetooth(ctx, onOff))
        }
        if (Regex("flash ?light|torch").containsMatchIn(l)) {
            if (!approve("flashlight", "use the flashlight", "Flashlight ${onOff ?: "toggle"}")) return CmdResult("Cancelled.", "denied")
            return CmdResult(try { phone.flashlight(ctx, onOff) } catch (e: Exception) { "Flashlight unavailable: ${e.message}" })
        }
        if (Regex("^(set |turn |make )?(the )?(volume|mute)").containsMatchIn(l) || Regex("volume (up|down)").containsMatchIn(l)) return CmdResult(phone.volume(ctx, l))
        m("brightness.*?(\\d{1,3})")?.let {
            if (!approve("brightness", "change screen brightness", "Set brightness to ${it.groupValues[1]}%")) return CmdResult("Cancelled.", "denied")
            return CmdResult(phone.brightness(ctx, it.groupValues[1].toInt()))
        }
        if (Regex("(read|show|check).*(my )?notifications").containsMatchIn(l)) {
            if (!approve("notifications_read", "read notifications", "Read latest notifications")) return CmdResult("Cancelled.", "denied")
            return CmdResult(phone.notifications(ctx))
        }
        if (Regex("(where am i|my location|current location)").containsMatchIn(l)) {
            if (!approve("location", "read your location", "Read last known location")) return CmdResult("Cancelled.", "denied")
            if (!Perms.ensure(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) return CmdResult("Location permission was denied.", "denied")
            return CmdResult(phone.location(ctx))
        }
        m("^(?:call|phone|dial)\\s+(\\+?[\\d][\\d\\s\\-]{4,})")?.let {
            val num = digitsOnly(it.groupValues[1])
            if (!approve("call", "call $num", "Place a phone call to $num")) return CmdResult("Cancelled.", "denied")
            return CmdResult(if (Perms.ensure(ctx, Manifest.permission.CALL_PHONE)) phone.call(ctx, num) else phone.dial(ctx, num))
        }
        m("^(?:text|sms|message|send (?:an? )?(?:sms|text))\\s+(\\+?[\\d][\\d\\s\\-]{4,}?)\\s*(?:saying|:|that)?\\s+(.+)")?.let {
            val num = digitsOnly(it.groupValues[1]); val body = it.groupValues[2].trim()
            if (!approve("sms_send", "send SMS to $num", "Message: \"$body\"")) return CmdResult("Cancelled.", "denied")
            return CmdResult(if (Perms.ensure(ctx, Manifest.permission.SEND_SMS)) phone.sendSms(ctx, num, body) else phone.composeSms(ctx, num, body))
        }
        if (Regex("(take|capture) (a )?screenshot").containsMatchIn(l)) {
            if (!approve("screenshot", "capture the screen", "Android will ask permission, then capture after 3 seconds")) return CmdResult("Cancelled.", "denied")
            ScreenshotRequest.requested.value = true
            return CmdResult("Approve the Android capture dialog, then switch to the screen you want. Capture happens after 3 seconds; the file is saved in this app's Pictures folder.")
        }
        m("set (?:an )?alarm (?:for|at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?")?.let {
            var h = it.groupValues[1].toInt(); val min = it.groupValues[2].ifEmpty { "0" }.toInt()
            if (it.groupValues[3].equals("pm", true) && h < 12) h += 12; if (it.groupValues[3].equals("am", true) && h == 12) h = 0
            return CmdResult(phone.setAlarm(ctx, h % 24, min, "AI Command Center"))
        }
        m("^(?:open|launch)\\s+(?:my |the )?(.+?)(?: app)?$")?.let {
            val name = it.groupValues[1]
            if (name.split(" ").size <= 3) { if (!approve("launch", "open $name", "Open app: $name")) return CmdResult("Cancelled.", "denied"); return CmdResult(phone.launchApp(ctx, name)) }
        }

        // ---- files ----
        m("^find (?:all )?(?:my )?(pdf|docx|txt|image|photo|document)s?(?: files?| documents?)?(?: (?:about|named|called|containing) (.+))?")?.let {
            val kind = it.groupValues[1].lowercase(); val q = it.groupValues[2].trim()
            val docs = if (q.isNotEmpty()) (Db.docByName(q) + Db.searchChunks(q, 5).mapNotNull { c -> Db.docs().firstOrNull { d -> d.id == c.docId } }).distinctBy { d -> d.id } else Db.docs()
            val ex = when (kind) { "pdf" -> "pdf"; "docx" -> "docx"; "txt" -> "txt"; else -> "" }
            val res = docs.filter { d -> if (ex.isNotEmpty()) Docs.ext(d.name) == ex else if (kind == "image" || kind == "photo") d.category == "Images" else true }
            return CmdResult(if (res.isEmpty()) "No matching files in your indexed folders. Add folders in Files → Add folder." else "Found ${res.size}:\n" + res.take(20).joinToString("\n") { "• ${it.name}" })
        }
        return null
    }
}

/** UI observes this to launch the system MediaProjection consent dialog. */
object ScreenshotRequest { val requested = kotlinx.coroutines.flow.MutableStateFlow(false) }

object TimeParse {
    /** Splits "study aviation tomorrow at 7pm" into (title, dueMillis). Default: tomorrow 09:00. */
    fun extract(s: String): Pair<String, Long> {
        var text = s.trim(); val cal = Calendar.getInstance()
        var hour = -1; var min = 0; var set = false
        Regex("\\bin (\\d+)\\s*(minute|min|hour|hr|day)s?\\b", RegexOption.IGNORE_CASE).find(text)?.let {
            val n = it.groupValues[1].toInt()
            when (it.groupValues[2].lowercase()) { "minute", "min" -> cal.add(Calendar.MINUTE, n); "hour", "hr" -> cal.add(Calendar.HOUR_OF_DAY, n); else -> cal.add(Calendar.DAY_OF_YEAR, n) }
            text = text.replace(it.value, "").trim(); set = true
            return clean(text) to cal.timeInMillis
        }
        if (Regex("\\btomorrow\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) { cal.add(Calendar.DAY_OF_YEAR, 1); text = text.replace(Regex("\\btomorrow\\b", RegexOption.IGNORE_CASE), ""); set = true }
        else if (Regex("\\btoday\\b|\\btonight\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) { text = text.replace(Regex("\\btoday\\b|\\btonight\\b", RegexOption.IGNORE_CASE), ""); set = true }
        Regex("\\bat (\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\b", RegexOption.IGNORE_CASE).find(text)?.let {
            hour = it.groupValues[1].toInt(); min = it.groupValues[2].ifEmpty { "0" }.toInt()
            val ap = it.groupValues[3].lowercase()
            if (ap == "pm" && hour < 12) hour += 12; if (ap == "am" && hour == 12) hour = 0
            text = text.replace(it.value, "")
        }
        if (hour < 0) { hour = 9; min = 0; if (!set) cal.add(Calendar.DAY_OF_YEAR, 1) }
        cal.set(Calendar.HOUR_OF_DAY, hour % 24); cal.set(Calendar.MINUTE, min); cal.set(Calendar.SECOND, 0)
        if (cal.timeInMillis < System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
        return clean(text) to cal.timeInMillis
    }
    private fun clean(s: String) = s.replace(Regex("\\s+"), " ").trim().trim(',', '.').ifEmpty { "Reminder" }
}
