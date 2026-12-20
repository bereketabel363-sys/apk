@file:OptIn(ExperimentalLayoutApi::class)

package app.commandcenter.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.commandcenter.agent.Agent
import app.commandcenter.core.Approvals
import app.commandcenter.core.Db
import app.commandcenter.core.DocRow
import app.commandcenter.docs.Docs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FilesScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var q by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf("") }
    var cat by remember { mutableStateOf("All") }
    var msg by remember { mutableStateOf("") }
    val folders = remember(vm.tick) { Docs.folders() }
    val docs = remember(vm.tick) { Db.docs() }
    val results = remember(vm.tick, q, cat) {
        val base = if (q.isBlank()) docs else (Db.docByName(q) + Db.searchChunks(q, 8).mapNotNull { c -> docs.firstOrNull { it.id == c.docId } }).distinctBy { it.id }
        base.filter { cat == "All" || it.category == cat }
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            Docs.addFolder(it); vm.bump()
        }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            try { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
            val name = androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, it)?.name ?: "file"
            scope.launch { progress = "Indexing $name…"; Docs.ingest(ctx, it, name); progress = ""; vm.bump() }
        }
    }

    Screen("Files", "Only folders you choose. No broad storage permission needed.", back) {
        item {
            Panel {
                H2("Folders")
                if (folders.isEmpty()) Muted("No folders yet.")
                folders.forEach { f ->
                    Column {
                        Text(Uri.decode(f.lastPathSegment ?: f.toString()), fontSize = 14.sp)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { scope.launch { try { val r = Docs.scan(ctx, f) { progress = "Indexing $it…" }; msg = "Scanned ${r.seen} files, indexed ${r.indexed} new. " + r.byCategory.entries.joinToString { "${it.key}: ${it.value}" } } catch (e: Exception) { msg = "Scan failed: ${e.message}" }; progress = ""; vm.bump() } }) { Text("Scan", fontSize = 12.sp) }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    val prev = Docs.previewOrganize(ctx, f)
                                    if (prev.isEmpty()) { msg = "No loose files at the top level of that folder."; return@launch }
                                    val ok = Approvals.request("Organise this folder?", "Loose files will be moved into sub-folders: " + prev.entries.joinToString { "${it.key} (${it.value})" } + ". Files are moved, not deleted.", null)
                                    if (ok) { val (m, fl) = Docs.organize(ctx, f); msg = "Moved $m files" + if (fl > 0) ", $fl could not be moved (the storage provider may not support moving)." else "."; vm.bump() }
                                }
                            }) { Text("Organise", fontSize = 12.sp) }
                            TextButton(onClick = { Docs.removeFolder(f); vm.bump() }) { Text("Remove", fontSize = 12.sp) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pickFolder.launch(null) }) { Text("Add folder") }
                    OutlinedButton(onClick = { pickFile.launch(arrayOf("*/*")) }) { Text("Add file") }
                }
                if (progress.isNotEmpty()) Muted(progress)
                if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp)
            }
        }
        item {
            Panel {
                OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Search names and contents") })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("All", "Documents", "Images", "Code", "Web", "Audio", "Video", "Archives", "Other").forEach { Pill(it, cat == it) { cat = it } } }
                Muted("${results.size} of ${docs.size} indexed files")
            }
        }
        results.take(60).forEach { d ->
            item(key = d.id) {
                Panel {
                    Text(d.name, fontSize = 15.sp); Muted("${d.category} · ${if (d.chars > 0) "${d.chars / 1000}k chars indexed" else "not text-searchable"}")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (d.chars > 0) {
                            OutlinedButton(onClick = { vm.docTask(d, "Summarize this document in 5 bullet points.") }) { Text("Summarize", fontSize = 12.sp) }
                            OutlinedButton(onClick = { vm.docTask(d, "Extract the key notes and definitions as short bullets.") }) { Text("Notes", fontSize = 12.sp) }
                            OutlinedButton(onClick = { vm.docTask(d, "Write a short structured report: purpose, key points, conclusion.") }) { Text("Report", fontSize = 12.sp) }
                            OutlinedButton(onClick = { vm.docTask(d, "Create 5 flashcards in the format 'Q: question | A: answer'.") }) { Text("Flashcards", fontSize = 12.sp) }
                        }
                        if (d.category == "Images") OutlinedButton(onClick = { vm.describeImage(d) }) { Text("Describe", fontSize = 12.sp) }
                        TextButton(onClick = { Db.deleteDoc(d.id); vm.bump() }) { Text("Un-index", fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}

private fun parseCards(text: String): List<Pair<String, String>> {
    val out = ArrayList<Pair<String, String>>()
    Regex("(?im)^\\s*(?:\\d+[.)]\\s*)?\\**Q[:：]\\**\\s*(.+?)\\s*\\|\\s*\\**A[:：]\\**\\s*(.+)$").findAll(text).forEach { out.add(it.groupValues[1].trim() to it.groupValues[2].trim()) }
    if (out.isEmpty()) Regex("(?im)^\\s*(?:\\d+[.)]\\s*)?\\**Q[:：]\\**\\s*(.+?)\\s*\\n\\s*\\**A[:：]\\**\\s*(.+)$").findAll(text).forEach { out.add(it.groupValues[1].trim() to it.groupValues[2].trim()) }
    return out
}

@Composable
fun LearningScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    var topic by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("General") }
    var flipped by remember { mutableStateOf(setOf<Long>()) }
    var note by remember { mutableStateOf("") }
    val cards = remember(vm.tick) { Db.cards() }
    val modes = mapOf(
        "General" to "", "English" to " (I am practising English: simple vocabulary, correct my mistakes)",
        "Programming" to " (programming tutor: short code examples)", "Aviation" to " (aviation maintenance / avionics, exam-oriented, technical but simple)"
    )
    fun ask(kind: String) {
        if (topic.isBlank()) return
        val ctxTxt = modes[mode].orEmpty()
        val prompt = when (kind) {
            "explain" -> "Explain simply: $topic$ctxTxt"
            "cards" -> "Create 6 flashcards about: $topic$ctxTxt. One per line in the format 'Q: question | A: answer'."
            "quiz" -> "Write a 5-question multiple-choice quiz about: $topic$ctxTxt. Put the answer key at the end."
            else -> "Create a 7-day study timetable (about 45 minutes per day) to learn: $topic$ctxTxt. One line per day starting with '- '."
        }
        vm.send(prompt, "text", Agent.STUDY); vm.pendingNav = "chat"
    }
    val total = cards.sumOf { it.seen }; val known = cards.sumOf { it.known }

    Screen("Learning", "Tutor · flashcards · quizzes · study plans", back) {
        item {
            Panel {
                OutlinedTextField(topic, { topic = it }, Modifier.fillMaxWidth(), label = { Text("Topic or concept") }, maxLines = 3)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { modes.keys.forEach { Pill(it, mode == it) { mode = it } } }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { ask("explain") }, enabled = !vm.busy) { Text("Explain", fontSize = 12.sp) }
                    Button(onClick = { ask("cards") }, enabled = !vm.busy) { Text("Flashcards", fontSize = 12.sp) }
                    Button(onClick = { ask("quiz") }, enabled = !vm.busy) { Text("Quiz", fontSize = 12.sp) }
                    Button(onClick = { ask("plan") }, enabled = !vm.busy) { Text("Study plan", fontSize = 12.sp) }
                }
                Muted("To learn from a PDF: Files → pick it → Flashcards / Notes.")
            }
        }
        item {
            Panel {
                H2("Save last answer")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val txt = vm.messages.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                        val found = parseCards(txt); found.forEach { (q, a) -> Db.addCard(topic.ifBlank { "General" }, q, a) }
                        note = if (found.isEmpty()) "No “Q: … | A: …” cards found in the last answer." else "Saved ${found.size} flashcards."; vm.bump()
                    }) { Text("As flashcards", fontSize = 12.sp) }
                    OutlinedButton(onClick = {
                        val txt = vm.messages.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                        val lines = txt.lines().map { it.trim() }.filter { it.startsWith("- ") || it.startsWith("• ") }.map { it.drop(2) }
                        lines.forEach { Db.addItem("task", it.take(120)) }; note = "Added ${lines.size} study tasks."; vm.bump()
                    }) { Text("As tasks", fontSize = 12.sp) }
                }
                if (note.isNotEmpty()) Muted(note)
            }
        }
        item { Panel { H2("Progress"); Muted("${cards.size} cards · reviewed $total times · ${if (total > 0) known * 100 / total else 0}% recalled") } }
        cards.take(40).forEach { c ->
            item(key = c.id) {
                Panel {
                    Muted(c.topic)
                    Text(c.q, fontSize = 15.sp)
                    if (c.id in flipped) {
                        Text(c.a, color = CC.Good, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { Db.markCard(c.id, true); flipped = flipped - c.id; vm.bump() }) { Text("Knew it") }
                            OutlinedButton(onClick = { Db.markCard(c.id, false); flipped = flipped - c.id; vm.bump() }) { Text("Again") }
                        }
                    } else Row { OutlinedButton(onClick = { flipped = flipped + c.id }) { Text("Show answer") }; TextButton(onClick = { Db.deleteCard(c.id); vm.bump() }) { Text("Delete") } }
                }
            }
        }
    }
}

