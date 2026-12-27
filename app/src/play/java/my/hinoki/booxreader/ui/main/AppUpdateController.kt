package my.hinoki.booxreader.ui.main

import androidx.appcompat.app.AppCompatActivity

/** Google Play flavor disables self-updating; updates are delivered through Google Play. */
class AppUpdateController(@Suppress("UNUSED_PARAMETER") activity: AppCompatActivity) {
    fun reportPendingUpdateResultIfNeeded() = Unit
    fun checkForUpdates() = Unit
}
