package me.magnum.melonds.legend

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import me.magnum.melonds.launcher.R
import android.app.ActivityManager
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

class LegendLauncherActivity : AppCompatActivity() {
    private lateinit var btnPlay: Button
    private lateinit var btnUpdate: Button
    private lateinit var btnSettings: Button
    private lateinit var tvRomVersion: TextView
    private lateinit var tvSaveStatus: TextView

    // Overlays
    private lateinit var modalBackdrop: FrameLayout
    private lateinit var cardMissingRom: LinearLayout
    private lateinit var cardSettings: LinearLayout
    private lateinit var cardDownload: LinearLayout
    private lateinit var cardConfirm: LinearLayout

    // Missing ROM modal views
    private lateinit var btnMissingCloseX: TextView
    private lateinit var btnMissingDownload: Button
    private lateinit var btnMissingPickFile: Button
    private lateinit var btnMissingOpenFolder: Button
    private lateinit var btnMissingClose: Button

    // Settings modal views
    private lateinit var btnSettingsCloseX: TextView
    private var settingsOnSpeed = false
    private lateinit var btnSetFfSpeed: Button
    private lateinit var btnSetCore: Button
    private lateinit var btnSetAutoFf: Button
    private lateinit var btnSetOpenFolder: Button
    private lateinit var btnSetSyncSave: Button
    private lateinit var btnSetExportSave: Button

    // Download modal views
    private lateinit var tvDlTitle: TextView
    private lateinit var pbDownload: ProgressBar
    private lateinit var tvDlStats: TextView
    private lateinit var btnDlCancel: Button

    // Confirm / Alert modal views
    private lateinit var tvConfirmTitle: TextView
    private lateinit var tvConfirmBody: TextView
    private lateinit var btnConfirmPrimary: Button
    private lateinit var btnConfirmSecondary: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val dlCancelled = AtomicBoolean(false)
    private var isOverlayOpen = false
    @Volatile private var isDownloadActive = false
    private var lastDlTitle = tr("ĐANG TẢI ROM...")
    private var lastDlProgress = 0
    private var lastDlStats = tr("Đang kết nối đến máy chủ cập nhật...")
    private var hasCheckedStartupUpdate = false
    private var currentVersion = ""
    private var currentRomFileName = ""

    private data class SaveInfo(val name: String, val sizeKb: Long)
    private var currentSaveInfo: SaveInfo? = null

    private val baseDir: File by lazy {
        getExternalFilesDir(null) ?: filesDir
    }
    private val romDir: File by lazy { File(baseDir, "rom") }
    private val backupDir: File by lazy { File(baseDir, "backups") }
    private val versionFile: File by lazy { File(baseDir, "version.json") }

