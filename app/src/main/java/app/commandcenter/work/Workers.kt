package app.commandcenter.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.commandcenter.MainActivity
import app.commandcenter.R
import app.commandcenter.core.Db
import app.commandcenter.core.Perms
import app.commandcenter.core.Prefs
import app.commandcenter.phone.Phone
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object Notifier {
    fun channels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("reminders", "Reminders", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel("alerts", "Alerts and summaries", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun post(ctx: Context, channel: String, id: Int, title: String, text: String) {
        if (!Perms.has(ctx, android.Manifest.permission.POST_NOTIFICATIONS)) return
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_notif).setContentTitle(title).setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(600))).setContentIntent(pi).setAutoCancel(true).build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (e: SecurityException) { }
    }
}

/** Deterministic daily summary: works fully offline and never needs the LLM. */
object Summary {
    private val fmt get() = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault())

    fun taskLines(): String {
        val t = Db.openTasks()
        return if (t.isEmpty()) "(no open tasks)" else t.take(15).joinToString("\n") { "- " + it.title + if (it.due > 0) " (due ${fmt.format(Date(it.due))})" else "" }
    }

    fun build(ctx: Context): String {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59) }
        val open = Db.openTasks()
        val overdue = open.filter { it.due in 1 until now }
        val today = open.filter { it.due in now..cal.timeInMillis }
        val later = open.filter { it.due > cal.timeInMillis }.take(3)
        val habits = Db.items("habit")
        val sb = StringBuilder("Summary for ${SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date())}\n\n")
        sb.append("Overdue (${overdue.size})\n").append(if (overdue.isEmpty()) "• none\n" else overdue.joinToString("") { "• ${it.title}\n" })
        sb.append("\nToday (${today.size})\n").append(if (today.isEmpty()) "• nothing scheduled\n" else today.joinToString("") { "• ${it.title} — ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it.due))}\n" })
        if (later.isNotEmpty()) sb.append("\nComing up\n").append(later.joinToString("") { "• ${it.title} — ${fmt.format(Date(it.due))}\n" })
        if (habits.isNotEmpty()) sb.append("\nHabits\n").append(habits.joinToString("") { "• ${it.title}: ${if (Db.habitDoneToday(it)) "done" else "not yet"} (streak ${it.streak})\n" })
        val acts = Db.activity(200).count { now - it.ts < 86_400_000L }
        sb.append("\nPhone: ").append(Phone.battery(ctx)).append(". ").append(Phone.storage(ctx).substringBefore(". This"))
        sb.append("\nAssistant actions in the last 24 h: $acts")
        return sb.toString()
    }
}

object Scheduler {
    fun apply(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (Prefs.dailySummary) {
            val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 20); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }
            if (c.timeInMillis < System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1)
            wm.enqueueUniquePeriodicWork("daily_summary", ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<SummaryWorker>(24, TimeUnit.HOURS).setInitialDelay(c.timeInMillis - System.currentTimeMillis(), TimeUnit.MILLISECONDS).build())
        } else wm.cancelUniqueWork("daily_summary")

        if (Prefs.alertsOn || Db.autos().any { it.enabled })
            wm.enqueueUniquePeriodicWork("alerts", ExistingPeriodicWorkPolicy.UPDATE, PeriodicWorkRequestBuilder<AlertWorker>(15, TimeUnit.MINUTES).build())
        else wm.cancelUniqueWork("alerts")
    }

    fun scheduleReminder(ctx: Context, itemId: Long, due: Long) {
        val wait = maxOf(0L, due - System.currentTimeMillis())
        WorkManager.getInstance(ctx).enqueueUniqueWork("rem_$itemId", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ReminderWorker>().setInitialDelay(wait, TimeUnit.MILLISECONDS).setInputData(Data.Builder().putLong("id", itemId).build()).build())
    }

    fun cancelReminder(ctx: Context, itemId: Long) { WorkManager.getInstance(ctx).cancelUniqueWork("rem_$itemId") }

    /** Automatic task recovery: anything due that was never delivered (phone off, process killed) is re-queued. */
    fun recover(ctx: Context) {
        try { Db.overdueUnnotified().forEach { scheduleReminder(ctx, it.id, it.due) } } catch (e: Exception) { }
    }
}

class ReminderWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong("id", 0)
        val it = Db.item(id) ?: return Result.success()
        if (it.done) return Result.success()
        Notifier.post(applicationContext, "reminders", (id % 100000).toInt(), "Reminder", it.title)
        Db.log("system", "reminder fired", it.title)
        if (it.recur.isNotEmpty()) {
            val next = Db.advance(it.due, it.recur); Db.setItemDue(id, next, false); Scheduler.scheduleReminder(applicationContext, id, next)
        } else Db.markNotified(id)
        return Result.success()
    }
}

class SummaryWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val text = Summary.build(applicationContext)
        Db.addItem("summary", "Daily summary " + SimpleDateFormat("d MMM", Locale.getDefault()).format(Date()), text)
        Notifier.post(applicationContext, "alerts", 5001, "Your daily summary", text.lines().drop(2).take(4).joinToString(" · ").take(200))
        return Result.success()
    }
}

/** Battery/storage alerts + conditional workflows. Runs every ~15 min through WorkManager (Android 8 safe — no background service). */
class AlertWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private fun cooldown(key: String, hours: Int): Boolean {
        val last = Prefs.getLong("alert_$key"); val now = System.currentTimeMillis()
        if (now - last < hours * 3_600_000L) return false
        Prefs.putLong("alert_$key", now); return true
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val bat = Phone.batteryPct(ctx); val charging = Phone.isCharging(ctx); val free = Phone.storageFreePct(ctx)
        if (Prefs.alertsOn) {
            if (bat <= 15 && !charging && cooldown("battery", 3)) Notifier.post(ctx, "alerts", 5002, "Battery low", "Battery is at $bat%. Plug in soon.")
            if (free <= 10 && cooldown("storage", 12)) Notifier.post(ctx, "alerts", 5003, "Storage almost full", "Only $free% free. Open Files to find large or duplicate documents.")
        }
        val now = Calendar.getInstance()
        for (a in Db.autos().filter { it.enabled }) {
            val c = a.parsed()
            val hit = when (c.first) {
                "battery" -> bat < c.second.toInt() && !charging
                "storage" -> free < c.second.toInt()
                "time" -> now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE) >= c.second.toInt()
                "wifi" -> Phone.wifiEnabled(ctx) == (c.second.toInt() == 1)
                else -> false
            }
            val minGap = if (c.first == "time") 20 * 3_600_000L else 6 * 3_600_000L
            if (hit && System.currentTimeMillis() - a.lastRun > minGap) {
                when (a.kind) {
                    "notify" -> Notifier.post(ctx, "alerts", 6000 + (a.id % 900).toInt(), a.name, a.payload)
                    "task" -> a.payload.lines().filter { it.isNotBlank() }.forEach { Db.addItem("task", it.trim()) }
                    "summary" -> Notifier.post(ctx, "alerts", 5001, a.name, Summary.build(ctx).take(300))
                }
                Db.autoRan(a.id); Db.log("automation", a.name, "condition met")
            }
        }
        Scheduler.recover(ctx)
        return Result.success()
    }
}

/** "battery<20", "storage<10", "time>=18:30", "wifi==off" → (kind, number) */
fun app.commandcenter.core.Auto.parsed(): Pair<String, String> {
    val c = condition.replace(" ", "").lowercase()
    Regex("battery<(\\d+)").find(c)?.let { return "battery" to it.groupValues[1] }
    Regex("storage<(\\d+)").find(c)?.let { return "storage" to it.groupValues[1] }
    Regex("time>=(\\d{1,2}):(\\d{2})").find(c)?.let { return "time" to (it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt()).toString() }
    Regex("wifi==(on|off)").find(c)?.let { return "wifi" to (if (it.groupValues[1] == "on") "1" else "0") }
    return "none" to "0"
}
