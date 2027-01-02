package me.magnum.melonds.legend

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import dagger.hilt.android.HiltAndroidApp
import me.magnum.melonds.MelonDSApplication
import me.magnum.melonds.domain.model.rom.Rom
import me.magnum.melonds.ui.emulator.EmulatorActivity
import java.io.File

@HiltAndroidApp
class LegendApplication : MelonDSApplication(), Application.ActivityLifecycleCallbacks {
    private val batteryWatchers = mutableMapOf<Activity, BatterySaveWatcher>()

    override fun onCreate() {
        super.onCreate()
        Language.load(this)
        registerActivityLifecycleCallbacks(this)
    }

    private fun isGame(activity: Activity) = activity is DraSticEmbeddedActivity || activity is EmulatorActivity

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        if (isGame(activity)) DraSticSession.gameCreated(activity)
        if (activity !is EmulatorActivity ||
            !activity.intent.getBooleanExtra(DraSticSession.MELON_CORE, false)) return
        val account = activity.intent.getStringExtra(DraSticSession.CLOUD_ACCOUNT) ?: return
        val baseline = activity.intent.getStringExtra(DraSticSession.CLOUD_BASELINE).orEmpty()
        val continues = activity.intent.getBooleanExtra(DraSticSession.CLOUD_CONTINUES, true)
        batteryWatchers[activity] = BatterySaveWatcher(this, account, baseline, continues,
            DraSticSession.workingSave(this, true)).also { it.start() }
    }

    override fun onActivityDestroyed(activity: Activity) {
        batteryWatchers.remove(activity)?.stop()
        if (isGame(activity)) DraSticSession.gameDestroyed(activity)
    }
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    companion object {
        fun openMelon(context: Context, rom: Rom, working: File) =
            EmulatorActivity.getRomEmulatorActivityIntent(context, rom.copy(batterySaveOverride = Uri.fromFile(working)))
    }
}
