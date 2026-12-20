package app.commandcenter

import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import app.commandcenter.core.Lock
import app.commandcenter.core.Perms
import app.commandcenter.core.Prefs
import app.commandcenter.phone.Phone
import app.commandcenter.ui.AppRoot
import app.commandcenter.ui.AppTheme

class MainActivity : ComponentActivity() {
    private var stoppedAt = 0L

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { Perms.onResult(it) }
    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) Phone.startScreenshot(applicationContext, r.resultCode, r.data!!)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Perms.launcher = { permLauncher.launch(it) }
        if (!Prefs.appLock) Lock.unlocked = true
        setContent {
            AppTheme {
                AppRoot(onRequestScreenCapture = {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    captureLauncher.launch(mpm.createScreenCaptureIntent())
                })
            }
        }
    }

    override fun onStop() { super.onStop(); stoppedAt = System.currentTimeMillis() }

    override fun onStart() {
        // Re-lock after 30 s in the background (must happen before super so the UI sees it)
        if (Prefs.appLock && stoppedAt > 0 && System.currentTimeMillis() - stoppedAt > 30_000) Lock.unlocked = false
        super.onStart()
    }
}