@Composable
fun ResearchScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    var q by remember { mutableStateOf("") }
    var local by remember { mutableStateOf("") }
    val reports = remember(vm.tick) { Db.items("report").filter { it.title.startsWith("Research") } }
    val sources = remember(vm.tick) { Db.sources(20) }
    var localHits by remember { mutableStateOf<List<app.commandcenter.core.Chunk>>(emptyList()) }

    Screen("Research", "Online: search → read → compare → cite. Offline: your saved documents.", back) {
        item {
            Panel {
                OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), label = { Text("Research question or business idea") }, maxLines = 3)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { if (q.isNotBlank()) { vm.send(q, "text", Agent.RESEARCH); vm.pendingNav = "chat" } }, enabled = !vm.busy) { Text("Research") }
                    OutlinedButton(onClick = { if (q.isNotBlank()) { vm.send("Compare competitors and market for: $q", "text", Agent.RESEARCH); vm.pendingNav = "chat" } }, enabled = !vm.busy) { Text("Competitors") }
                }
                Muted("Pages you read are saved to your documents so they're searchable offline later. Always verify important facts.")
            }
        }
        item {
            Panel {
                H2("Search saved knowledge (offline)")
                OutlinedTextField(local, { local = it }, Modifier.fillMaxWidth(), singleLine = true)
                Button(onClick = { localHits = Db.searchChunks(local, 6) }) { Text("Search") }
                localHits.forEach { Text("• [${it.docName}] ${it.body.take(160).replace('\n', ' ')}…", fontSize = 13.sp) }
            }
        }
        if (reports.isNotEmpty()) item { Panel { H2("Saved reports"); reports.take(8).forEach { r -> Column { Text(r.title, fontSize = 14.sp); Muted(fmtDate(r.ts)) } } ; Muted("Open them in Tasks & planner → Reports.") } }
        if (sources.isNotEmpty()) item {
            Panel {
                H2("Sources used")
                sources.forEach { s -> TextButton(onClick = { try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { } }) { Text(s.title.take(60), fontSize = 12.sp) } }
            }
        }
    }
}
