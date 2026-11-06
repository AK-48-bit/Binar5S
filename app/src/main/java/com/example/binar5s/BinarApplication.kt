package com.example.binar5s

import android.app.Application
import com.example.binar5s.log.Diagnostics
import com.example.binar5s.log.StageJournal
import com.example.binar5s.session.BinarSession
import com.example.binar5s.storage.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The BLE session lives in the [Application], not in an Activity, so that it survives
 * configuration changes and keeps polling while the user switches screens or the app is
 * backgrounded.
 */
class BinarApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.diagnostics.banner("APPLICATION START")
        container.session.start()
    }
}

class AppContainer(application: Application) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val prefs = AppPrefs(application)

    val diagnostics = Diagnostics(application)

    /**
     * Continuous log of operating stages, kept across app runs.
     *
     * Internal storage is authoritative and the shared folder gets a mirror, for the same reason
     * the exchange journal does: the shared folder can be emptied by the system's storage cleaner
     * without the application doing anything wrong.
     */
    val stageJournal = StageJournal(
        directory = StageJournal.directoryFor(application),
        mirrorDirectory = StageJournal.mirrorDirectoryFor(application),
    )

    val session = BinarSession(
        context = application,
        scope = scope,
        prefs = prefs,
        diagnostics = diagnostics,
        stageJournal = stageJournal,
    )
}
