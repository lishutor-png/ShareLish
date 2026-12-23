package com.example

import android.app.Application
import com.example.core.common.AppContainer
import com.example.core.common.DefaultAppContainer
import com.example.core.diagnostics.DebugCrashRecorder
import com.example.core.diagnostics.ShareLishDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ShareLishApplication : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            val crashRecorder = DebugCrashRecorder.createForContext(this, enabled = true)
            ShareLishDiagnostics.attachCrashRecorder(crashRecorder)
            crashRecorder.installUncaughtExceptionHandler(componentLabel = "ShareLishApplication")
        }
        container = DefaultAppContainer(this)
        // Clean orphaned staging .part files and report any interrupted prior transfer honestly.
        appScope.launch {
            runCatching { container.transferRepository.recoverInterruptedTransferIfNeeded() }
            runCatching { container.transferQueueManager.recoverInterruptedJobs() }
        }
    }
}
