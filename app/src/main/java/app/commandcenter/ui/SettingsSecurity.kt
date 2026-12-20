@file:OptIn(ExperimentalLayoutApi::class)

package app.commandcenter.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import app.commandcenter.ai.LlamaBridge
import app.commandcenter.ai.ModelManager
import app.commandcenter.ai.Msg
import app.commandcenter.ai.Router
import app.commandcenter.core.Db
import app.commandcenter.core.Lock
import app.commandcenter.core.Perms
import app.commandcenter.core.Prefs
import app.commandcenter.work.Scheduler
import kotlinx.coroutines.launch

@Composable
private fun SwitchRow(label: String, sub: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(label, fontSize = 15.sp); if (sub != null) Muted(sub) }
        Switch(checked, onChange)
    }
}

@Composable
private fun KeyField(label: String, key: String, vm: AppVM) {
    var v by remember { mutableStateOf("") }
    val saved = remember(vm.tick) { Prefs.secret(key).isNotEmpty() }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(v, { v = it }, Modifier.weight(1f), singleLine = true, label = { Text(if (saved) "$label ✓ saved" else label) },
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        TextButton(onClick = { Prefs.setSecret(key, v); v = ""; vm.bump() }) { Text("Save") }
    }
}

@Composable
private fun PrefField(label: String, value: String, onSave: (String) -> Unit) {
    var v by remember(value) { mutableStateOf(value) }
    OutlinedTextField(v, { v = it; onSave(it.trim()) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(label) })
}

@Composable
fun SettingsScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress by ModelManager.progress.collectAsState()
    var test by remember { mutableStateOf("") }
    val usage = remember(vm.tick) { Db.usageSummary() }
    val pickGguf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { scope.launch { try { ModelManager.importGguf(ctx, it); vm.modelError = "" } catch (e: Exception) { vm.modelError = "Import failed: ${e.message}" }; vm.bump() } }
    }

    Screen("Settings", "AI models, providers and routing", back) {
        item {
            Panel {
                H2("Offline models")
                Muted(if (LlamaBridge.available) "On-device engine: ready" else "On-device engine: NOT in this build (run scripts/setup_llama.sh, then rebuild). Cloud providers still work.")
                Muted("Only one local model is loaded at a time to protect the 4 GB RAM.")
                (ModelManager.catalog).forEach { s ->
                    val installed = ModelManager.installed(ctx, s); val p = progress[s.id]
                    Column {
                        Text(s.label, fontSize = 15.sp); Muted("≈${s.sizeMb} MB · context ${s.ctx} tokens · ${if (installed) "installed" else "not installed"}")
                        if (p != null) LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (p != null) OutlinedButton(onClick = { vm.cancelDownload(s) }) { Text("Pause") }
                            else if (!installed) Button(onClick = { vm.download(s) }) { Text(if (java.io.File(ModelManager.dir(ctx), s.file + ".part").exists()) "Resume download" else "Download") }
                            if (installed) OutlinedButton(onClick = { ModelManager.delete(ctx, s); vm.bump() }) { Text("Remove") }
                        }
                    }
                }
                val custom = ModelManager.CUSTOM
                Muted(if (ModelManager.installed(ctx, custom)) "Imported GGUF model: installed (ChatML-format instruct models work best)" else "Or import any small ChatML-format .gguf model you downloaded yourself:")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pickGguf.launch(arrayOf("*/*")) }) { Text("Import .gguf") }
                    if (ModelManager.installed(ctx, custom)) OutlinedButton(onClick = { ModelManager.delete(ctx, custom); vm.bump() }) { Text("Remove") }
                }
                if (vm.modelError.isNotEmpty()) Text(vm.modelError, color = CC.Bad, fontSize = 13.sp)
            }
        }
        item {
            Panel {
                H2("Online providers (optional, free tiers)")
                Muted("Keys are stored encrypted with the Android Keystore. Get free keys at aistudio.google.com (Gemini) and console.groq.com.")
                KeyField("Gemini API key", "gemini", vm)
                PrefField("Gemini model", Prefs.geminiModel) { if (it.isNotEmpty()) Prefs.geminiModel = it }
                KeyField("Groq API key", "groq", vm)
                PrefField("Groq model", Prefs.groqModel) { if (it.isNotEmpty()) Prefs.groqModel = it }
                Muted("Any OpenAI-compatible provider (OpenRouter, Together, Cerebras…):")
                PrefField("Base URL (…/v1)", Prefs.customUrl) { Prefs.customUrl = it }
                PrefField("Model name", Prefs.customModel) { Prefs.customModel = it }
                KeyField("Custom API key", "custom", vm)
            }
        }
        item {
            Panel {
                H2("Routing")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Auto", Prefs.preferredModel == "auto") { Prefs.preferredModel = "auto"; vm.bump() }
                    Router.engines(ctx).filter { it.ready() }.forEach { e -> Pill(e.label.substringBefore(" ("), Prefs.preferredModel == e.id) { Prefs.preferredModel = e.id; vm.bump() } }
                }
                SwitchRow("Use internet AI when online", "Auto mode tries Gemini/Groq first, then offline models", Prefs.onlineEnabled) { Prefs.onlineEnabled = it; vm.bump() }
                SwitchRow("Fall back to another engine on failure", null, Prefs.autoFallback) { Prefs.autoFallback = it; vm.bump() }
                Button(onClick = {
                    scope.launch {
                        test = "Testing…"
                        test = try { val sb = StringBuilder(); var eng = ""
                            Router.complete(ctx, listOf(Msg("user", "Reply with the single word: OK")), null, 12, { eng = it }, { sb.append(it) }); "$eng → ${sb.toString().trim()}" }
                        catch (e: Exception) { "Failed: ${e.message}" }
                    }
                }) { Text("Test active engine") }
                if (test.isNotEmpty()) Text(test, fontSize = 13.sp)
            }
        }
        item {
            Panel {
                H2("AI usage (30 days)")
                if (usage.isEmpty()) Muted("No calls yet.")
                usage.forEach { Muted("${it[0]}: ${it[1]} calls, ${it[2]} failed, ≈${it[3]} tokens") }
            }
        }
    }
}

