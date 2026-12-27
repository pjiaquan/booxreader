package my.hinoki.booxreader.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.AttrRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import my.hinoki.booxreader.BooxReaderApp
import my.hinoki.booxreader.R
import my.hinoki.booxreader.data.core.ErrorReporter
import my.hinoki.booxreader.data.db.BookEntity
import my.hinoki.booxreader.data.repo.AnnotationRepository
import my.hinoki.booxreader.data.repo.BookRepository
import my.hinoki.booxreader.data.repo.UserSyncRepository
import my.hinoki.booxreader.data.repo.createUserSyncRepository
import my.hinoki.booxreader.databinding.ActivityMainBinding
import my.hinoki.booxreader.ui.auth.LoginActivity
import my.hinoki.booxreader.ui.auth.UserProfileActivity
import my.hinoki.booxreader.ui.common.BaseActivity
import my.hinoki.booxreader.ui.reader.ReaderActivity
import my.hinoki.booxreader.ui.reader.ReaderSettingsActivity

class MainActivity : BaseActivity() {

    private lateinit var binding: ActivityMainBinding
    private val syncRepo by lazy { createUserSyncRepository(applicationContext) }
    private val bookRepository by lazy { BookRepository(applicationContext, syncRepo) }
    private val appUpdateController = AppUpdateController(this)
    private val recentAdapter by lazy {
        RecentBooksAdapter(
                onClick = { openBook(it) },
                onDelete = { confirmDeleteBook(it) },
                onMarkCompleted = { markBookCompleted(it) }
        )
    }

