package app.commandcenter.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.commandcenter.agent.ScreenshotRequest
import app.commandcenter.core.Approvals
import app.commandcenter.core.Lock
import app.commandcenter.core.Prefs

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("home", "Home", Icons.Default.Home),
    Tab("chat", "AI Chat", Icons.Default.Face),
    Tab("agents", "Agents", Icons.Default.Person),
    Tab("phone", "Phone", Icons.Default.Phone),
    Tab("more", "More", Icons.Default.Menu),
)

@Composable
fun AppRoot(onRequestScreenCapture: () -> Unit) {
    val vm: AppVM = viewModel()
    var unlocked by remember { mutableStateOf(Lock.unlocked || !Prefs.appLock) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val ob = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_START) unlocked = Lock.unlocked || !Prefs.appLock }
        owner.lifecycle.addObserver(ob); onDispose { owner.lifecycle.removeObserver(ob) }
    }
    if (!unlocked) { LockScreen { unlocked = true }; return }

    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: "home"
    val selected = if (tabs.any { it.route == route }) route else "more"

    fun go(r: String) {
        if (tabs.any { it.route == r }) nav.navigate(r) { popUpTo("home") { saveState = true }; launchSingleTop = true; restoreState = true }
        else nav.navigate(r) { launchSingleTop = true }
    }

    LaunchedEffect(vm.pendingNav) { vm.pendingNav?.let { go(it); vm.pendingNav = null } }
    val shot by ScreenshotRequest.requested.collectAsState()
    LaunchedEffect(shot) { if (shot) { ScreenshotRequest.requested.value = false; onRequestScreenCapture() } }

    Scaffold(
        containerColor = CC.Navy,
        bottomBar = {
            NavigationBar(containerColor = CC.Surface) {
                tabs.forEach { t ->
                    NavigationBarItem(
                        selected = selected == t.route, onClick = { go(t.route) },
                        icon = { Icon(t.icon, t.label) }, label = { Text(t.label) },
                        colors = NavigationBarItemDefaults.colors(indicatorColor = CC.Blue.copy(alpha = 0.25f), selectedIconColor = CC.Blue, selectedTextColor = CC.Blue, unselectedIconColor = CC.Muted, unselectedTextColor = CC.Muted)
                    )
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            val back = { nav.popBackStack(); Unit }
            NavHost(nav, startDestination = "home") {
                composable("home") { HomeScreen(vm, ::go) }
                composable("chat") { ChatScreen(vm) }
                composable("agents") { AgentsScreen(vm, ::go) }
                composable("phone") { PhoneScreen(vm) }
                composable("more") { MoreScreen(::go) }
                composable("memory") { MemoryScreen(vm, back) }
                composable("tasks") { TasksScreen(vm, back) }
                composable("files") { FilesScreen(vm, back) }
                composable("learning") { LearningScreen(vm, back) }
                composable("research") { ResearchScreen(vm, back) }
                composable("voice") { VoiceScreen(vm, back) }
                composable("automation") { AutomationScreen(vm, back) }
                composable("settings") { SettingsScreen(vm, back) }
                composable("security") { SecurityScreen(vm, back) }
            }
        }
    }

    val req by Approvals.pending.collectAsState()
    req?.let { r ->
        AlertDialog(
            onDismissRequest = { Approvals.resolve(r, false, false) },
            title = { Text(r.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.detail)
                    if (r.sessionKey != null) TextButton(onClick = { Approvals.resolve(r, true, true) }) { Text("Allow for this session") }
                }
            },
            confirmButton = { Button(onClick = { Approvals.resolve(r, true, false) }) { Text("Allow once") } },
            dismissButton = { TextButton(onClick = { Approvals.resolve(r, false, false) }) { Text("Deny") } }
        )
    }
}

@Composable
fun LockScreen(onUnlock: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("AI Command Center", color = CC.Text, style = androidx.compose.material3.MaterialTheme.typography.headlineSmall)
            Muted("Enter your PIN")
            OutlinedTextField(
                value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(12); err = "" }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
            )
            if (err.isNotEmpty()) Text(err, color = CC.Bad)
            Button(onClick = { val e = Lock.verify(pin); if (e == null) onUnlock() else { err = e; pin = "" } }, enabled = pin.length >= 4) { Text("Unlock") }
        }
    }
}