@Composable
fun SecurityScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pinDialog by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var wipe by remember { mutableStateOf(false) }
    val acts = remember(vm.tick) { Db.activity(40) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let { ctx.contentResolver.openOutputStream(it)?.use { o -> o.write(Db.exportJson().toByteArray()) } }
    }
    val perms = listOf(
        "Microphone (voice)" to Manifest.permission.RECORD_AUDIO, "Notifications" to Manifest.permission.POST_NOTIFICATIONS,
        "Location" to Manifest.permission.ACCESS_FINE_LOCATION, "Make calls" to Manifest.permission.CALL_PHONE, "Send SMS" to Manifest.permission.SEND_SMS
    )

    Screen("Security", "Everything stays on this phone unless you approve otherwise", back) {
        item {
            Panel {
                H2("App lock")
                SwitchRow("PIN lock", "Locks after 30 s in the background", Prefs.appLock) { on -> if (on) pinDialog = true else { Lock.clearPin(); vm.bump() } }
                Muted("Memory, chats and notes are AES-256-GCM encrypted with a Keystore key. API keys too.")
            }
        }
        item {
            Panel {
                H2("Approvals & privacy")
                SwitchRow("Ask before sending data to the cloud", "Per session approval for Gemini/Groq/custom", Prefs.cloudApproval) { Prefs.cloudApproval = it; vm.bump() }
                SwitchRow("Ask before phone-control actions", "Calls, SMS, screenshots, location always ask", Prefs.approveSensitive) { Prefs.approveSensitive = it; vm.bump() }
                SwitchRow("Private conversation mode", "Nothing saved: no history, memory, or activity detail", Prefs.privateMode) { Prefs.privateMode = it; vm.bump() }
            }
        }
        item {
            Panel {
                H2("Permission dashboard")
                perms.forEach { (n, p) -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(n, fontSize = 14.sp); Text(if (Perms.has(ctx, p)) "granted" else "not granted", color = if (Perms.has(ctx, p)) CC.Good else CC.Muted, fontSize = 13.sp) } }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("Modify system settings", fontSize = 14.sp); Text(if (Settings.System.canWrite(ctx)) "granted" else "not granted", color = if (Settings.System.canWrite(ctx)) CC.Good else CC.Muted, fontSize = 13.sp) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("Notification access", fontSize = 14.sp); val on = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName); Text(if (on) "granted" else "not granted", color = if (on) CC.Good else CC.Muted, fontSize = 13.sp) }
                OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) { Text("Open Android app permissions") }
                Muted("Permissions are requested only when a feature needs them.")
            }
        }
        item {
            Panel {
                H2("Your data")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { export.launch("command-center-export.json") }) { Text("Export") }
                    OutlinedButton(onClick = { Db.clearActivity(); vm.bump() }) { Text("Clear history") }
                    Button(onClick = { wipe = true }, colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = CC.Bad)) { Text("Delete all") }
                }
            }
        }
        item {
            Panel {
                H2("Activity history")
                if (acts.isEmpty()) Muted("Nothing recorded.")
                acts.forEach { Muted("${fmtDate(it.ts)} · ${it.actor} · ${it.action}${if (it.detail.isNotEmpty()) ": " + it.detail.take(60) else ""} [${it.status}]") }
            }
        }
    }

    if (pinDialog) AlertDialog(
        onDismissRequest = { pinDialog = false; pin = "" }, title = { Text("Choose a PIN (4–12 digits)") },
        text = { OutlinedTextField(pin, { pin = it.filter(Char::isDigit).take(12) }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)) },
        confirmButton = { TextButton(enabled = pin.length >= 4, onClick = { Lock.setPin(pin); Lock.unlocked = true; pin = ""; pinDialog = false; vm.bump() }) { Text("Set PIN") } },
        dismissButton = { TextButton(onClick = { pinDialog = false; pin = "" }) { Text("Cancel") } })

    if (wipe) AlertDialog(
        onDismissRequest = { wipe = false }, title = { Text("Delete everything?") },
        text = { Text("Conversations, memory, tasks, notes, flashcards, indexed documents and activity will be erased permanently. Downloaded AI models are kept.") },
        confirmButton = { TextButton(onClick = { Db.wipeAll(); vm.newChat(); wipe = false; vm.bump() }) { Text("Delete", color = CC.Bad) } },
        dismissButton = { TextButton(onClick = { wipe = false }) { Text("Cancel") } })
}

