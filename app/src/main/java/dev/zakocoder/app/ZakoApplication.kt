package dev.zakocoder.app

import android.app.Application

class ZakoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val reports = dev.zakocoder.app.diagnostics.CrashReports(java.io.File(noBackupFilesDir, "crash-reports"))
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                reports.record(error, thread === android.os.Looper.getMainLooper().thread)
            } catch (_: Throwable) {
                // A crash-path storage failure must never obscure or delay the original failure.
            } finally {
                if (previous != null) previous.uncaughtException(thread, error)
                else { android.os.Process.killProcess(android.os.Process.myPid()); kotlin.system.exitProcess(10) }
            }
        }
    }

    // Create the workbench only when an application consumer needs it.
    private val workbenchDelegate = lazy { Workbench(this) }
    val workbench: Workbench get() = workbenchDelegate.value
}
