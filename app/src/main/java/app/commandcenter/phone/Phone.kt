package app.commandcenter.phone

import android.app.ActivityManager
import android.app.Notification
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.commandcenter.R
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/** Notification access is opt-in (Android Settings). Only an in-memory ring buffer of the last 30 items is kept. */
class NotifListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val e = sbn.notification.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = e.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        synchronized(recent) { recent.add(0, "${appName(sbn.packageName)}: $title — $text"); while (recent.size > 30) recent.removeAt(recent.size - 1) }
    }
    private fun appName(pkg: String) = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (e: Exception) { pkg }
    companion object { val recent = ArrayList<String>() }
}

/** Short-lived foreground service: captures ONE frame of the screen after the user approves the system dialog. */
class ScreenCaptureService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = NotificationManagerCompat.from(this)
        val channel = "alerts"
        val n = NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.ic_notif).setContentTitle("Capturing screenshot…").build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(77, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(77, n)
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        val dm = resources.displayMetrics
        val reader = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 2)
        mp.registerCallback(object : MediaProjection.Callback() {}, Handler(Looper.getMainLooper()))
        val vd = mp.createVirtualDisplay("cc-shot", dm.widthPixels, dm.heightPixels, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null)
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                val img = reader.acquireLatestImage()
                if (img != null) {
                    val p = img.planes[0]; val rowPad = p.rowStride - p.pixelStride * dm.widthPixels
                    val bmp = Bitmap.createBitmap(dm.widthPixels + rowPad / p.pixelStride, dm.heightPixels, Bitmap.Config.ARGB_8888)
                    bmp.copyPixelsFromBuffer(p.buffer); img.close()
                    val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
                    val f = File(dir, "screenshot_${System.currentTimeMillis()}.png")
                    FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    lastPath = f.absolutePath
                }
            } catch (t: Throwable) { lastPath = "error: ${t.message}" }
            vd.release(); mp.stop(); reader.close(); stopForeground(true); stopSelf()
        }, 3000)   // 3 s so the user can switch to the screen they want captured
        return START_NOT_STICKY
    }
    companion object { @Volatile var lastPath: String = "" }
}