@Composable
fun VoiceScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var heard by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    val history = remember(vm.tick) { Db.voiceHistory() }
    val lastReply = vm.messages.lastOrNull { it.role == "assistant" }?.text.orEmpty()

    Screen("Voice", "Push-to-talk · offline when a speech pack is installed", back) {
        item {
            Panel {
                Button(onClick = {
                    if (listening) { vm.voice.stopListening(); listening = false; return@Button }
                    scope.launch {
                        if (!Perms.ensure(ctx, Manifest.permission.RECORD_AUDIO)) { err = "Microphone permission denied."; return@launch }
                        if (!vm.voice.recognitionAvailable()) { err = "No speech recognition service on this phone."; return@launch }
                        err = ""; heard = ""; listening = true
                        vm.voice.listen({ heard = it }, { listening = false; heard = it; if (it.isNotBlank()) vm.send(it, "voice") }, { listening = false; err = it })
                    }
                }) { Text(if (listening) "Listening… tap to stop" else "Tap to talk") }
                if (heard.isNotEmpty()) Text("You: $heard")
                if (err.isNotEmpty()) Text(err, color = CC.Bad, fontSize = 13.sp)
                if (lastReply.isNotEmpty()) { Text("Assistant: ${lastReply.take(400)}", fontSize = 14.sp); Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedButton(onClick = { vm.voice.speak(lastReply) }) { Text("Speak") }; OutlinedButton(onClick = { vm.voice.stopSpeaking() }) { Text("Stop") } } }
            }
        }
        item {
            Panel {
                SwitchRow("Speak every reply", null, Prefs.speakReplies) { Prefs.speakReplies = it; vm.bump() }
                PrefField("Language tag (blank = phone default), e.g. en-US, am-ET", Prefs.voiceLang) { Prefs.voiceLang = it }
                SwitchRow("Wake-word (“Hey assistant”)", "Disabled on purpose: needs always-on microphone, which drains battery and RAM on this phone", false) { }
            }
        }
        item { Panel { H2("Voice history"); if (history.isEmpty()) Muted("No voice conversations yet."); history.take(30).forEach { Muted("${fmtDate(it.ts)} · ${it.text.take(80)}") } } }
    }
}