    private val pickEpub =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                uri?.let {
                    takePersistable(it)
                    openBookFromUri(it)
                }
            }

    private val requestPermissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    permissions ->
                val allGranted = permissions.all { it.value }
                if (allGranted) {
                    if (pendingManualSyncAfterPermission) {
                        pendingManualSyncAfterPermission = false
                        startManualSync()
                    } else {
                        // 權限授予後執行同步
                        performFullSync()
                    }
                } else {
                    pendingManualSyncAfterPermission = false
                    showPermissionRationale()
                }
            }
    companion object {
        private const val PERMISSION_REQUEST_CODE = 100
    }

    private var pendingManualSyncAfterPermission = false

    private fun startManualSync() {
        performFullSync()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Check if user is signed in or in guest mode
        if (!isAllowedAccess()) {
            // User not signed in and not in guest mode, redirect to login
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyTopInsets(binding.rootMain)
        applyMainPageSystemBars()
        setupSwipeRefresh()

        binding.btnOpenEpub.setOnClickListener { pickEpub.launch(arrayOf("application/epub+zip")) }

        binding.btnSettings.setOnClickListener { ReaderSettingsActivity.open(this, null) }

        binding.btnProfile.setOnClickListener {
            startActivity(Intent(this, UserProfileActivity::class.java))
        }

        binding.btnEmptyAdd.setOnClickListener {
            pickEpub.launch(arrayOf("application/epub+zip"))
        }

        applyFabInsets()

        binding.recyclerRecent.layoutManager = LinearLayoutManager(this)
        binding.recyclerRecent.adapter = recentAdapter

        // Start observing books flow
        observeRecentBooks()

        // Greeting + library stats
        setupGreetingAndStats()

        // Check and request file permissions
        checkAndRequestFilePermissions()

        // setupManualSyncOnScroll() // Removed in favor of SwipeRefreshLayout

        appUpdateController.reportPendingUpdateResultIfNeeded()
        appUpdateController.checkForUpdates()
    }

    private fun setupSwipeRefresh() {
        val primaryColor = ContextCompat.getColor(this, R.color.main_accent)
        val surfaceColor =
                resolveThemeColor(
                        com.google.android.material.R.attr.colorSurface,
                        ContextCompat.getColor(this, android.R.color.white)
                )
        binding.swipeRefreshLayout.setColorSchemeColors(primaryColor)
        binding.swipeRefreshLayout.setProgressBackgroundColorSchemeColor(surfaceColor)
        binding.swipeRefreshLayout.setOnRefreshListener {
            lifecycleScope.launch {
                try {
                    executeFullSync()
                } finally {
                    binding.swipeRefreshLayout.isRefreshing = false
                }
            }
        }
    }

    private fun applyMainPageSystemBars() {
        val surfaceColor =
                resolveThemeColor(
                        com.google.android.material.R.attr.colorSurface,
                        Color.BLACK
                )
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = surfaceColor
            window.navigationBarColor = surfaceColor
        }
        val useLightIcons = ColorUtils.calculateLuminance(surfaceColor) > 0.5
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = useLightIcons
        insetsController.isAppearanceLightNavigationBars = useLightIcons
    }

    private fun resolveThemeColor(@AttrRes attrRes: Int, fallbackColor: Int): Int {
        val typedValue = TypedValue()
        if (!theme.resolveAttribute(attrRes, typedValue, true)) {
            return fallbackColor
        }
        return if (typedValue.resourceId != 0) {
            ContextCompat.getColor(this, typedValue.resourceId)
        } else {
            typedValue.data
        }
    }

    private var progressSyncJob: Job? = null

    override fun onResume() {
        super.onResume()
        // Check if user is still signed in or in guest mode
        if (!isAllowedAccess()) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        // Note: Books are now automatically observed via Flow
        // Periodic progress sync only runs if user is signed in
        if (isSignedIn()) {
            startPeriodicProgressSync()
        }
    }

    override fun onPause() {
        super.onPause()
        progressSyncJob?.cancel()
    }

    private fun startPeriodicProgressSync() {
        progressSyncJob?.cancel()
        if (!isSignedIn()) return
        progressSyncJob =
                lifecycleScope.launch {
                    while (true) {
                        // Wait 30 seconds
                        kotlinx.coroutines.delay(30_000)

                        try {
                            // Bug 4 fix: push local progress first so other devices get the
                            // latest position, then pull to receive their updates.
                            runCatching { syncRepo.pushAllLocalProgress() }
                            val updated = syncRepo.pullAllProgress()
                            if (updated > 0) {}
                        } catch (e: Exception) {
                            ErrorReporter.report(
                                    this@MainActivity,
                                    "MainActivity.startPeriodicProgressSync",
                                    "Periodic progress sync failed",
                                    e
                            )
                        }
                    }
                }
    }

    private fun isAllowedAccess(): Boolean {
        val app = application as BooxReaderApp
        return !app.tokenManager.getAccessToken().isNullOrBlank() || app.tokenManager.isGuestMode()
    }

    private fun isSignedIn(): Boolean {
        val app = application as BooxReaderApp
        return !app.tokenManager.getAccessToken().isNullOrBlank()
    }

    private fun performFullSync() {
        if (!isSignedIn()) {
            binding.swipeRefreshLayout.isRefreshing = false
            Toast.makeText(this, getString(R.string.guest_mode_notice), Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            binding.swipeRefreshLayout.isRefreshing = true
            try {
                executeFullSync()
            } finally {
                binding.swipeRefreshLayout.isRefreshing = false
            }
        }
    }

    private suspend fun executeFullSync() {
        withContext(Dispatchers.IO) {
            try {
                // Sync all user data
                // Sync Profiles FIRST so settings can link to them
                val profilesResult = runCatching { syncRepo.pullProfiles() }
                val profilesUpdated = profilesResult.getOrNull() ?: 0

                val settingsResult = runCatching { syncRepo.pullSettingsIfNewer() }

                // Push local books first so cloud gets local-only entries before pull/merge.
                runCatching { syncRepo.pushLocalBooks() }

                val booksResult = runCatching { syncRepo.pullBooks() }
                val booksUpdated = booksResult.getOrNull() ?: 0

                // Download book files that were pulled from other devices
                runCatching { syncRepo.downloadPendingRemoteBooks() }

                val notesResult = runCatching { syncRepo.pullNotes() }
                val notesUpdated = notesResult.getOrNull() ?: 0

                // Bug 4 fix: push local progress before pulling so the server always has the
                // latest position from this device before we merge remote positions.
                runCatching { syncRepo.pushAllLocalProgress() }

                val progressResult = runCatching { syncRepo.pullAllProgress() }
                val progressUpdated = progressResult.getOrNull() ?: 0

                val bookmarksResult = runCatching { syncRepo.pullBookmarks() }
                val bookmarksUpdated = bookmarksResult.getOrNull() ?: 0

                // 畫線 / 註記：先推本機未同步的，再拉遠端（見 AnnotationSync）
                runCatching { AnnotationRepository(syncRepo).sync() }

                // Force refresh recent books after sync to ensure UI updates
                // This ensures progress updates are reflected even if Flow doesn't emit
                // automatically
                withContext(Dispatchers.Main) {
                    val recentBooks = bookRepository.getRecentBooksSync(10)
                    recentAdapter.submitList(recentBooks)
                }
            } catch (e: Exception) {
                ErrorReporter.report(
                        this@MainActivity,
                        "MainActivity.executeFullSync",
                        "Full sync failed",
                        e
                )
            }
        }
    }

    private fun hasFilePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+：EPUB 一律經由 SAF (content://) 或 App 專屬目錄存取，
            // 沒有適用的執行時權限（READ_MEDIA_IMAGES 只涵蓋圖片，對 EPUB 無效）。
            true
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11-12, no permission needed for app-specific files
            // But we still need READ_EXTERNAL_STORAGE for accessing EPUB files outside app dir
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
        } else {
            // Android 10 and below
            // Need both read and write for EPUB file access
            val hasRead =
                    ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.READ_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED

            val hasWrite =
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                        // Android 9 and below need WRITE_EXTERNAL_STORAGE
                        ContextCompat.checkSelfPermission(
                                this,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                        ) == PackageManager.PERMISSION_GRANTED
                    } else {
                        // Android 10 only needs READ
                        true
                    }

            hasRead && hasWrite
        }
    }

    private fun checkAndRequestFilePermissions() {
        val hasPerms = hasFilePermissions()

        if (hasPerms) {
            // Already have permissions, perform sync
            performFullSync()
            // Note: Books are now automatically observed via Flow
            // No need to manually call loadRecentBooks() here
        } else {
            // Request permissions
            requestFilePermissions()
        }
    }

    private fun requestFilePermissions() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+ 不需權限（見 hasFilePermissions），直接繼續同步流程。
            performFullSync()
            return
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11-12
            permissionsToRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            // Android 10 and below
            permissionsToRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                // Android 9 and below also need write permission
                permissionsToRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }

        // Check if any permission needs rationale
        val needsRationale =
                permissionsToRequest.any { permission ->
                    ActivityCompat.shouldShowRequestPermissionRationale(this, permission)
                }

        if (needsRationale) {
            // Show explanation
            showPermissionRationale()
        } else {
            // Request permissions
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        }
    }

    private fun showPermissionRationale() {
        val message =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    getString(R.string.permission_required_file_desc_13)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    getString(R.string.permission_required_file_desc_11)
                } else {
                    getString(R.string.permission_required_file_desc_10)
                }

        androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.permission_required_file_title))
                .setMessage(message)
                .setPositiveButton(getString(R.string.welcome_grant_button)) { _, _ ->
                    requestFilePermissions()
                }
                .setNegativeButton(getString(R.string.welcome_skip_button)) { _, _ ->
                    // 即使沒有權限，仍然嘗試載入本地書籍
                    loadRecentBooks()
                }
                .show()
    }

    private fun observeRecentBooks() {
        lifecycleScope.launch {
            bookRepository.getRecent(10).collectLatest { recent ->
                if (recent.isEmpty()) {
                    binding.llEmptyState.visibility = android.view.View.VISIBLE
                    binding.recyclerRecent.visibility = android.view.View.GONE
                } else {
                    binding.llEmptyState.visibility = android.view.View.GONE
                    binding.recyclerRecent.visibility = android.view.View.VISIBLE
                    recentAdapter.submitList(recent)
                }
            }
        }
    }

    /** 依時間顯示問候語，並計算書庫統計（總數 / 完成 / 平均進度） */
    private fun setupGreetingAndStats() {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val greeting =
                when {
                    hour < 12 -> getString(R.string.main_greeting_morning)
                    hour < 18 -> getString(R.string.main_greeting_afternoon)
                    else -> getString(R.string.main_greeting_evening)
                }
        binding.tvTitle.text = greeting

        lifecycleScope.launch {
            val books = withContext(Dispatchers.IO) { bookRepository.getAllBooksSync() }
            binding.tvStatBooksValue.text = books.size.toString()

            var completed = 0
            var totalProgress = 0f
            var progressCount = 0
            for (book in books) {
                val locator =
                        my.hinoki.booxreader.reader.LocatorJsonHelper.fromJson(book.lastLocatorJson)
                val p =
                        locator?.locations?.totalProgression
                                ?: locator?.locations?.progression
                                ?: 0.0
                if (p > 0 && p <= 1.0) {
                    totalProgress += p.toFloat()
                    progressCount++
                    if (p >= 0.99) completed++
                }
            }
            binding.tvStatCompletedValue.text = completed.toString()
            val avg = if (progressCount > 0) (totalProgress / progressCount * 100).toInt() else 0
            binding.tvStatProgressValue.text = getString(R.string.main_stat_percent_format, avg)
        }
    }

    private fun applyFabInsets() {
        val fab = binding.btnOpenEpub
        val baseBottom = fab.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(fab) { view, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.updatePadding(bottom = baseBottom + bottom)
            insets
        }
        ViewCompat.requestApplyInsets(fab)
    }

    private fun loadRecentBooks() {
        // This method is kept for backward compatibility
        // The actual loading is now done through observeRecentBooks()
        // This can be called to trigger an immediate refresh if needed
        observeRecentBooks()
    }

    private fun takePersistable(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            ErrorReporter.report(
                    this,
                    "MainActivity.takePersistable",
                    "Failed to persist URI permission: $uri",
                    e
            )
        }
    }

    private fun openBookFromUri(uri: Uri) {
        try {
            ReaderActivity.open(this, uri)
        } catch (e: Exception) {
            ErrorReporter.report(
                    this,
                    "MainActivity.openBookFromUri",
                    "Failed to open selected book URI: $uri",
                    e
            )
        }
    }

    private fun markBookCompleted(entity: BookEntity) {
        val title =
                entity.title?.takeIf { it.isNotBlank() } ?: getString(R.string.book_title_untitled)
        lifecycleScope.launch { runCatching { bookRepository.markCompleted(entity.bookId) } }
    }

    private fun confirmDeleteBook(entity: BookEntity) {
        val title =
                entity.title?.takeIf { it.isNotBlank() } ?: getString(R.string.book_title_untitled)
        androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.sync_delete_book_title))
                .setMessage(getString(R.string.sync_delete_book_message, title))
                .setPositiveButton(getString(R.string.sync_delete_action)) { _, _ ->
                    lifecycleScope.launch { bookRepository.deleteBook(entity.bookId) }
                }
                .setNegativeButton(getString(R.string.sync_cancel_action), null)
                .show()
    }

    private fun openBook(entity: BookEntity) {
        lifecycleScope.launch {
            try {
                val uri = Uri.parse(entity.fileUri)
                // Check if file exists using ContentResolver for content:// URIs
                if (isUriAccessible(uri)) {
                    ReaderActivity.open(this@MainActivity, uri)
                } else {
                    // Try to download from cloud
                    val syncRepo = createUserSyncRepository(applicationContext)
                    val storagePath =
                            if (entity.fileUri.startsWith("pocketbase://")) {
                                entity.fileUri
                                        .removePrefix("pocketbase://")
                                        .takeIf { it.contains("/") }
                            } else {
                                null
                            }
                    val localUri =
                            syncRepo.ensureBookFileAvailable(
                                    entity.bookId,
                                    storagePath = storagePath,
                                    originalUri = entity.fileUri
                            )
                    if (localUri != null) {
                        ReaderActivity.open(this@MainActivity, android.net.Uri.parse(localUri))
                    } else {
                        android.widget.Toast.makeText(
                                        this@MainActivity,
                                        getString(R.string.book_file_not_found),
                                        android.widget.Toast.LENGTH_SHORT
                                )
                                .show()
                    }
                }
            } catch (e: Exception) {
                ErrorReporter.report(
                        this@MainActivity,
                        "MainActivity.openBook",
                        "Failed to open recent book ${entity.bookId}",
                        e
                )
            }
        }
    }

    private fun runStorageSelfTest() {
        binding.cardSyncStatus.visibility = android.view.View.VISIBLE
        binding.tvSyncStatus.text = getString(R.string.sync_storage_test_start)
        binding.progressSync.visibility = android.view.View.VISIBLE
        binding.tvSyncProgress.visibility = android.view.View.VISIBLE
        binding.tvSyncDetails.visibility = android.view.View.VISIBLE
        binding.progressSync.progress = 0
        binding.tvSyncProgress.text = "0%"
        binding.tvSyncDetails.text = getString(R.string.sync_storage_test_start)

        lifecycleScope.launch {
            val result = syncRepo.runStorageSelfTest()
            if (result.ok) {
                binding.tvSyncStatus.text = getString(R.string.sync_storage_test_passed)
                binding.tvSyncDetails.text = result.message
                binding.tvSyncProgress.text = "100%"
                binding.progressSync.progress = 100
            } else {
                binding.tvSyncStatus.text = getString(R.string.sync_storage_test_failed)
                binding.tvSyncDetails.text = result.message
                binding.tvSyncProgress.text = "Error"
            }
        }
    }

    private fun isUriAccessible(uri: Uri): Boolean {
        // Placeholder cloud URI, not a ContentProvider-backed URI.
        if (uri.scheme.equals("pocketbase", ignoreCase = true)) {
            return false
        }
        return try {
            contentResolver.openInputStream(uri)?.use { true } ?: false
        } catch (e: Exception) {
            ErrorReporter.report(
                    this,
                    "MainActivity.isUriAccessible",
                    "Failed to access URI: $uri",
                    e
            )
            false
        }
    }
}
