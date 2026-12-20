package app.commandcenter

import android.app.Application
import app.commandcenter.core.Db
import app.commandcenter.core.Prefs
import app.commandcenter.work.Notifier
import app.commandcenter.work.Scheduler

class CommandCenterApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Db.init(this)
        Notifier.channels(this)
        Scheduler.apply(this)
        Scheduler.recover(this)
    }
}