@Composable
fun AutomationScreen(vm: AppVM, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var cond by remember { mutableStateOf("battery<20") }
    var kind by remember { mutableStateOf("notify") }
    var payload by remember { mutableStateOf("") }
    val autos = remember(vm.tick) { Db.autos() }

    Screen("Automation", "Runs through WorkManager (≈ every 15 min) — Android 8 safe, no always-on service", back) {
        item {
            Panel {
                SwitchRow("Daily summary at 20:00", null, Prefs.dailySummary) { on -> scope.launch { if (on) Perms.ensure(ctx, Manifest.permission.POST_NOTIFICATIONS); Prefs.dailySummary = on; Scheduler.apply(ctx); vm.bump() } }
                SwitchRow("Battery & storage alerts", "Battery ≤15% and free storage ≤10%", Prefs.alertsOn) { on -> scope.launch { if (on) Perms.ensure(ctx, Manifest.permission.POST_NOTIFICATIONS); Prefs.alertsOn = on; Scheduler.apply(ctx); vm.bump() } }
            }
        }
        item {
            Panel {
                H2("New conditional workflow / template")
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("notify", "task", "summary", "template").forEach { Pill(it, kind == it) { kind = it; if (it == "template") cond = "none" else if (cond == "none") cond = "battery<20" } } }
                if (kind != "template") OutlinedTextField(cond, { cond = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Condition: battery<20 · storage<10 · time>=18:30 · wifi==off") })
                OutlinedTextField(payload, { payload = it }, Modifier.fillMaxWidth(), label = { Text(when (kind) { "notify" -> "Notification text"; "task", "template" -> "Tasks, one per line"; else -> "(optional)" }) }, maxLines = 5)
                Button(onClick = {
                    if (name.isBlank()) return@Button
                    scope.launch { if (kind != "template") Perms.ensure(ctx, Manifest.permission.POST_NOTIFICATIONS); Db.addAuto(name.trim(), if (kind == "template") "none" else cond, kind, payload); name = ""; payload = ""; Scheduler.apply(ctx); vm.bump() }
                }) { Text("Save") }
            }
        }
        autos.forEach { a ->
            item(key = a.id) {
                Panel {
                    Text(a.name, fontSize = 15.sp); Muted(if (a.kind == "template") "Template" else "${a.kind} when ${a.condition}")
                    if (a.payload.isNotBlank()) Muted(a.payload.take(120))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (a.kind == "template") Button(onClick = { a.payload.lines().filter { it.isNotBlank() }.forEach { Db.addItem("task", it.trim()) }; vm.bump() }) { Text("Create tasks") }
                        else Switch(a.enabled, { Db.setAutoEnabled(a.id, it); Scheduler.apply(ctx); vm.bump() })
                        TextButton(onClick = { Db.deleteAuto(a.id); Scheduler.apply(ctx); vm.bump() }) { Text("Delete") }
                    }
                }
            }
        }
    }
}
