@file:OptIn(ExperimentalLayoutApi::class)

package app.commandcenter.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.commandcenter.agent.Agent
import app.commandcenter.ai.ModelManager
import app.commandcenter.ai.Router
import app.commandcenter.core.Db
import app.commandcenter.core.Net
import app.commandcenter.core.Perms
import app.commandcenter.core.Prefs
import app.commandcenter.phone.Phone
import kotlinx.coroutines.launch

/** Universal command box: type or push-to-talk. Used on Home and in Chat. */
@Composable
fun CommandBar(vm: AppVM, hint: String = "Ask or command… e.g. “Remind me to study aviation tomorrow”", onSent: () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }

    fun submit(t: String, via: String = "text") { if (t.isNotBlank()) { vm.send(t, via); text = ""; onSent() } }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, modifier = Modifier.weight(1f), maxLines = 4,
                placeholder = { Text(hint, fontSize = 13.sp, color = CC.Muted) }
            )
            IconButton(onClick = {
                if (listening) { vm.voice.stopListening(); listening = false; return@IconButton }
                scope.launch {
                    if (!Perms.ensure(ctx, Manifest.permission.RECORD_AUDIO)) { err = "Microphone permission denied."; return@launch }
                    if (!vm.voice.recognitionAvailable()) { err = "No speech recognition service on this phone."; return@launch }
                    err = ""; listening = true
                    vm.voice.listen({ text = it }, { listening = false; submit(it, "voice") }, { listening = false; err = it })
                }
            }) { Icon(if (listening) Icons.Default.Close else Icons.Default.Create, "Voice", tint = if (listening) CC.Bad else CC.Violet) }
            if (vm.busy) IconButton(onClick = { vm.stop() }) { Icon(Icons.Default.Close, "Stop", tint = CC.Warn) }
            else IconButton(onClick = { submit(text) }) { Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = CC.Blue) }
        }
        if (listening) Muted("Listening… tap the mic again to stop")
        if (err.isNotEmpty()) Text(err, color = CC.Bad, fontSize = 12.sp)
    }
}

private fun recommendations(vm: AppVM, ctx: android.content.Context): List<String> {
    val r = ArrayList<String>()
    if (Router.engines(ctx).none { it.ready() }) r.add("No AI engine is set up yet. Go to Settings → download Qwen2.5 0.5B (≈400 MB) for offline use, or add a free Gemini/Groq key.")
    val overdue = Db.openTasks().count { it.due in 1 until System.currentTimeMillis() }
    if (overdue > 0) r.add("You have $overdue overdue task${if (overdue > 1) "s" else ""}. Say “summarize my day”.")
    if (Phone.storageFreePct(ctx) < 15) r.add("Storage is below 15% free. Open Files to review documents, or delete unused models.")
    if (Phone.batteryPct(ctx) < 20 && !Phone.isCharging(ctx)) r.add("Battery is low — local AI is CPU-heavy; consider charging first.")
    if (!Prefs.appLock) r.add("Protect your memory and notes: set an app PIN in Security.")
    if (Db.memories().isEmpty()) r.add("Teach me about you: say “remember that I study software engineering”.")
    return r.take(4)
}

@Composable
fun HomeScreen(vm: AppVM, go: (String) -> Unit) {
    val ctx = LocalContext.current
    val tick = vm.tick
    val online = remember(tick) { Net.online(ctx) }
    val engine = remember(tick) { Router.order(ctx, null).firstOrNull()?.label ?: "none ready" }
    val recs = remember(tick) { recommendations(vm, ctx) }
    val upcoming = remember(tick) { Db.openTasks().take(3) }
    val recent = remember(tick) { Db.activity(5) }

    Screen("Command Center", fmtDay(System.currentTimeMillis())) {
        item { Panel { CommandBar(vm, onSent = { go("chat") }) } }
        item {
            Panel {
                H2("System")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Stat(if (online) "Online" else "Offline", if (online) CC.Good else CC.Warn)
                    Stat(Phone.battery(ctx).substringBefore(","), CC.Blue)
                    Stat("Free ${Phone.storageFreePct(ctx)}%", CC.Violet)
                    Stat(Phone.ram(ctx).substringBefore(" of").removePrefix("RAM: "), CC.Violet)
                }
                Muted("Active engine: $engine")
                Muted(if (vm.busy) "Running: ${vm.status.ifEmpty { "thinking…" }}" else "No active tasks")
            }
        }
        item {
            Panel {
                H2("Quick actions")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Summarize my day", "Check my available storage", "Battery status", "Turn on flashlight", "Open my calendar", "Create a weekly learning plan", "Show my tasks").forEach { c ->
                        OutlinedButton(onClick = { vm.send(c); go("chat") }) { Text(c, fontSize = 12.sp) }
                    }
                }
            }
        }
        if (recs.isNotEmpty()) item { Panel { H2("Recommendations"); recs.forEach { Text("• $it", fontSize = 14.sp, color = CC.Text) } } }
        if (upcoming.isNotEmpty()) item {
            Panel { H2("Reminders & tasks"); upcoming.forEach { Text("• ${it.title}${if (it.due > 0) "  —  " + fmtDate(it.due) else ""}", fontSize = 14.sp) } }
        }
        if (recent.isNotEmpty()) item {
            Panel { H2("Recent activity"); recent.forEach { Muted("${fmtDate(it.ts)} · ${it.actor} · ${it.action}") } }
        }
        item {
            Panel {
                H2("Modules")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("AI Chat" to "chat", "Agents" to "agents", "Phone" to "phone", "Memory" to "memory", "Tasks" to "tasks", "Files" to "files",
                        "Learning" to "learning", "Research" to "research", "Voice" to "voice", "Automation" to "automation", "Settings" to "settings", "Security" to "security")
                        .forEach { (n, r) -> Button(onClick = { go(r) }) { Text(n, fontSize = 13.sp) } }
                }
            }
        }
    }
}

