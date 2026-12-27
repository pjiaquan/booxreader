package my.hinoki.booxreader.ui.main

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.launch
import my.hinoki.booxreader.BuildConfig
import my.hinoki.booxreader.R
import my.hinoki.booxreader.data.repo.GitHubRelease
import my.hinoki.booxreader.data.repo.GitHubUpdateRepository
import my.hinoki.booxreader.data.settings.ReaderSettings
import my.hinoki.booxreader.data.settings.SharedPreferencesStorage

/** GitHub flavor self-updater that downloads and installs APK updates from GitHub Releases. */
class AppUpdateController(private val activity: AppCompatActivity) {

    private val updateRepository: GitHubUpdateRepository by lazy {
        GitHubUpdateRepository(activity.applicationContext)
    }

    private val updateStatusPrefs by lazy {
        activity.getSharedPreferences(UPDATE_STATUS_PREFS, Context.MODE_PRIVATE)
    }

    private var pendingUpdateApkFile: File? = null
    private var pendingUpdateTagName: String? = null

    private val requestInstallUnknownAppsLauncher =
            activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                val file = pendingUpdateApkFile ?: return@registerForActivityResult
                val targetTagName = pendingUpdateTagName ?: return@registerForActivityResult
                if (canInstallUnknownApps()) {
                    launchApkInstaller(file, targetTagName)
                } else {
                    Toast.makeText(
                                    activity,
                                    R.string.update_install_permission_required,
                                    Toast.LENGTH_LONG
                            )
                            .show()
                }
            }

    private val installApkLauncher =
            activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                reportPendingUpdateResultIfNeeded()
            }

    fun reportPendingUpdateResultIfNeeded() {
        val pendingVersion = getPendingUpdateTargetVersion() ?: return
        if (isCurrentVersionAtLeast(pendingVersion)) {
            Toast.makeText(
                            activity,
                            activity.getString(R.string.update_install_success, pendingVersion),
                            Toast.LENGTH_LONG
                    )
                    .show()
        } else {
            Toast.makeText(
                            activity,
                            R.string.update_install_failed_or_cancelled,
                            Toast.LENGTH_SHORT
                    )
                    .show()
        }
        clearPendingUpdateTargetVersion()
    }

    fun checkForUpdates() {
        val settings =
                ReaderSettings.fromStorage(
                        SharedPreferencesStorage(
                                activity.getSharedPreferences(
                                        ReaderSettings.PREFS_NAME,
                                        Context.MODE_PRIVATE
                                )
                        )
                )
        if (!settings.autoCheckUpdates) return

        val updatePrefs = activity.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)

        // Throttle: only check once every 24 hours.
        val lastCheckedMs = updatePrefs.getLong("last_checked_ms", 0L)
        val now = System.currentTimeMillis()
        if (now - lastCheckedMs < 24 * 60 * 60 * 1000L) return

        activity.lifecycleScope.launch {
            val release = updateRepository.fetchLatestRelease() ?: return@launch
            updatePrefs.edit().putLong("last_checked_ms", System.currentTimeMillis()).apply()

            if (!updateRepository.isNewerVersion(release.tagName)) return@launch

            // Skip if the user already dismissed this exact release version.
            val skippedTag = updatePrefs.getString("skipped_tag", null)
            if (skippedTag == release.tagName) return@launch

            showUpdateDialog(release)
        }
    }

    private fun showUpdateDialog(release: GitHubRelease) {
        val updatePrefs = activity.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)
        AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.update_available_title))
                .setMessage(
                        activity.getString(R.string.update_new_version_available, release.tagName)
                )
                .setPositiveButton(activity.getString(R.string.update_action_download_and_install)) {
                        _,
                        _ ->
                    // Clear any skip so user doesn't get stuck if install failed.
                    updatePrefs.edit().remove("skipped_tag").apply()
                    downloadAndInstallUpdate(release)
                }
                .setNegativeButton(activity.getString(R.string.update_action_later)) { _, _ ->
                    // Remember this tag — don't nag again until a newer release appears.
                    updatePrefs.edit().putString("skipped_tag", release.tagName).apply()
                }
                .show()
    }

    private fun downloadAndInstallUpdate(release: GitHubRelease) {
        val apkAsset = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
        if (apkAsset == null) {
            // Fallback to browser if no APK asset found
            val uri = Uri.parse(release.htmlUrl)
            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                val intent = Intent(Intent.ACTION_VIEW, uri)
                activity.startActivity(intent)
            } else {
                android.util.Log.w("AppUpdateController", "Blocked unsafe update link scheme: $scheme")
            }
            return
        }

        activity.lifecycleScope.launch {
            pendingUpdateTagName = release.tagName
            Toast.makeText(activity, R.string.update_downloading, Toast.LENGTH_LONG).show()

            val file = updateRepository.downloadApk(apkAsset.downloadUrl, apkAsset.name)
            if (file != null) {
                pendingUpdateApkFile = file
                if (canInstallUnknownApps()) {
                    launchApkInstaller(file, release.tagName)
                } else {
                    val intent =
                            Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:${activity.packageName}")
                            )
                    Toast.makeText(
                                    activity,
                                    R.string.update_install_permission_required,
                                    Toast.LENGTH_LONG
                            )
                            .show()
                    requestInstallUnknownAppsLauncher.launch(intent)
                }
            } else {
                pendingUpdateTagName = null
                Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun canInstallUnknownApps(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    private fun launchApkInstaller(file: File, tagName: String) {
        runCatching {
                    rememberPendingUpdateTargetVersion(tagName)
                    installApkLauncher.launch(updateRepository.createInstallIntent(file))
                }
                .onFailure {
                    clearPendingUpdateTargetVersion()
                    Toast.makeText(
                                    activity,
                                    R.string.update_install_launch_failed,
                                    Toast.LENGTH_SHORT
                            )
                            .show()
                }
    }

    private fun rememberPendingUpdateTargetVersion(tagName: String) {
        val normalized = normalizeVersion(tagName)
        updateStatusPrefs.edit().putString(KEY_PENDING_UPDATE_TARGET_VERSION, normalized).apply()
    }

    private fun getPendingUpdateTargetVersion(): String? {
        return updateStatusPrefs.getString(KEY_PENDING_UPDATE_TARGET_VERSION, null)
    }

    private fun clearPendingUpdateTargetVersion() {
        updateStatusPrefs.edit().remove(KEY_PENDING_UPDATE_TARGET_VERSION).apply()
        pendingUpdateApkFile = null
        pendingUpdateTagName = null
    }

    private fun isCurrentVersionAtLeast(targetVersion: String): Boolean {
        return compareVersions(BuildConfig.VERSION_NAME, targetVersion) >= 0
    }

    private fun compareVersions(left: String, right: String): Int {
        val leftParts = parseVersionParts(left)
        val rightParts = parseVersionParts(right)

        if (leftParts != null && rightParts != null) {
            val maxParts = maxOf(leftParts.size, rightParts.size)
            for (index in 0 until maxParts) {
                val leftPart = leftParts.getOrElse(index) { 0 }
                val rightPart = rightParts.getOrElse(index) { 0 }
                if (leftPart != rightPart) {
                    return leftPart.compareTo(rightPart)
                }
            }
            return 0
        }

        return normalizeVersion(left).compareTo(normalizeVersion(right))
    }

    private fun parseVersionParts(version: String): List<Int>? {
        return normalizeVersion(version).split(".").map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: return null
        }
    }

    private fun normalizeVersion(version: String): String {
        return version.removePrefix("v").trim()
    }

    companion object {
        private const val UPDATE_STATUS_PREFS = "update_status"
        private const val KEY_PENDING_UPDATE_TARGET_VERSION = "pending_update_target_version"
    }
}
