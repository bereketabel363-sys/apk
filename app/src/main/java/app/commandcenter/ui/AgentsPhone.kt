@file:OptIn(ExperimentalLayoutApi::class)

package app.commandcenter.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.commandcenter.agent.Agent
import app.commandcenter.agent.Commands
import app.commandcenter.agent.Orchestrator
import app.commandcenter.agent.Workflows
import app.commandcenter.core.Db
import app.commandcenter.phone.Phone
import kotlinx.coroutines.launch

@Composable
fun AgentsScreen(vm: AppVM, go: (String) -> Unit) {
    var input by remember { mutableStateOf("") }
    val history = remember(vm.tick) { Db.activity(25, "agent:") }
    Screen("Agents", "One local model, many specialist roles — run in sequence, not in parallel") {
        item {
            Panel {
                H2("Specialist team")
                Agent.entries.forEach { a ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        androidx.compose.foundation.layout.Column(Modifier.weight(1f)) { Text(a.label, fontSize = 15.sp); Muted(a.blurb) }
                        OutlinedButton(onClick = { vm.forcedAgent = if (a == Agent.MANAGER) null else a; go("chat") }) { Text("Ask", fontSize = 12.sp) }
                    }
                }
            }
        }
        item {
            Panel {
                H2("Workflows")
                OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), label = { Text("Topic / goal") }, maxLines = 3)
                Workflows.all.forEach { wf ->
                    androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(wf.name, fontSize = 15.sp); Muted(wf.desc + "  (" + wf.steps.joinToString(" → ") { it.first.label.substringBefore(" ") } + ")")
                        Button(onClick = { if (input.isNotBlank() || wf.name == "Plan my week") { vm.runWorkflow(wf, input.ifBlank { "this week" }); go("chat") } }, enabled = !vm.busy) { Text("Run", fontSize = 12.sp) }
                    }
                }
            }
        }
        item {
            Panel {
                H2("Execution history")
                if (history.isEmpty()) Muted("Nothing yet.")
                history.forEach { Muted("${fmtDate(it.ts)} · ${it.actor.removePrefix("agent:")} · ${it.action}${if (it.detail.isNotEmpty()) " — " + it.detail.take(50) else ""}") }
            }
        }
    }
}

@Composable
fun PhoneScreen(vm: AppVM) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf("") }
    var number by remember { mutableStateOf("") }
    var smsBody by remember { mutableStateOf("") }
    var appName by remember { mutableStateOf("") }
    var bright by remember { mutableFloatStateOf(60f) }
    val hooks = remember { Orchestrator.Hooks({}) }

    fun run(cmd: String) { scope.launch { result = Commands.run(ctx, cmd, hooks)?.text ?: "Not understood."; vm.bump() } }

    Screen("Phone Control", "Only what Android permits without root. Sensitive actions ask first.") {
        item {
            Panel {
                H2("Live status")
                Text(Phone.battery(ctx)); Text(Phone.storage(ctx), fontSize = 13.sp); Text(Phone.ram(ctx), fontSize = 13.sp)
                Muted("Wi-Fi: ${if (Phone.wifiEnabled(ctx)) "on" else "off"}")
            }
        }
        item {
            Panel {
                H2("Controls")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { run("open wifi settings") }) { Text("Wi-Fi") }
                    Button(onClick = { run("open bluetooth settings") }) { Text("Bluetooth") }
                    Button(onClick = { run("toggle flashlight") }) { Text("Flashlight") }
                    Button(onClick = { run("volume up") }) { Text("Vol +") }
                    Button(onClick = { run("volume down") }) { Text("Vol −") }
                    Button(onClick = { run("mute volume") }) { Text("Mute") }
                    Button(onClick = { run("show notifications") }) { Text("Notifications") }
                    Button(onClick = { run("where am i") }) { Text("Location") }
                    Button(onClick = { run("take a screenshot") }) { Text("Screenshot") }
                    Button(onClick = { run("check storage") }) { Text("Storage") }
                    Button(onClick = { run("check battery") }) { Text("Battery") }
                }
                Text("Brightness ${bright.toInt()}%", fontSize = 13.sp)
                Slider(bright, { bright = it }, valueRange = 1f..100f, onValueChangeFinished = { run("set brightness to ${bright.toInt()}") })
            }
        }
        item {
            Panel {
                H2("Apps")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(appName, { appName = it }, Modifier.weight(1f), singleLine = true, label = { Text("App name") })
                    Button(onClick = { if (appName.isNotBlank()) run("open $appName") }) { Text("Open") }
                }
            }
        }
        item {
            Panel {
                H2("Call & SMS")
                OutlinedTextField(number, { number = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Phone number") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                OutlinedTextField(smsBody, { smsBody = it }, Modifier.fillMaxWidth(), label = { Text("Message") }, maxLines = 3)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { if (number.isNotBlank()) run("call $number") }) { Text("Call") }
                    Button(onClick = { if (number.isNotBlank() && smsBody.isNotBlank()) run("text $number saying $smsBody") }) { Text("Send SMS") }
                    OutlinedButton(onClick = { if (number.isNotBlank()) result = Phone.composeSms(ctx, number, smsBody) }) { Text("Draft") }
                }
                Muted("Calls and SMS always require your approval first.")
            }
        }
        if (result.isNotEmpty()) item { Panel { H2("Result"); Text(result) } }
    }
}