@Composable
private fun Stat(text: String, color: androidx.compose.ui.graphics.Color) {
    Box(Modifier.clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.18f)).padding(horizontal = 10.dp, vertical = 6.dp)) { Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
}

@Composable
fun ChatScreen(vm: AppVM) {
    val ctx = LocalContext.current
    val listState = rememberLazyListState()
    var showHistory by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var agentMenu by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri?.let { ctx.contentResolver.openOutputStream(it)?.use { o -> o.write(vm.exportChat().toByteArray()) } }
    }
    val last = vm.messages.lastOrNull()
    LaunchedEffect(vm.messages.size, last?.text?.length) { if (vm.messages.isNotEmpty()) listState.scrollToItem(vm.messages.size - 1) }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("AI Chat", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Muted(if (Prefs.privateMode) "Private mode — nothing is saved" else "Temporary context; say “remember that…” to save")
            }
            Box {
                OutlinedButton(onClick = { modelMenu = true }) { Text((Router.engines(ctx).firstOrNull { it.id == vm.forcedModel }?.label ?: "Auto").take(14), fontSize = 12.sp) }
                DropdownMenu(modelMenu, { modelMenu = false }) {
                    DropdownMenuItem({ Text("Auto (offline/online)") }, { vm.forcedModel = null; modelMenu = false })
                    Router.engines(ctx).filter { it.ready() }.forEach { e -> DropdownMenuItem({ Text(e.label) }, { vm.forcedModel = e.id; modelMenu = false }) }
                }
            }
            Box {
                OutlinedButton(onClick = { agentMenu = true }, modifier = Modifier.padding(start = 6.dp)) { Text((vm.forcedAgent?.label ?: "Auto agent").take(12), fontSize = 12.sp) }
                DropdownMenu(agentMenu, { agentMenu = false }) {
                    DropdownMenuItem({ Text("Auto (Manager routes)") }, { vm.forcedAgent = null; agentMenu = false })
                    Agent.entries.forEach { a -> DropdownMenuItem({ Text(a.label) }, { vm.forcedAgent = a; agentMenu = false }) }
                }
            }
        }
        Row {
            TextButton(onClick = { vm.newChat() }) { Icon(Icons.Default.Add, null); Text(" New") }
            TextButton(onClick = { showHistory = true }) { Icon(Icons.Default.List, null); Text(" History") }
            TextButton(onClick = { export.launch("conversation.txt") }, enabled = vm.messages.isNotEmpty()) { Icon(Icons.Default.Share, null); Text(" Export") }
            TextButton(onClick = { Prefs.privateMode = !Prefs.privateMode; vm.bump() }) { Icon(Icons.Default.Lock, null); Text(if (Prefs.privateMode) " Private ON" else " Private") }
        }
        HorizontalDivider(color = CC.Card)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (vm.messages.isEmpty()) item { Column(Modifier.padding(top = 24.dp)) { Muted("Try: “Explain how a turbine engine works”, “Turn on Wi-Fi”, “Remind me to call Sam in 2 hours”, “Find all my PDF documents”.") } }
            items(vm.messages.size) { i ->
                val m = vm.messages[i]
                val mine = m.role == "user"
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                    Column(
                        Modifier.widthIn(max = 320.dp).clip(RoundedCornerShape(16.dp)).background(if (mine) CC.Blue.copy(alpha = 0.28f) else CC.Card).padding(12.dp)
                    ) {
                        SelectionContainer { Text(m.text.ifEmpty { if (vm.busy && i == vm.messages.lastIndex) (vm.status.ifEmpty { "…" }) else "" }, fontSize = 15.sp) }
                        if (!mine && m.engine.isNotEmpty()) Muted(m.engine)
                        if (!mine && i == vm.messages.lastIndex && !vm.busy) TextButton(onClick = { vm.regenerate() }) { Icon(Icons.Default.Refresh, null); Text(" Regenerate", fontSize = 12.sp) }
                    }
                }
            }
        }
        if (vm.busy && vm.status.isNotEmpty()) Muted(vm.status)
        Panel(Modifier.padding(vertical = 8.dp)) { CommandBar(vm, hint = "Message…") }
    }

    if (showHistory) {
        var tick by remember { mutableStateOf(0) }
        val convos = remember(tick) { Db.convos() }
        AlertDialog(
            onDismissRequest = { showHistory = false }, title = { Text("Conversations") },
            text = {
                LazyColumn { items(convos.size) { i ->
                    val c = convos[i]
                    Row(Modifier.fillMaxWidth().clickable { vm.loadConvo(c.id); showHistory = false }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(c.title.ifEmpty { "Untitled" }, maxLines = 1); Muted(fmtDate(c.ts)) }
                        IconButton(onClick = { Db.deleteConvo(c.id); if (vm.convoId == c.id) vm.newChat(); tick++ }) { Icon(Icons.Default.Delete, "Delete", tint = CC.Bad) }
                    }
                } }
            },
            confirmButton = { TextButton(onClick = { showHistory = false }) { Text("Close") } }
        )
    }
}