    // Legacy folder used by prior versions if readable
    private val legacyDownloadsBase: File by lazy {
        File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "PokemonLegendBlack2"
        )
    }

    private val pickRomLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importRomFromUri(uri)
        }

    // Releases after 4.0.3 are built from the player's own Black 2, kept once in private storage.
    private val originalRom by lazy { File(filesDir, "original/black2.bin") }
    private var originalFor: RemoteReleaseInfo? = null
    private var mustPatch: RemoteReleaseInfo? = null
    private val pickOriginalLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val remote = originalFor
            originalFor = null
            if (uri != null && remote != null) startUnifiedDownload(remote, uri)
        }

    private val pickSaveLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSaveFromUri(uri)
        }

    private var exportSource: File? = null
    private val exportSaveLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val source = exportSource
            exportSource = null
            if (uri != null && source != null) exportSaveToUri(uri, source)
            source?.takeIf { it.parentFile == cloudExportDirectory() }?.delete()
        }

    private val launcherUpdates = LauncherUpdates(this)
    private val drastic by lazy { DraSticSession(this) }
    private val cloud by lazy { CloudSave(this) }
    private val cloudStatusListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith("status.") == true) refreshSaveStatus()
    }
    private val drasticBusy = AtomicBoolean(false)
    private val launchDrastic = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        DraSticSession.gameReturned()
        drasticBusy.set(false)
        if (drastic.hasPendingSave()) {
            runDrasticWork({ drastic.syncSave(romDir, backupDir) }, { backupActiveSaveSilent() })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isOverlayOpen) {
                    if (isDownloadActive) return
                    closeOverlay()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        setContentView(R.layout.activity_legend_launcher)
        bindViews()
        applyWindowInsets()
        applyResponsiveModalWidths()
        initEnvironment()
        loadLocalVersion()
        exportSource = savedInstanceState?.getString("exportSource")?.let(::File)

        setupListeners()
        refreshAllStatus()
        handleCloudCallback(intent)
        thread { runCatching { cloud.schedulePending() } }

        mainHandler.postDelayed({
            triggerStartupUpdateCheck()
        }, 650L)
    }

    override fun onStart() {
        super.onStart()
        cloud.addStatusListener(cloudStatusListener)
        refreshSaveStatus()
    }

    override fun onStop() {
        cloud.removeStatusListener(cloudStatusListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (!isOverlayOpen) {
            refreshAllStatus()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleCloudCallback(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        exportSource?.let { outState.putString("exportSource", it.absolutePath) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        showLayout()
    }

    /** Builds the screen again after a rotation or a language change. */
    private fun showLayout() {
        val downloadWasActive = isDownloadActive
        setContentView(R.layout.activity_legend_launcher)
        bindViews()
        applyWindowInsets()
        applyResponsiveModalWidths()
        setupListeners()
        refreshAllStatus()

        if (downloadWasActive) {
            tvDlTitle.text = lastDlTitle
            pbDownload.progress = lastDlProgress
            tvDlStats.text = lastDlStats
            btnDlCancel.setOnClickListener {
                dlCancelled.set(true)
                tvDlStats.text = tr("Đang hủy…")
            }
            openModalCard(cardDownload)
        } else {
            closeOverlay()
        }
    }

    private fun bindViews() {
        Language.apply(findViewById(R.id.rootContainer))
        btnPlay = findViewById(R.id.btnPlay)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnSettings = findViewById(R.id.btnSettings)
        tvRomVersion = findViewById(R.id.tvRomVersion)
        tvSaveStatus = findViewById(R.id.tvSaveStatus)

        modalBackdrop = findViewById(R.id.modalBackdrop)
        cardMissingRom = findViewById(R.id.cardMissingRom)
        cardSettings = findViewById(R.id.cardSettings)
        cardDownload = findViewById(R.id.cardDownload)
        cardConfirm = findViewById(R.id.cardConfirm)

        btnMissingCloseX = findViewById(R.id.btnMissingCloseX)
        btnMissingDownload = findViewById(R.id.btnMissingDownload)
        btnMissingPickFile = findViewById(R.id.btnMissingPickFile)
        btnMissingOpenFolder = findViewById(R.id.btnMissingOpenFolder)
        btnMissingClose = findViewById(R.id.btnMissingClose)

        btnSettingsCloseX = findViewById(R.id.btnSettingsCloseX)
        btnSetFfSpeed = findViewById(R.id.btnSetFfSpeed)
        btnSetCore = findViewById(R.id.btnSetCore)
        btnSetAutoFf = findViewById(R.id.btnSetAutoFf)
        btnSetOpenFolder = findViewById(R.id.btnSetOpenFolder)
        btnSetSyncSave = findViewById(R.id.btnSetSyncSave)
        btnSetExportSave = findViewById(R.id.btnSetExportSave)

        tvDlTitle = findViewById(R.id.tvDlTitle)
        pbDownload = findViewById(R.id.pbDownload)
        tvDlStats = findViewById(R.id.tvDlStats)
        btnDlCancel = findViewById(R.id.btnDlCancel)

        tvConfirmTitle = findViewById(R.id.tvConfirmTitle)
        tvConfirmBody = findViewById(R.id.tvConfirmBody)
        btnConfirmPrimary = findViewById(R.id.btnConfirmPrimary)
        btnConfirmSecondary = findViewById(R.id.btnConfirmSecondary)
    }

    private fun applyWindowInsets() {
        val root = findViewById<View>(R.id.rootContainer)
        val bottomForeground = findViewById<View>(R.id.bottomForeground)
        val languageBar = findViewById<View>(R.id.languageBar)
        val barPadding = languageBar.paddingTop
        val left = bottomForeground.paddingLeft
        val top = bottomForeground.paddingTop
        val right = bottomForeground.paddingRight
        val bottom = bottomForeground.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.mandatorySystemGestures()
            )
            bottomForeground.setPadding(
                left + safe.left,
                top,
                right + safe.right,
                bottom + safe.bottom
            )
            languageBar.setPadding(
                barPadding + safe.left, barPadding + safe.top, barPadding + safe.right, barPadding
            )
            modalBackdrop.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun applyResponsiveModalWidths() {
        val dm = resources.displayMetrics
        val maxCardPx = (460 * dm.density).toInt()
        val marginPx = (40 * dm.density).toInt()
        val targetWidth = min(dm.widthPixels - marginPx, maxCardPx)
            .coerceAtLeast((280 * dm.density).toInt())

        listOf(cardMissingRom, cardSettings, cardDownload, cardConfirm).forEach { card ->
            val lp = card.layoutParams as FrameLayout.LayoutParams
            lp.width = targetWidth
            card.layoutParams = lp
        }
    }

    private fun setupListeners() {
        btnPlay.setOnClickListener { onClickPlay() }
        btnUpdate.setOnClickListener {
            if (!isDownloadActive) {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(tr("Cập nhật"))
                    .setItems(arrayOf("ROM", "Launcher", tr("Tải lại ROM"))) { _, which ->
                        when (which) {
                            0 -> checkAndUpdate()
                            1 -> launcherUpdates.check()
                            else -> triggerFullDownload()
                        }
                    }
                    .show()
            }
        }
        btnSettings.setOnClickListener { showSettingsOverlay() }

        modalBackdrop.setOnClickListener {
            if (!isDownloadActive) {
                closeOverlay()
            }
        }

        // Missing ROM overlay
        btnMissingCloseX.setOnClickListener { closeOverlay() }
        btnMissingClose.setOnClickListener { closeOverlay() }
        btnMissingDownload.setOnClickListener { triggerFullDownload() }
        btnMissingPickFile.setOnClickListener { pickRomLauncher.launch(arrayOf("*/*")) }
        btnMissingOpenFolder.setOnClickListener { openGameFolder() }

        // Settings overlay
        btnSettingsCloseX.setOnClickListener { closeOverlay() }
        findViewById<View>(R.id.btnSettingsAccount).setOnClickListener { showCloudAccount() }
        findViewById<View>(R.id.btnSettingsSaveTab).setOnClickListener { selectSettingsTab(false) }
        findViewById<View>(R.id.btnSettingsSpeedTab).setOnClickListener { selectSettingsTab(true) }
        setupLanguageBar()
        btnSetFfSpeed.setOnClickListener { showSpeedDropdownMenu(it) }
        refreshCoreControl()
        btnSetCore.setOnClickListener {
            val popup = PopupMenu(this, it)
            popup.menu.add(0, 0, 0, "DraStic")
            popup.menu.add(0, 1, 1, "melonDS").isEnabled = supportsMelonDS()
            popup.setOnMenuItemClickListener { item ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("melon_core", item.itemId == 1).apply()
                refreshCoreControl()
                true
            }
            popup.show()
        }
        btnSetAutoFf.setOnClickListener {
            val next = !SpeedSettings.isAutoFastForwardEnabled(this)
            SpeedSettings.setAutoFastForwardEnabled(this, next)
            refreshSpeedControls()
        }
        btnSetOpenFolder.setOnClickListener { openGameFolder() }
        findViewById<View>(R.id.btnSetOpenBackups).setOnClickListener { afterDrasticSave { showLocalBackups() } }
        findViewById<View>(R.id.btnSetCloudSave).setOnClickListener { afterDrasticSave { showCloudSave() } }
        btnSetSyncSave.setOnClickListener { afterDrasticSave { showSaveImportTools() } }
        btnSetExportSave.setOnClickListener { afterDrasticSave { onClickExportSave() } }
    }

    private fun initEnvironment() {
        try {
            listOf(baseDir, romDir, backupDir).forEach { dir ->
                if (!dir.exists()) dir.mkdirs()
            }
        } catch (_: Exception) {
        }
    }

    private fun extractVersionFromRomDir(): Pair<String, String>? {
        if (!romDir.exists()) return null
        val pattern = Regex("""Beta[. ](\d+\.\d+\.\d+)""", RegexOption.IGNORE_CASE)
        val ndsFiles = romDir.listFiles()?.filter {
            it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".nds") &&
                !it.name.endsWith(".part") && !it.name.endsWith(".tmp")
        }?.sortedByDescending { file ->
            pattern.find(file.name)?.groupValues?.get(1)?.split(".")?.joinToString(".") { it.padStart(10, '0') }.orEmpty()
        } ?: return null

        if (ndsFiles.isEmpty()) return null
        val picked = ndsFiles.first().name
        val match = pattern.find(picked)
        val ver = if (match != null) "Beta ${match.groupValues[1]}" else ""
        return picked to ver
    }

    private fun loadLocalVersion() {
        var loadedVer = ""
        var loadedRom = ""
        if (versionFile.exists()) {
            try {
                val json = JSONObject(versionFile.readText(Charsets.UTF_8))
                loadedVer = json.optString("version", "").trim()
                loadedRom = json.optString("rom_file", "").trim()
            } catch (_: Exception) {
            }
        }

        val detected = extractVersionFromRomDir()
        if (detected != null) {
            currentRomFileName = if (loadedRom.isNotEmpty() && File(romDir, loadedRom).exists()) {
                loadedRom
            } else {
                detected.first
            }
            val named = Regex("""Beta[. ](\d+\.\d+\.\d+)""", RegexOption.IGNORE_CASE).find(currentRomFileName)
            currentVersion = named?.let { "Beta " + it.groupValues[1] }
                ?: if (currentRomFileName == loadedRom) loadedVer else detected.second
        } else {
            currentRomFileName = ""
            currentVersion = ""
        }
    }

    private fun saveLocalVersion(version: String = currentVersion, name: String = currentRomFileName) {
        initEnvironment()
        val json = JSONObject().apply {
            put("version", version)
            put("rom_file", name)
            put("last_updated", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
        }
        val tmp = File(versionFile.path + ".tmp")
        tmp.outputStream().use {
            it.write(json.toString(2).toByteArray())
            it.fd.sync()
        }
        android.system.Os.rename(tmp.path, versionFile.path)
    }

    private fun getCurrentRomInfo(): Pair<File?, String> {
        if (!romDir.exists()) return null to ""

        if (currentRomFileName.isNotEmpty()) {
            val f = File(romDir, currentRomFileName)
            if (f.exists()) {
                return f to currentVersion
            }
        }

        val detected = extractVersionFromRomDir() ?: return null to ""
        return File(romDir, detected.first) to detected.second
    }

    private fun findNewestSave(): File? {
        val candidates = mutableListOf<File>()
        val dirsToScan = listOf(
            romDir,
            baseDir,
            File(legacyDownloadsBase, "rom"),
            File(legacyDownloadsBase, "saves")
        )
        dirsToScan.forEach { dir ->
            try {
                if (dir.exists() && dir.canRead()) {
                    dir.listFiles()?.filter {
                        it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".sav")
                    }?.let { candidates.addAll(it) }
                }
            } catch (_: Exception) {
            }
        }
        return candidates.maxByOrNull { it.lastModified() }
    }

    private fun detectAndSyncSave(romFileOverride: File? = null): File? {
        if (!romDir.exists()) {
            currentSaveInfo = null
            return null
        }

        val romFile = romFileOverride ?: getCurrentRomInfo().first
        val targetSav = if (romFile != null) {
            File(romDir, "${romFile.nameWithoutExtension}.sav")
        } else {
            File(romDir, "Pokemon Legend Black 2.sav")
        }

        val romSavFiles = romDir.listFiles()?.filter {
            it.isFile && it.name.lowercase(Locale.ROOT).endsWith(".sav")
        } ?: emptyList()

        if (romSavFiles.isEmpty()) {
            val newestLegacy = findNewestSave()
            if (newestLegacy != null) {
                try {
                    newestLegacy.copyTo(targetSav, overwrite = true)
                } catch (_: Exception) {
                }
            } else {
                currentSaveInfo = null
                return null
            }
        } else if (!targetSav.exists()) {
            val newest = findNewestSave()
            if (newest != null && newest.absolutePath != targetSav.absolutePath) {
                try {
                    newest.copyTo(targetSav, overwrite = true)
                } catch (_: Exception) {
                }
            }
        }

        if (targetSav.exists()) {
            currentSaveInfo = SaveInfo(targetSav.name, targetSav.length() / 1024L)
            return targetSav
        }

        currentSaveInfo = null
        return null
    }

    private fun refreshAllStatus() {
        loadLocalVersion()
        val (romFile, ver) = getCurrentRomInfo()
        detectAndSyncSave(romFile)
        tvRomVersion.text = tr("Phiên bản ROM: {}", ver.ifEmpty { tr("Chưa có ROM") })
        refreshSaveStatus()
    }

    private fun refreshSaveStatus() {
        val conflict = runCatching { cloud.hasConflict() }.getOrDefault(false)
        tvSaveStatus.text = when {
            conflict -> tr("Save: Cloud có tiến trình khác · Chạm để xử lý")
            currentSaveInfo != null -> tr("Save: Sẵn sàng")
            else -> tr("Save: Chưa có")
        }
        tvSaveStatus.setOnClickListener(
            if (conflict) View.OnClickListener { afterDrasticSave { showCloudSave() } } else null
        )
        tvSaveStatus.isClickable = conflict
    }

    private fun closeOverlay() {
        modalBackdrop.visibility = View.GONE
        cardMissingRom.visibility = View.GONE
        cardSettings.visibility = View.GONE
        cardDownload.visibility = View.GONE
        cardConfirm.visibility = View.GONE
        isOverlayOpen = false
        refreshAllStatus()
    }

    private fun openModalCard(targetCard: View) {
        cardMissingRom.visibility = View.GONE
        cardSettings.visibility = View.GONE
        cardDownload.visibility = View.GONE
        cardConfirm.visibility = View.GONE
        targetCard.visibility = View.VISIBLE
        modalBackdrop.visibility = View.VISIBLE
        isOverlayOpen = true
    }

    private fun showMissingRomOverlay() {
        openModalCard(cardMissingRom)
    }

    private fun showSettingsOverlay() {
        val account = cloud.account()
        val name = account?.name?.ifBlank { account.email.substringBefore('@') } ?: tr("Chưa đăng nhập")
        findViewById<TextView>(R.id.tvSettingsAccountName).text = name
        findViewById<TextView>(R.id.tvSettingsAccountEmail).text = account?.email ?: tr("Đăng nhập bằng Google")
        findViewById<TextView>(R.id.tvSettingsAccountInitial).text = if (account == null) "G" else name.take(1).uppercase()
        selectSettingsTab(settingsOnSpeed)
        refreshSpeedControls()
        openModalCard(cardSettings)
    }

    private fun selectSettingsTab(speed: Boolean) {
        settingsOnSpeed = speed
        findViewById<View>(R.id.settingsSpeedPane).visibility = if (speed) View.VISIBLE else View.GONE
        findViewById<View>(R.id.settingsSavePane).visibility = if (speed) View.GONE else View.VISIBLE
        val saveTab = findViewById<Button>(R.id.btnSettingsSaveTab)
        val speedTab = findViewById<Button>(R.id.btnSettingsSpeedTab)
        val active = if (speed) speedTab else saveTab
        val inactive = if (speed) saveTab else speedTab
        active.setBackgroundResource(R.drawable.bg_pill_white)
        active.setTextColor(android.graphics.Color.BLACK)
        active.isSelected = true
        inactive.setBackgroundResource(R.drawable.bg_pill_dark)
        inactive.setTextColor(android.graphics.Color.WHITE)
        inactive.isSelected = false
    }

    private fun refreshSpeedControls() {
        refreshCoreControl()
        btnSetFfSpeed.text = SpeedSettings.getSpeedDisplayLabel(this)
        val autoOn = SpeedSettings.isAutoFastForwardEnabled(this)
        btnSetAutoFf.text = if (autoOn) tr("BẬT") else tr("TẮT")
        btnSetAutoFf.setBackgroundResource(
            if (autoOn) R.drawable.bg_pill_white else R.drawable.bg_pill_muted
        )
        btnSetAutoFf.setTextColor(
            if (autoOn) Color.parseColor("#111111") else Color.parseColor("#BBBBBB")
        )
    }

    private fun refreshCoreControl() {
        btnSetCore.text = if (useMelonCore()) tr("Lõi · melonDS") else tr("Lõi · DraStic")
    }

    private fun setupLanguageBar() {
        val buttons = mapOf("vi" to R.id.btnLanguageVi, "en" to R.id.btnLanguageEn, "es" to R.id.btnLanguageEs)
        for ((code, id) in buttons) {
            val button = findViewById<Button>(id)
            if (code == Translation.language) {
                button.setBackgroundResource(R.drawable.bg_pill_white)
                button.setTextColor(Color.BLACK)
            }
            button.setOnClickListener {
                Language.choose(this, code)
                showLayout()
            }
        }
    }

    private fun showSpeedDropdownMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val selected = SpeedSettings.getSelectedSpeed(this)
        FastForwardSpeed.entries.forEachIndexed { index, speed ->
            val prefix = if (speed == selected) "✓ " else "   "
            popup.menu.add(0, index, index, "$prefix${speed.label}")
        }
        popup.setOnMenuItemClickListener { item ->
            FastForwardSpeed.entries.getOrNull(item.itemId)?.let { chosen ->
                SpeedSettings.setSpeed(this, chosen)
                refreshSpeedControls()
            }
            true
        }
        popup.show()
    }

    private fun showDarkDialog(
        title: String,
        body: String,
        primaryText: String,
        secondaryText: String? = tr("ĐÓNG"),

        onPrimary: (() -> Unit)? = null
    ) {
        tvConfirmTitle.text = title

        tvConfirmBody.text = body
        btnConfirmPrimary.text = primaryText
        btnConfirmPrimary.setOnClickListener {
            closeOverlay()
            onPrimary?.invoke()
        }
        if (secondaryText != null) {
            btnConfirmSecondary.visibility = View.VISIBLE
            btnConfirmSecondary.text = secondaryText
            btnConfirmSecondary.setOnClickListener { closeOverlay() }
        } else {
            btnConfirmSecondary.visibility = View.GONE
        }
        openModalCard(cardConfirm)
    }

    private fun supportsMelonDS() =
        (getSystemService(ActivityManager::class.java)?.deviceConfigurationInfo?.reqGlEsVersion ?: 0) >= 0x30000

    private fun useMelonCore() = getPreferences(MODE_PRIVATE).getBoolean("melon_core", false) &&
        supportsMelonDS()

    private fun onClickPlay() {
        if (isOverlayOpen || drasticBusy.get()) return
        mustPatch?.let { startUnifiedDownload(it); return }
        afterDrasticSave { playGame() }
    }

    private fun playGame() {
        val (romFile, _) = getCurrentRomInfo()
        if (romFile == null || !romFile.exists()) {
            showMissingRomOverlay()
            return
        }

        detectAndSyncSave(romFile)
        val speed = SpeedSettings.getRawMultiplier(this)
        val autoFastForward = SpeedSettings.isAutoFastForwardEnabled(this)
        val melon = useMelonCore()
        runDrasticWork({ drastic.prepare(romFile, romDir, backupDir, speed, autoFastForward, melon) }) { open ->
            // Stays busy until the game returns: a second tap during the transition must not end the session.
            drasticBusy.set(true)
            DraSticSession.gameOpening()
            try {
                launchDrastic.launch(open)
            } catch (error: RuntimeException) {
                DraSticSession.gameReturned()
                drasticBusy.set(false)
                throw error
            }
        }
    }

    private fun afterDrasticSave(action: () -> Unit) {
        if (drasticBusy.get()) return
        if (!drastic.hasPendingSave()) {
            action()
            return
        }
        runDrasticWork({ drastic.syncSave(romDir, backupDir) }, { action() })
    }

    private fun <T> runCloudWork(work: () -> T, success: (T) -> Unit) {
        runDrasticWork({ runCatching(work) }) { result ->
            result.onSuccess(success).onFailure { failure ->
                cloudMessage(failure.message ?: tr("Không thể kết nối cloud save. Hãy thử lại."))
            }
        }
    }

    private fun handleCloudCallback(intent: Intent) {
        val uri = intent.data ?: return
        if (uri.scheme != packageName || uri.host != "cloud" || uri.path != "/finish") return
        intent.data = null
        if (uri.getQueryParameter("error") != null) {
            cloudMessage(tr("Chưa hoàn thành đăng nhập Google. Bạn có thể thử lại từ Cài đặt."))
            return
        }
        runCloudWork({ cloud.completeSignIn(uri) }) { showSettingsOverlay() }
    }

    private fun cloudMessage(message: String) {
        showDarkDialog(tr("ĐỒNG BỘ TIẾN TRÌNH"), message, tr("ĐÓNG"), null) {}
    }

    private fun showCloudSave() {
        if (isDownloadActive || drasticBusy.get()) return
        if (cloud.account() == null) {
            showDarkDialog(tr("ĐỒNG BỘ TIẾN TRÌNH"), tr("Bấm thẻ tài khoản trong Cài đặt để đăng nhập."),
                tr("VỀ CÀI ĐẶT"), null) { showSettingsOverlay() }
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(tr("Đồng bộ tiến trình"))
            .setItems(arrayOf(tr("Đẩy save lên Cloud"), tr("Kéo save từ Cloud về"))) { _, which ->
                showCloudVersions(restore = which == 1)
            }
            .setNegativeButton(tr("Hủy"), null).show()
    }

    private fun showCloudAccount() {
        if (isDownloadActive || drasticBusy.get()) return
        val account = cloud.account()
        if (account == null) {
            beginCloudSignIn()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(account.email)
            .setMessage(cloud.describe(account))
            .setPositiveButton(tr("Đóng"), null)
            .setNeutralButton(tr("Đăng nhập lại")) { _, _ -> beginCloudSignIn() }
            .setNegativeButton(tr("Đăng xuất")) { _, _ ->
                runCloudWork({ cloud.signOut() }) { revoked ->
                    cloudMessage(if (revoked) tr("Đã đăng xuất. Save trong máy vẫn còn.")
                    else tr("Đã đăng xuất trên máy này. Server chưa nhận được yêu cầu thu hồi phiên."))
                }
            }.show()
    }

    private fun beginCloudSignIn() {
        runCloudWork({ cloud.signInUrl() }) { address ->
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, address)) }
                .onFailure { cloudMessage(tr("Không tìm thấy trình duyệt để đăng nhập Google.")) }
        }
    }

    private fun cloudCanonical(): File {
        val rom = getCurrentRomInfo().first ?: throw java.io.IOException(tr("Hãy tải ROM trước khi phục hồi hoặc tải save."))
        if (!CloudSave.eligible(rom)) throw java.io.IOException(tr("Cloud save chỉ dùng với ROM Pokémon Legend Black 2."))
        return File(romDir, rom.nameWithoutExtension + ".sav")
    }

    private fun readCloudLocal(file: File, normalize: Boolean): ByteArray? {
        if (!file.isFile) return null
        if (normalize) return DraSticGameFiles.readSave(file.inputStream())
        if (file.length() > 1024 * 1024) throw java.io.IOException(tr("Tệp save trên máy có dung lượng bất thường."))
        return file.readBytes()
    }

    private fun showCloudVersions(restore: Boolean) {
        val canonical = runCatching { cloudCanonical() }.getOrElse {
            cloudMessage(it.message ?: tr("Không tìm thấy ROM."))
            return
        }
        runCloudWork({ readCloudLocal(canonical, normalize = !restore) to cloud.latest() }) { (local, remote) ->
            if (restore && remote == null) {
                cloudMessage(tr("Tài khoản này chưa có save trên Cloud."))
                return@runCloudWork
            }
            if (!restore && local == null) {
                cloudMessage(tr("Máy này chưa có save. Hãy lưu trong game trước."))
                return@runCloudWork
            }
            val title = if (restore) tr("KÉO SAVE TỪ CLOUD VỀ") else tr("ĐẨY SAVE LÊN CLOUD")
            val description = if (restore) tr("Save đang chơi trên máy được sao lưu trước khi thay.")
                else tr("Dùng tiến trình trên máy này làm bản Cloud mới nhất.")
            val action = if (restore) tr("KÉO SAVE VỀ") else tr("ĐẨY SAVE LÊN")
            showDarkDialog(title, description, action, tr("HỦY")) {
                runCloudWork({
                    if (canonical != cloudCanonical() || drastic.hasPendingSave()) {
                        throw java.io.IOException(tr("ROM đã thay đổi. Hãy thử lại."))
                    }
                    val current = readCloudLocal(canonical, normalize = !restore)
                    val unchanged = if (local == null) current == null else current?.contentEquals(local) == true
                    if (!unchanged) throw java.io.IOException(tr("Save trên máy vừa thay đổi. Hãy kiểm tra lại."))
                    if (restore && remote != null) {
                        cloud.restore(remote.revision) { raw ->
                            if (current != null && !current.contentEquals(raw)) {
                                val backup = File(backupDir, "before-cloud-${CloudSave.hex(current).take(16)}.sav")
                                if (!backup.isFile) DraSticGameFiles.writeSave(backup, current)
                            }
                            DraSticGameFiles.writeSave(canonical, raw)
                        }
                    } else if (current != null) {
                        cloud.keepLocal(current, remote?.revision ?: "0")
                    }
                }) {
                    cloudMessage(if (restore) tr("Đã kéo save về máy. Bạn có thể tiếp tục trong game.")
                        else tr("Đã đẩy save lên Cloud."))
                }
            }
        }
    }

    private fun <T> runDrasticWork(work: () -> T, success: (T) -> Unit) {
        if (!drasticBusy.compareAndSet(false, true)) return
        thread {
            val result = runCatching(work)
            mainHandler.post {
                drasticBusy.set(false)
                if (isFinishing || isDestroyed) return@post
                refreshAllStatus()
                result.onSuccess(success).onFailure { error ->
                    showDarkDialog(
                        title = "DRASTIC",
                        body = error.localizedMessage ?: tr("Không thể chuẩn bị phiên chơi."),
                        primaryText = tr("ĐÓNG"),
                        secondaryText = null
                    ) {}
                }
            }
        }
    }

    private fun triggerStartupUpdateCheck() {
        if (hasCheckedStartupUpdate) return
        hasCheckedStartupUpdate = true

        // Không kiểm tra cập nhật tự động khi chưa có ROM
        val (romFile, localVer) = getCurrentRomInfo()
        if (romFile == null || !romFile.exists()) return

        thread {
            try {
                val remote = ReleaseClient.fetchLatestRelease(timeoutMs = 7000)
                if (remote.original && remote.version.isNotEmpty() && remote.version != localVer) {
                    mustPatch = remote
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed && !isOverlayOpen) startUnifiedDownload(remote)
                    }
                } else if (remote.version.isNotEmpty() && localVer.isNotEmpty() && remote.version != localVer) {
                    mainHandler.post {
                        if (isFinishing || isDestroyed || isOverlayOpen) return@post
                        showDarkDialog(
                            title = tr("PHÁT HIỆN BẢN CẬP NHẬT MỚI!"),
                            body = tr("Đã có phiên bản mới: {}\n", remote.version) +
                                tr("(Phiên bản hiện tại: {})\n\n", localVer) +
                                tr("Nội dung cập nhật:\n{}\n\n", remote.changelog) +
                                tr("Nâng cấp ngay? (Tiến trình save được tự động chuyển sang bản mới 100%)"),
                            primaryText = tr("NÂNG CẤP NGAY"),
                            secondaryText = tr("ĐỂ SAU"),
                        ) {
                            startUnifiedDownload(remote)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun checkAndUpdate() {
        if (isOverlayOpen) return


        thread {
            try {
                val remote = ReleaseClient.fetchLatestRelease(timeoutMs = 10000)
                val (localRom, localVer) = getCurrentRomInfo()

                mainHandler.post {
                    if (localRom != null && localRom.exists() && localVer == remote.version) {
                        refreshAllStatus()
                        showDarkDialog(
                            title = tr("BẢN MỚI NHẤT"),
                            body = tr("Bạn đang chơi phiên bản mới nhất ({})!\nKhông có bản cập nhật mới.", localVer),
                            primaryText = tr("ĐÓNG"),
                            secondaryText = null,
                        )
                        return@post
                    }

                    val curDisplay = localVer.ifEmpty { tr("Chưa có") }
                    showDarkDialog(
                        title = tr("BẢN CẬP NHẬT MỚI!"),
                        body = tr("Phiên bản hiện tại: {}\n", curDisplay) +
                            tr("Phiên bản mới: {}\n\n", remote.version) +
                            tr("Nội dung cập nhật:\n{}\n\n", remote.changelog) +
                            tr("Nâng cấp ngay? (Tiến trình save được tự động chuyển sang bản mới 100%)"),
                        primaryText = tr("NÂNG CẤP NGAY"),
                        secondaryText = tr("BỎ QUA"),
                    ) {
                        startUnifiedDownload(remote)
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    refreshAllStatus()
                    showDarkDialog(
                        title = tr("LỖI KẾT NỐI"),
                        body = tr("Không thể kết nối đến máy chủ cập nhật:\n{}", e.localizedMessage),
                        primaryText = tr("ĐÓNG"),
                        secondaryText = null,
                    )
                }
            }
        }
    }

    private fun triggerFullDownload() {
        closeOverlay()


        thread {
            try {
                val remote = ReleaseClient.fetchLatestRelease(timeoutMs = 12000)
                mainHandler.post {
                    startUnifiedDownload(remote)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    refreshAllStatus()
                    showDarkDialog(
                        title = tr("LỖI KẾT NỐI"),
                        body = tr("Không thể lấy thông tin tải từ máy chủ:\n{}", e.localizedMessage),
                        primaryText = tr("ĐÓNG"),
                        secondaryText = null,
                    )
                }
            }
        }
    }

    private fun startUnifiedDownload(remote: RemoteReleaseInfo, picked: Uri? = null) {
        if (drastic.hasPendingSave()) {
            afterDrasticSave { startUnifiedDownload(remote, picked) }
            return
        }
        if (isDownloadActive) return
        if (remote.original && picked == null && !OriginalRom.ready(originalRom)) {
            showDarkDialog(
                title = tr("Cần ROM Black 2 gốc"),
                body = tr("Từ bản {}, game được dựng từ ROM Pokémon Black 2 gốc (USA, Europe).\n\nChọn file .nds gốc một lần, những lần sau launcher tự dùng lại. Save của bạn được giữ nguyên.", remote.version),
                primaryText = tr("CHỌN ROM GỐC"),
                secondaryText = tr("ĐÓNG"),
            ) {
                originalFor = remote
                pickOriginalLauncher.launch(arrayOf("*/*"))
            }
            return
        }
        dlCancelled.set(false)
        isDownloadActive = true
        lastDlTitle = tr("ĐANG TẢI ROM {}...", remote.version)
        lastDlProgress = 0
        lastDlStats = tr("Đang kết nối đến máy chủ cập nhật...")

        tvDlTitle.text = lastDlTitle
        pbDownload.progress = 0
        tvDlStats.text = lastDlStats
        btnDlCancel.setOnClickListener {
            dlCancelled.set(true)
            tvDlStats.text = tr("Đang hủy…")
        }
        openModalCard(cardDownload)

        val targetRomName = "Pokemon Legend Black 2 (${remote.version}).nds"
        val targetRomFile = File(romDir, targetRomName)
        val tempPartFile = File(romDir, "$targetRomName.part")

        thread {
            try {
                initEnvironment()
                if (tempPartFile.exists()) tempPartFile.delete()

                val (source, version) = getCurrentRomInfo()
                val status = { message: String ->
                    lastDlStats = message
                    mainHandler.post { tvDlStats.text = message }
                    Unit
                }
                if (picked != null) {
                    status(tr("Đang kiểm tra ROM gốc…"))
                    (contentResolver.openInputStream(picked) ?: throw OriginalRom.WrongRom()).use { OriginalRom.keep(it, originalRom, dlCancelled) }
                }
                val fetch = { url: String, part: File, bytes: Long ->
                    ReleaseClient.downloadFile(url, part, bytes, dlCancelled) { downloaded, total, pct, speedMbps ->
                        lastDlProgress = pct
                        lastDlStats = String.format(
                            Locale.US,
                            tr("Đã tải: %.1f MB / %.1f MB (%d%%)   •   %.2f MB/s"),
                            downloaded / (1024.0 * 1024.0),
                            total / (1024.0 * 1024.0),
                            pct,
                            speedMbps
                        )
                        mainHandler.post {
                            if (isOverlayOpen && cardDownload.visibility == View.VISIBLE) {
                                pbDownload.progress = lastDlProgress
                                tvDlStats.text = lastDlStats
                            }
                        }
                    }
                }

                check(!dlCancelled.get())
                if (remote.original) OriginalRom.prepare(remote, originalRom, tempPartFile, dlCancelled, status, fetch)
                else RomDelta.prepare(remote, source, version, tempPartFile, dlCancelled, status, fetch)

                check(!dlCancelled.get())
                // The save of the ROM being played comes first: another ROM's file may only look newer.
                val existing = source?.let { File(it.parentFile, it.nameWithoutExtension + ".sav") }?.takeIf { it.isFile } ?: findNewestSave()
                val newSave = File(romDir, targetRomName.removeSuffix(".nds") + ".sav")
                if (existing != null && existing != newSave) {
                    for (save in listOf(existing, newSave).filter { it.isFile }) {
                        val backup = File.createTempFile("save_pre_" + save.nameWithoutExtension + "_", ".bak", backupDir)
                        save.copyTo(backup, overwrite = true)
                        require(backup.length() == save.length())
                    }
                    val tempSave = File(romDir, newSave.name + ".part")
                    try {
                        existing.copyTo(tempSave, overwrite = true)
                        require(RomDelta.digest(tempSave, dlCancelled) == RomDelta.digest(existing, dlCancelled))
                        android.system.Os.rename(tempSave.path, newSave.path)
                    } finally {
                        tempSave.delete()
                    }
                }

                android.system.Os.rename(tempPartFile.path, targetRomFile.path)
                saveLocalVersion(remote.version, targetRomName)
                currentVersion = remote.version
                currentRomFileName = targetRomName
                mustPatch = null
                if (source != null && source != targetRomFile && source.parentFile == romDir &&
                    source.name == "Pokemon Legend Black 2 ($version).nds") source.delete()
                isDownloadActive = false

                mainHandler.post {
                    closeOverlay()
                    refreshAllStatus()
                    showDarkDialog(
                        title = tr("THÀNH CÔNG"),
                        body = tr("Đã cập nhật lên {} thành công!\n", remote.version) +
                            tr("Đã kiểm tra ROM mới.\n\n") +
                            tr("Bạn có thể bấm [VÀO GAME] ngay."),
                        primaryText = tr("VÀO GAME NGAY"),
                        secondaryText = tr("ĐÓNG"),
                    ) {
                        onClickPlay()
                    }
                }
            } catch (e: Exception) {
                if (tempPartFile.exists()) tempPartFile.delete()
                isDownloadActive = false
                // No network or no space: the game on this machine can still be played.
                if (e !is OriginalRom.WrongRom && !dlCancelled.get()) mustPatch = null
                mainHandler.post {
                    closeOverlay()
                    refreshAllStatus()
                    if (dlCancelled.get()) return@post
                    showDarkDialog(
                        title = tr("LỖI TẢI ROM"),
                        body = if (e is OriginalRom.WrongRom) e.localizedMessage.orEmpty() else tr("Không thể tải file ROM từ máy chủ:\n{}", e.localizedMessage),
                        primaryText = tr("ĐÓNG"),
                        secondaryText = null,
                    )
                }
            }
        }
    }

    private fun openGameFolder() {
        initEnvironment()
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ROM Folder", romDir.absolutePath))

        try {
            val docUri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Android/data/$packageName/files/rom"
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        } catch (_: Exception) {
        }

        showDarkDialog(
            title = tr("VỊ TRÍ THƯ MỤC GAME"),
            body = tr("Đường dẫn thư mục chứa ROM & Save đã được sao chép:\n{}\n\n", romDir.absolutePath) +
                tr("Dùng Cài đặt → Save để nhập, xuất hoặc mở các bản sao lưu trong ứng dụng."),
            primaryText = tr("ĐÃ HIỂU"),
            secondaryText = null,
        )
    }

    private fun onClickSyncSave() {
        val synced = detectAndSyncSave()
        refreshAllStatus()
        if (synced != null && currentSaveInfo != null) {
            showDarkDialog(
                title = tr("ĐỒNG BỘ SAVE THÀNH CÔNG"),
                body = tr("Đã quét và chuẩn hóa file Save khớp với phiên bản hiện tại!\n\n") +
                    "File save: ${currentSaveInfo!!.name}\n" +
                    tr("Dung lượng: {} KB", currentSaveInfo!!.sizeKb),
                primaryText = tr("VỀ CÀI ĐẶT"),
                secondaryText = null,
            ) {
                showSettingsOverlay()
            }
        } else {
            showDarkDialog(
                title = tr("CHƯA CÓ FILE SAVE"),
                body = tr("Chưa phát hiện file save (.sav) nào trong thư mục Game.\n\n") +
                    tr("Bạn có thể bấm [NHẬP FILE SAVE] để chọn file .sav/.dsv từ máy hoặc vào game chơi để tạo save mới."),
                primaryText = tr("NHẬP FILE SAVE"),
                secondaryText = tr("VỀ CÀI ĐẶT"),
            ) {
                pickSaveLauncher.launch(arrayOf("*/*"))
            }
        }
    }

    private fun showSaveImportTools() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(tr("Quét và chuẩn hóa save"))
            .setItems(arrayOf(tr("Quét thư mục game"), tr("Nhập file save (.sav / .dsv)"))) { _, item ->
                if (item == 0) onClickSyncSave() else pickSaveLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton(tr("Hủy"), null).show()
    }

    private fun onClickExportSave() {
        val (romFile, _) = getCurrentRomInfo()
        val current = detectAndSyncSave(romFile)?.takeIf { it.isFile }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(tr("Xuất file save"))
            .setItems(arrayOf(tr("Save đang chơi trên máy"), tr("Save trên cloud"))) { _, item ->
                if (item == 0) {
                    if (current != null) exportSave(current)
                    else cloudMessage(tr("Máy này chưa có file save để xuất."))
                } else {
                    exportCloudSave()
                }
            }
            .setNegativeButton(tr("Hủy"), null).show()
    }

    private fun showLocalBackups() {
        val backups = backupDir.listFiles()?.filter {
            it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("sav", "bak") &&
                !it.name.startsWith("drastic-recovery-")
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (backups.isEmpty()) {
            cloudMessage(tr("Máy này chưa có bản sao lưu cũ."))
            return
        }
        val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        val options = backups.map { "${format.format(Date(it.lastModified()))} · ${it.nameWithoutExtension}" }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(tr("Thư mục backup save"))
            .setItems(options.toTypedArray()) { _, item -> exportSave(backups[item]) }
            .setNegativeButton(tr("Hủy"), null).show()
    }

    private fun cloudExportDirectory() = File(cacheDir, "cloud-export")

    private fun exportCloudSave() {
        if (cloud.account() == null) {
            cloudMessage(tr("Bấm thẻ tài khoản trong Cài đặt để đăng nhập trước khi xuất save cloud."))
            return
        }
        runCloudWork({
            val remote = cloud.latest() ?: throw java.io.IOException(tr("Tài khoản chưa có save trên cloud."))
            val cache = cloudExportDirectory()
            if (!cache.isDirectory && !cache.mkdirs()) throw java.io.IOException(tr("Không tạo được tệp xuất save."))
            val source = File(cache, "Pokemon Legend Black 2 - cloud.sav")
            DraSticGameFiles.writeSave(source, remote.data)
            source
        }) { exportSave(it) }
    }

    private fun exportSave(source: File) {
        exportSource = source
        exportSaveLauncher.launch(source.nameWithoutExtension + ".sav")
    }

    private fun importRomFromUri(uri: Uri) {
        val fileName = resolveFileName(uri) ?: "Pokemon Legend Black 2.nds"
        if (!fileName.lowercase(Locale.ROOT).endsWith(".nds")) {
            Toast.makeText(this, tr("Vui lòng chọn đúng file ROM đuôi .nds!"), Toast.LENGTH_LONG).show()
            return
        }
        try {
            initEnvironment()
            val dest = File(romDir, fileName)
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            }
            val match = Regex("""Beta[. ](\d+\.\d+\.\d+)""", RegexOption.IGNORE_CASE).find(fileName)
            currentVersion = if (match != null) "Beta ${match.groupValues[1]}" else currentVersion
            currentRomFileName = fileName
            saveLocalVersion()
            closeOverlay()
            refreshAllStatus()
            Toast.makeText(this, tr("Đã nạp ROM: {}", fileName), Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, tr("Lỗi nhập file ROM: {}", e.localizedMessage), Toast.LENGTH_LONG).show()
        }
    }

    private fun importSaveFromUri(uri: Uri) {
        val fileName = resolveFileName(uri) ?: "imported.sav"
        val lower = fileName.lowercase(Locale.ROOT)
        if (!lower.endsWith(".sav") && !lower.endsWith(".dsv")) {
            Toast.makeText(this, tr("Vui lòng chọn file save đuôi .sav hoặc .dsv!"), Toast.LENGTH_LONG).show()
            return
        }
        try {
            initEnvironment()
            var bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException(tr("Không thể đọc file save"))

            // If DeSmuME .dsv (512KB + footer), extract clean 512KB raw battery save
            if (lower.endsWith(".dsv") && bytes.size > 524288) {
                bytes = bytes.copyOf(524288)
            }

            val (romFile, _) = getCurrentRomInfo()
            val targetName = if (romFile != null) {
                "${romFile.nameWithoutExtension}.sav"
            } else {
                "Pokemon Legend Black 2.sav"
            }
            val dest = File(romDir, targetName)
            if (dest.exists()) {
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                dest.copyTo(File(backupDir, "save_pre_import_$ts.bak"), overwrite = true)
            }
            dest.writeBytes(bytes)
            detectAndSyncSave(romFile)
            refreshAllStatus()
            Toast.makeText(this, tr("Đã nhập và chuẩn hóa save: {}", targetName), Toast.LENGTH_LONG).show()
            showSettingsOverlay()
        } catch (e: Exception) {
            Toast.makeText(this, tr("Lỗi nhập file save: {}", e.localizedMessage), Toast.LENGTH_LONG).show()
        }
    }

    private fun exportSaveToUri(destUri: Uri, sav: File) {
        try {
            val parent = sav.canonicalFile.parentFile
            if (!sav.isFile || (parent != romDir.canonicalFile && parent != backupDir.canonicalFile &&
                    parent != cloudExportDirectory().canonicalFile)) {
                throw IllegalStateException(tr("Không tìm thấy file save đã chọn."))
            }
            val data = sav.readBytes()
            val stream = contentResolver.openOutputStream(destUri) ?: throw IllegalStateException(tr("Không mở được tệp đích."))
            stream.use { it.write(data) }
            Toast.makeText(this, tr("Đã xuất file save: {}", sav.name), Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, tr("Lỗi xuất file save: {}", e.localizedMessage), Toast.LENGTH_LONG).show()
        }
    }

    private fun backupActiveSaveSilent() {
        try {
            val (romFile, ver) = getCurrentRomInfo()
            val sav = detectAndSyncSave(romFile) ?: return
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val tag = ver.ifEmpty { "game" }
            sav.copyTo(File(backupDir, "save_${tag}_$ts.bak"), overwrite = true)
        } catch (_: Exception) {
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
        return uri.path?.substringAfterLast('/')
    }
}
