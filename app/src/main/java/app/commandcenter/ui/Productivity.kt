@file:OptIn(ExperimentalLayoutApi::class)

package app.commandcenter.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.commandcenter.agent.TimeParse
import app.commandcenter.core.Db
import app.commandcenter.core.Item
import app.commandcenter.core.Perms
import app.commandcenter.work.Scheduler
import app.commandcenter.work.Summary
import kotlinx.coroutines.launch

@Composable
fun MoreScreen(go: (String) -> Unit) {
    val items = listOf(
        Triple("Memory", "What I remember about you", "memory"), Triple("Tasks & planner", "Tasks, habits, goals, notes, shopping", "tasks"),
        Triple("Files", "Folders, search, summaries, organise", "files"), Triple("Learning", "Tutor, flashcards, quizzes", "learning"),
        Triple("Research", "Web research with sources", "research"), Triple("Voice", "Push-to-talk and spoken replies", "voice"),
        Triple("Automation", "Summaries, alerts, conditional workflows", "automation"),
        Triple("Settings", "AI models, API keys, routing, usage", "settings"), Triple("Security", "PIN, approvals, permissions, data", "security")
    )
    Screen("More") {
        items.forEach { (t, d, r) -> item { Panel(Modifier.clickable { go(r) }) { Text(t, fontSize = 17.sp); Muted(d) } } }
    }
}