/** All direct phone functions. Everything is limited to what unrooted Android 8+ allows; otherwise we open the right Settings page. */
object Phone {
    private fun nf(ctx: Context, i: Intent): Boolean = try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: Exception) { false }

    fun battery(ctx: Context): String {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val sc = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        return "Battery ${lvl * 100 / sc}%${if (charging) " (charging)" else ""}, ${"%.1f".format(temp)}°C"
    }
    fun batteryPct(ctx: Context): Int { val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)); return (i?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0) * 100 / (i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100) }
    fun isCharging(ctx: Context): Boolean { val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)); val s = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1); return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL }

    fun storageFreePct(ctx: Context): Int { val s = StatFs(Environment.getDataDirectory().path); return (s.availableBytes * 100 / s.totalBytes).toInt() }
    fun storage(ctx: Context): String {
        val s = StatFs(Environment.getDataDirectory().path)
        val gb = { b: Long -> "%.1f GB".format(b / 1e9) }
        val app = File(ctx.filesDir, "models").walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return "Storage: ${gb(s.availableBytes)} free of ${gb(s.totalBytes)} (${storageFreePct(ctx)}% free). This app's AI models use ${"%.0f".format(app / 1e6)} MB."
    }
    fun ram(ctx: Context): String {
        val mi = ActivityManager.MemoryInfo(); (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return "RAM: ${mi.availMem / 1_000_000} MB free of ${mi.totalMem / 1_000_000} MB${if (mi.lowMemory) " (low!)" else ""}"
    }
    fun ramFreePct(ctx: Context): Int { val mi = ActivityManager.MemoryInfo(); (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi); return (mi.availMem * 100 / mi.totalMem).toInt() }

    @Suppress("DEPRECATION")
    fun wifiEnabled(ctx: Context) = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled

    @Suppress("DEPRECATION")
    fun wifi(ctx: Context, on: Boolean?): String {
        if (on != null && Build.VERSION.SDK_INT < 29) {
            val ok = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).setWifiEnabled(on)
            return if (ok) "Wi-Fi turned ${if (on) "on" else "off"}." else "Android refused to change Wi-Fi; opening Wi-Fi settings."
                .also { nf(ctx, Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        // Android 10+ forbids apps from toggling Wi-Fi: show the system panel instead.
        val i = if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS)
        nf(ctx, i); return "Opened Wi-Fi controls${if (on != null) " — Android needs you to tap the switch yourself" else ""}."
    }

    @Suppress("DEPRECATION", "MissingPermission")
    fun bluetooth(ctx: Context, on: Boolean?): String {
        if (on != null && Build.VERSION.SDK_INT < 31) {
            val a = BluetoothAdapter.getDefaultAdapter() ?: return "This device has no Bluetooth."
            val ok = if (on) a.enable() else a.disable()
            if (ok) return "Bluetooth turned ${if (on) "on" else "off"}."
        }
        nf(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return "Opened Bluetooth settings (Android restricts direct toggling on this version)."
    }

    private var torchOn = false
    fun flashlight(ctx: Context, on: Boolean?): String {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            val c = cm.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true && c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return "No flashlight found."
        val target = on ?: !torchOn
        cm.setTorchMode(id, target); torchOn = target
        return "Flashlight ${if (target) "on" else "off"}."
    }

    fun volume(ctx: Context, cmd: String): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val n = Regex("(\\d{1,3})").find(cmd)?.value?.toInt()
        when {
            n != null -> am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * n.coerceIn(0, 100) / 100), AudioManager.FLAG_SHOW_UI)
            cmd.contains("mute") -> am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
            cmd.contains("down") || cmd.contains("lower") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            else -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
        }
        return "Media volume is now ${am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max}%."
    }

    fun brightness(ctx: Context, pct: Int): String {
        if (!Settings.System.canWrite(ctx)) {
            nf(ctx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            return "Brightness needs the 'Modify system settings' permission. I opened the screen — enable it, then ask again."
        }
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (255 * pct.coerceIn(1, 100) / 100))
        return "Brightness set to ${pct.coerceIn(1, 100)}%."
    }

    fun launchApp(ctx: Context, name: String): String {
        val n = name.trim().lowercase(Locale.ROOT)
        val special: Intent? = when {
            n.contains("calendar") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALENDAR)
            n.contains("browser") || n == "web" -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER)
            n.contains("contacts") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CONTACTS)
            n.contains("gallery") || n.contains("photos") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY)
            n.contains("maps") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MAPS)
            n.contains("messag") || n == "sms" -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MESSAGING)
            n.contains("email") || n.contains("mail") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_EMAIL)
            n.contains("calculator") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR)
            n.contains("music") -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
            n.contains("setting") -> Intent(Settings.ACTION_SETTINGS)
            n.contains("alarm") || n.contains("clock") -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
            n.contains("dialer") || n.contains("phone") -> Intent(Intent.ACTION_DIAL)
            n.contains("camera") -> Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            else -> null
        }
        if (special != null && nf(ctx, special)) return "Opening ${name.trim()}."
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val hit = apps.firstOrNull { it.first.equals(name.trim(), true) } ?: apps.firstOrNull { it.first.lowercase().contains(n) }
        val intent = hit?.let { pm.getLaunchIntentForPackage(it.second) } ?: return "I couldn't find an app called \"${name.trim()}\"."
        return if (nf(ctx, intent)) "Opening ${hit.first}." else "Could not open ${hit.first}."
    }

    fun notifications(ctx: Context): String {
        val enabled = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        if (!enabled) { nf(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); return "Notification access is off. I opened the Android screen — enable 'AI Command Center' there, then ask again." }
        val list = synchronized(NotifListener.recent) { NotifListener.recent.take(8) }
        return if (list.isEmpty()) "No new notifications captured yet (I only see ones that arrive after access was granted)." else "Latest notifications:\n" + list.joinToString("\n") { "• $it" }
    }

    fun dial(ctx: Context, number: String): String { nf(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))); return "Opened the dialer for $number." }
    @Suppress("MissingPermission")
    fun call(ctx: Context, number: String): String { return if (nf(ctx, Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number))))) "Calling $number…" else dial(ctx, number) }
    fun composeSms(ctx: Context, number: String, body: String): String { nf(ctx, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).putExtra("sms_body", body)); return "Opened the messaging app with your draft for $number." }
    @Suppress("DEPRECATION")
    fun sendSms(ctx: Context, number: String, body: String): String {
        val sm = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        sm.sendMultipartTextMessage(number, null, sm.divideMessage(body), null, null)
        return "SMS sent to $number."
    }

    @Suppress("MissingPermission")
    fun location(ctx: Context): String {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        val loc = lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } ?: return "No recent location fix available. Open a maps app once, then try again."
        return "Location: %.5f, %.5f (±%.0f m). https://maps.google.com/?q=%.5f,%.5f".format(loc.latitude, loc.longitude, loc.accuracy, loc.latitude, loc.longitude)
    }

    fun setAlarm(ctx: Context, hour: Int, minute: Int, label: String): String {
        nf(ctx, Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute).putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, false))
        return "Opening the alarm app for %02d:%02d.".format(hour, minute)
    }

    fun startScreenshot(ctx: Context, code: Int, data: Intent) {
        val i = Intent(ctx, ScreenCaptureService::class.java).putExtra("code", code).putExtra("data", data)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
    }
}