@Composable
fun MemoryScreen(vm: AppVM, back: () -> Unit) {
    var q by remember { mutableStateOf("") }
    var add by remember { mutableStateOf("") }
    var edit by remember { mutableStateOf<app.commandcenter.core.Mem?>(null) }
    var editText by remember { mutableStateOf("") }
    val mems = remember(vm.tick, q) { Db.memories().filter { q.isBlank() || it.text.contains(q, true) } }
    Screen("Memory", "Saved long-term, encrypted on this phone", back) {
        item {
            Panel {
                Muted("Chat history is temporary context. Only what you save here (or tell me to “remember that…”) is kept as long-term memory and used in future answers.")
                OutlinedTextField(add, { add = it }, Modifier.fillMaxWidth(), label = { Text("Add a memory") }, maxLines = 3)
                Button(onClick = { if (add.isNotBlank()) { Db.addMemory(add.trim()); add = ""; vm.bump() } }) { Text("Save") }
            }
        }
        item { OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Search memory") }) }
        item { if (mems.isEmpty()) Muted("No memories yet.") }
        mems.forEach { m ->
            item(key = m.id) {
                Panel {
                    Text(m.text); Muted(fmtDate(m.ts))
                    Row { TextButton(onClick = { edit = m; editText = m.text }) { Text("Edit") }; TextButton(onClick = { Db.deleteMemory(m.id); vm.bump() }) { Text("Delete") } }
                }
            }
        }
    }
    edit?.let { m ->
        AlertDialog(onDismissRequest = { edit = null }, title = { Text("Edit memory") },
            text = { OutlinedTextField(editText, { editText = it }, Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { Db.updateMemory(m.id, editText); edit = null; vm.bump() }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { edit = null }) { Text("Cancel") } })
    }
}

private val kinds = listOf("Planner" to "planner", "Tasks" to "task", "Habits" to "habit", "Goals" to "goal", "Notes" to "note", "Shopping" to "shopping", "Reports" to "report")

@Composable
fun TasksScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf("task") }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var recur by remember { mutableStateOf("") }
    var edit by remember { mutableStateOf<Item?>(null) }
    val list = remember(vm.tick, kind) { if (kind == "planner") emptyList() else if (kind == "report") Db.items("report") + Db.items("summary") else Db.items(kind) }

    Screen("Tasks & planner", null, back) {
        item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { kinds.forEach { (n, k) -> Pill(n, kind == k) { kind = k } } } }
        if (kind == "planner") {
            item { Panel { H2("Today"); Text(Summary.build(ctx), fontSize = 14.sp) } }
            val open = Db.openTasks().filter { it.due > 0 }.groupBy { fmtDay(it.due) }
            item { Panel { H2("Calendar"); if (open.isEmpty()) Muted("No dated tasks. Add a task with a time, e.g. “tomorrow at 7pm”."); open.forEach { (d, l) -> Text(d, color = CC.Blue, fontSize = 14.sp); l.forEach { Muted("   ${it.title} — ${fmtDate(it.due).substringAfterLast(", ")}") } } } }
            return@Screen
        }
        if (kind != "report") item {
            Panel {
                OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), singleLine = kind != "note", label = { Text(when (kind) { "task" -> "Task (add “tomorrow at 7pm” to schedule)"; "habit" -> "Habit"; "goal" -> "Goal"; "shopping" -> "Item"; else -> "Title" }) })
                if (kind == "note") OutlinedTextField(body, { body = it }, Modifier.fillMaxWidth(), label = { Text("Note") }, maxLines = 6)
                if (kind == "task") Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("" to "once", "daily" to "daily", "weekly" to "weekly", "monthly" to "monthly").forEach { (v, n) -> Pill(n, recur == v) { recur = v } } }
                Button(onClick = {
                    if (title.isBlank()) return@Button
                    scope.launch {
                        if (kind == "task") {
                            val hasTime = Regex("(?i)\\b(today|tomorrow|tonight|at \\d|in \\d+ )").containsMatchIn(title)
                            if (hasTime) {
                                val (t, due) = TimeParse.extract(title)
                                Perms.ensure(ctx, android.Manifest.permission.POST_NOTIFICATIONS)
                                val id = Db.addItem("task", t, "", due, 1, recur); Scheduler.scheduleReminder(ctx, id, due)
                            } else Db.addItem("task", title.trim(), "", 0, 1, recur)
                        } else Db.addItem(kind, title.trim(), body.trim())
                        title = ""; body = ""; vm.bump()
                    }
                }) { Text("Add") }
            }
        }
        item { if (list.isEmpty()) Muted("Nothing here yet.") }
        list.forEach { it0 ->
            item(key = it0.id) {
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (kind == "task" || kind == "shopping") Checkbox(it0.done, { Db.toggleDone(it0); vm.bump() })
                        if (kind == "habit") IconButton(onClick = { Db.toggleDone(it0); vm.bump() }) { Icon(Icons.Default.Check, "Done", tint = if (Db.habitDoneToday(it0)) CC.Good else CC.Muted) }
                        Column(Modifier.weight(1f).clickable { if (kind == "note" || kind == "report") edit = it0 }) {
                            Text(it0.title, fontSize = 15.sp, color = if (it0.done) CC.Muted else CC.Text)
                            if (it0.due > 0) Muted((if (it0.recur.isNotEmpty()) "↻ ${it0.recur} · " else "") + fmtDate(it0.due))
                            if (kind == "habit") Muted("Streak: ${it0.streak} day${if (it0.streak == 1) "" else "s"}")
                            if ((kind == "note" || kind == "report") && it0.body.isNotEmpty()) Muted(it0.body.take(140))
                        }
                        IconButton(onClick = { Scheduler.cancelReminder(ctx, it0.id); Db.deleteItem(it0.id); vm.bump() }) { Icon(Icons.Default.Delete, "Delete", tint = CC.Bad) }
                    }
                    if (kind == "goal") {
                        androidx.compose.material3.LinearProgressIndicator(progress = { it0.progress / 100f }, Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Muted("${it0.progress}%"); Row(Modifier.padding(start = 8.dp)) {
                                OutlinedButton(onClick = { Db.setProgress(it0.id, it0.progress - 10); vm.bump() }) { Text("−10") }
                                OutlinedButton(onClick = { Db.setProgress(it0.id, it0.progress + 10); vm.bump() }, modifier = Modifier.padding(start = 6.dp)) { Text("+10") }
                            }
                        }
                    }
                }
            }
        }
    }
    edit?.let { m ->
        AlertDialog(onDismissRequest = { edit = null }, title = { Text(m.title) },
            text = { androidx.compose.foundation.lazy.LazyColumn { item { androidx.compose.foundation.text.selection.SelectionContainer { Text(m.body.ifEmpty { "(empty)" }) } } } },
            confirmButton = { TextButton(onClick = { edit = null }) { Text("Close") } })
    }
}
