package com.example.compilationmaker

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.widget.PopupMenu
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Base64
import android.util.Rational
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.work.ExistingWorkPolicy
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.compilationmaker.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.system.measureTimeMillis

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedVideoUri: Uri? = null
    private var selectedBatchUris: List<Uri> = emptyList()
    private val batchQueue by lazy { BatchQueue(this) }
    private val completionAutomation by lazy { CompletionAutomation(this) }
    private val completionUiPrefs by lazy { getSharedPreferences("completion_ui",MODE_PRIVATE) }
    private var syncingCompletionControls = false
    private var completionOptionsExpanded = true
    private var pendingDeletionIds: List<String> = emptyList()
    private val completionDeletionLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        completionAutomation.resolvePending(pendingDeletionIds,result.resultCode == Activity.RESULT_OK)
        pendingDeletionIds = emptyList()
        if (::binding.isInitialized) refreshCompletionControls()
        emitTransientStatus(if (result.resultCode == Activity.RESULT_OK) "Original deletion approved" else "Originals kept")
    }
    private var batchInfo: LiveData<List<WorkInfo>>? = null
    private var activeBatch: BatchPlan? = null
    private var selectionRevision = 0
    private var editAreaAfterPick = false
    private var pipStage = "Starting"
    private val areaStore by lazy { SavedScanArea(getSharedPreferences("roi_prefs", MODE_PRIVATE)) }
    private val profilePrefs by lazy { getSharedPreferences("scan_options", MODE_PRIVATE) }
    private var scanArea = defaultScanArea
    private var isBusy = false
    private val statusFeedLines = ArrayDeque<String>()
    private val logTag = "CompilationMaker"
    private val previewHandler = Handler(Looper.getMainLooper())
    private var lastProgressText = ""
    private var lastProgressPercent = -1
    private var lastProgressUpdateMs = 0L
    private var notificationChannelReady = false
    private var lastNotificationUpdateMs = 0L
    private var lastNotificationProgressPercent = -1
    private var pendingCompilationFile: File? = null
    private var pendingCompilationFormat: ExportFormat? = null
    private var pendingCompilationUri: Uri? = null
    private var isCompilationPreviewScrubbing = false
    private var selectedCompilationPreviewMs = 0
    private val permissionRequestLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.any { it }) {
                emitTransientStatus("Permissions updated")
            } else {
                emitTransientStatus("Video access permission is still required")
            }
        }

    private val videoPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val edit = editAreaAfterPick
            editAreaAfterPick = false
            val data = result.data
            if (result.resultCode != Activity.RESULT_OK || data == null || hasActiveCompilation()) return@registerForActivityResult
            val uris = buildList {
                data.clipData?.let { clip -> for (index in 0 until clip.itemCount) add(clip.getItemAt(index).uri) }
                data.data?.let(::add)
            }.distinct()
            if (uris.isEmpty()) return@registerForActivityResult
            selectionRevision++
            uris.forEach { uri ->
                val grant = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                if (grant != 0) runCatching { contentResolver.takePersistableUriPermission(uri,grant) }
                else runCatching { contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            clearBatchFocus()
            clearPendingCompilationPreview(deleteFile = false)
            dismissCompilationWorkObserver()
            selectedBatchUris = uris
            selectedVideoUri = uris.first()
            latestWorkManagerState = null
            currentPipelineState = CompilationPipelineState.VIDEO_SELECTED
            binding.selectedVideo.text = if (uris.size == 1) sourceDisplayName(this, uris.first()) else "${uris.size} videos selected"
            binding.processButton.text = if (uris.size == 1) "Build compilation" else "Build ${uris.size} compilations"
            persistDraftState(CompilationPipelineState.VIDEO_SELECTED, "Ready")
            clearStatusFeed("Ready")
            setUiBusy(false)
            refreshPersonalTimings()
            if (edit) editScanArea()
        }

    private fun launchVideoPicker(forArea: Boolean = false) {
        editAreaAfterPick = forArea
        videoPickerLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, !forArea)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            if (completionAutomation.options().autoDelete) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        })
    }

    private fun editScanArea() {
        if (hasActiveCompilation()) return
        val source = selectedVideoUri ?: return launchVideoPicker(forArea = true)
        showScanAreaEditor(source, scanArea) { chosen ->
            scanArea = chosen
            refreshPersonalTimings()
            areaStore.save(chosen)
            Toast.makeText(this, "Scan area saved for all videos", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setUpCompletionControls() {
        completionOptionsExpanded = completionUiPrefs.getBoolean("expanded",true)
        binding.installedVersionText.text = "v${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE}"
        binding.completionOptionsHeader.setOnClickListener {
            setCompletionOptionsExpanded(!completionOptionsExpanded)
        }
        binding.autoSaveSwitch.setOnCheckedChangeListener { _, enabled ->
            if (!syncingCompletionControls) setAutoSave(enabled)
        }
        binding.autoDeleteSwitch.setOnCheckedChangeListener { _, enabled ->
            if (!syncingCompletionControls) setAutoDelete(enabled)
        }
        binding.approveDeletionButton.setOnClickListener { offerCompletionDeletion() }
        refreshCompletionControls()
    }

    private fun setCompletionOptionsExpanded(expanded: Boolean) {
        completionOptionsExpanded = expanded
        completionUiPrefs.edit().putBoolean("expanded",expanded).apply()
        refreshCompletionControls()
    }

    private fun refreshCompletionControls() {
        val options = completionAutomation.options()
        syncingCompletionControls = true
        try {
            binding.autoSaveSwitch.isChecked = options.autoSave
            binding.autoDeleteSwitch.isChecked = options.autoDelete
        } finally { syncingCompletionControls = false }
        val saveLabel = if (options.autoSave) "Auto-save on" else "Manual save"
        val deleteLabel = if (options.autoDelete) "Auto-delete on" else "Keep originals"
        binding.completionOptionsHeader.text =
            if (completionOptionsExpanded) "▾ Completion options" else "▸ $saveLabel · $deleteLabel"
        binding.completionOptionsHeader.contentDescription =
            if (completionOptionsExpanded) "Collapse completion options" else "Expand completion options"
        binding.completionOptionsPanel.visibility = if (completionOptionsExpanded) View.VISIBLE else View.GONE
        binding.completionOptionsHint.text = when {
            options.autoDelete -> "Save to Movies first. Delete only confirmed originals after verification; Android may ask for approval."
            options.autoSave -> "Save to Movies/CompilationMaker automatically. Keep originals."
            else -> "Save compilations manually. Keep originals."
        }
        val pending = completionAutomation.pending().size
        binding.approveDeletionButton.visibility = if (pending > 0) View.VISIBLE else View.GONE
        binding.approveDeletionButton.text = "Approve original deletion ($pending)"
    }

    private fun setAutoSave(enabled: Boolean) {
        val next = completionAutomation.options().withSave(enabled)
        completionAutomation.setOptions(next)
        refreshCompletionControls()
        emitTransientStatus(if (next.autoSave) "Auto-save enabled" else "Auto-save off · originals kept")
    }

    private fun setAutoDelete(enabled: Boolean) {
        val current = completionAutomation.options()
        if (!enabled) {
            completionAutomation.setOptions(current.withDelete(false))
            refreshCompletionControls()
            emitTransientStatus("Auto-delete off · originals kept")
            return
        }
        // Keep the switch in its persisted state until explicit consent.
        refreshCompletionControls()
        AlertDialog.Builder(this).setTitle("Automatically delete original videos?")
            .setMessage("This also enables auto-save. Only a confirmed compilation with a verified public copy in Movies can trigger deletion. Android may ask for permission. Failed and provisional compilations keep their originals.")
            .setPositiveButton("Enable") { _,_ ->
                completionAutomation.setOptions(completionAutomation.options().withDelete(true))
                refreshCompletionControls()
                emitTransientStatus("Auto-save and auto-delete enabled")
            }.setNegativeButton("Keep originals",null)
            .setOnDismissListener { refreshCompletionControls() }
            .show()
    }

    private fun offerCompletionDeletion() {
        if (Build.VERSION.SDK_INT < 30 || pendingDeletionIds.isNotEmpty() ||
            isFinishing || isDestroyed || (Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode)) return
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                completionAutomation.pending().filter { completionAutomation.validPublicCopy(it) }
                    .mapNotNull { row -> completionAutomation.mediaItem(Uri.parse(row.source))?.let { row.id to it } }
            }
            if (candidates.isEmpty() || !completionAutomation.options().autoDelete ||
                pendingDeletionIds.isNotEmpty() || isFinishing || isDestroyed ||
                !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@launch
            // Android owns the permission dialog and performs the MediaStore deletion on approval.
            try {
                val request = MediaStore.createDeleteRequest(contentResolver,candidates.map { it.second }.distinct())
                pendingDeletionIds = candidates.map { it.first }
                completionDeletionLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                pendingDeletionIds = emptyList()
                emitTransientStatus("Android could not authorize deletion; originals kept")
                AppLog.w(this@MainActivity,logTag,"Completion deletion request failed",e)
            }
        }
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "Change scan area").isEnabled = !hasActiveCompilation()
            menu.add(0, 2, 1, "Batch results")
            menu.add(0, 3, 2, "Scan compiled videos & storage cleanup").isEnabled = !hasActiveCompilation()
            menu.add(0,7,4,"Completion options")
            val pending = completionAutomation.pending().size
            if (pending > 0) menu.add(0,10,5,"Approve original deletion ($pending)")
            menu.add(0, 4, 5, "Check for updates")
            menu.add(0, 5, 4, "View log")
            menu.add(0, 11, 6, "Version manager")
            val showExperimental = profilePrefs.getBoolean("showExperimentalProfiles", false)
            menu.add(0, 12, 7, if (showExperimental) "Hide experimental scans" else "Show experimental scans")
                .isEnabled = !hasActiveCompilation()
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> editScanArea()
                    2 -> showBatchHistory()
                    3 -> openStorageCleanup()
                    4 -> checkForUpdates(force = true)
                    5 -> showCrashLogDialog()
                    6 -> openStorageCleanup()
                    7 -> {
                        setCompletionOptionsExpanded(true)
                        binding.mainPanel.post { binding.mainPanel.smoothScrollTo(0,binding.completionOptionsContainer.top) }
                    }
                    10 -> offerCompletionDeletion()
                    11 -> openVersionManager()
                    12 -> {
                        profilePrefs.edit().putBoolean("showExperimentalProfiles", !showExperimental).apply()
                        applyScanHistory(emptyList())
                        refreshPersonalTimings()
                    }
                }
                true
            }
        }.show()
    }

    private fun openStorageCleanup() {
        if (hasActiveCompilation()) {
            emitTransientStatus("Finish the current compilation before cleanup")
            return
        }
        startActivity(Intent(this,CleanupActivity::class.java))
    }

    private lateinit var qualitySpinner: Spinner
    private lateinit var formatSpinner: Spinner
    private lateinit var scanSpeedSpinner: Spinner
    private lateinit var compilationPreview: VideoView
    private lateinit var compilationPreviewSeekBar: SeekBar
    private lateinit var playCompilationPreviewButton: Button
    private lateinit var saveCompilationButton: Button
    private lateinit var discardCompilationButton: Button
    private lateinit var shareCompilationButton: Button
    private lateinit var openCompilationButton: Button
    private lateinit var progressPercentText: TextView
    private lateinit var transitionStyleSpinner: Spinner

    private val qualityOptions = orderSelectorOptions(ExportQuality.entries, emptyMap()) { it.ordinal }
    private val formatOptions = orderSelectorOptions(ExportFormat.entries, emptyMap()) { it.ordinal }
    private val transitionStyleOptions = orderSelectorOptions(TransitionStyle.entries, emptyMap()) { it.ordinal }
    private var checkpointProfiles = compilationScanProfiles().toList()
    private val compilationWorkName = CompilationJobContract.UNIQUE_WORK_NAME
    private val progressNotificationChannelId = COMPILATION_NOTIFICATION_CHANNEL_ID
    private val progressNotificationId = ACTIVITY_PROGRESS_NOTIFICATION_ID
    private val updateNotificationChannelId = "compilation_updates"
    private val updateNotificationId = 6110
    private val workManager by lazy { WorkManager.getInstance(this) }
    private var compilationWorkId: UUID? = null
    private var activeWorkInfoLiveData: LiveData<WorkInfo?>? = null
    private var activeWorkObserver: Observer<WorkInfo?>? = null
    private val compilationJobStore by lazy { CompilationJobStore(applicationContext) }
    private var currentPipelineState = CompilationPipelineState.IDLE
    private var latestWorkManagerState: WorkInfo.State? = null
    private var compilationStartInFlight = false
    private var compilationRestoreInFlight = false
    private var terminalHandlingWorkId: UUID? = null
    private val updateManifestRawEndpoint =
        "https://raw.githubusercontent.com/hughbechainez-byte/CompilationMaker/master/app-update.json"
    private val updateManifestBlobEndpoint =
        "https://api.github.com/repos/hughbechainez-byte/CompilationMaker/contents/app-update.json"
    private val fallbackReleaseEndpoint =
        "https://api.github.com/repos/hughbechainez-byte/CompilationMaker/releases/latest"
    private val fallbackReleasesEndpoint =
        "https://api.github.com/repos/hughbechainez-byte/CompilationMaker/releases?per_page=20"
    private val updateCooldownMs = 60L * 60L * 1000L
    private var updateCheckInFlight = false
    private var updateDownloadInFlight = false
    private val updatePrefs by lazy { getSharedPreferences("update_prefs", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        installCrashRecorder(this)
        scanArea = areaStore.load(compilationJobStore.load()?.settings?.scanWindowJson)
        editAreaAfterPick = savedInstanceState?.getBoolean("editingArea") ?: false
        pendingDeletionIds = savedInstanceState?.getStringArrayList("completionDeletionIds").orEmpty()
        selectedBatchUris = savedInstanceState?.getStringArrayList("selection")?.map(Uri::parse).orEmpty()
        selectedVideoUri = selectedBatchUris.firstOrNull()
        setUpUi()
        ensureProgressNotificationChannel()
        ensureUpdateNotificationChannel()
        requestPermissionsIfNeeded()
        checkForUpdates()
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putBoolean("editingArea", editAreaAfterPick)
        state.putStringArrayList("selection", ArrayList(selectedBatchUris.map(Uri::toString)))
        state.putStringArrayList("completionDeletionIds",ArrayList(pendingDeletionIds))
    }

    override fun onResume() {
        super.onResume()
        refreshPersonalTimings()
        if (pendingCompilationFile?.isFile == false) clearPendingCompilationPreview(deleteFile = false)
        refreshCompletionControls()
        checkForUpdates()
        if (!hasActiveCompilation()) offerCompletionDeletion()
    }

    override fun onUserLeaveHint() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasActiveCompilation() &&
            !isInPictureInPictureMode && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
            runCatching { enterPictureInPictureMode(params) }
                .onFailure { AppLog.w(this, logTag, "Could not open picture-in-picture", it) }
        }
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(inPip, config)
        binding.mainPanel.visibility = if (inPip) View.GONE else View.VISIBLE
        binding.pipPanel.visibility = if (inPip) View.VISIBLE else View.GONE
        binding.pipPercent.text = "${lastProgressPercent.coerceAtLeast(0)}%"
        binding.pipStage.text = pipStage
    }

    override fun onDestroy() {
        batchInfo?.removeObservers(this)
        dismissCompilationWorkObserver()
        stopCompilationPreviewProgressUpdates()
        super.onDestroy()
    }

    private fun setUpUi() {
        qualitySpinner = binding.qualityPicker
        formatSpinner = binding.formatPicker
        scanSpeedSpinner = binding.scanSpeedPicker
        transitionStyleSpinner = binding.transitionStylePicker
        compilationPreview = binding.compilationPreview
        compilationPreviewSeekBar = binding.compilationPreviewSeekBar
        playCompilationPreviewButton = binding.playCompilationPreviewButton
        saveCompilationButton = binding.saveCompilationButton
        discardCompilationButton = binding.discardCompilationButton
        shareCompilationButton = binding.shareCompilationButton
        openCompilationButton = binding.openCompilationButton
        progressPercentText = binding.progressPercentText
        binding.selectButton.setOnClickListener { launchVideoPicker() }
        binding.menuButton.setOnClickListener(::showMenu)
        binding.cleanupShortcut.setOnClickListener { openStorageCleanup() }
        binding.updateShortcut.setOnClickListener { checkForUpdates(force = true) }
        binding.stopCompilationButton.setOnClickListener { confirmStopCompilation() }
        binding.benchmarkButton.setOnClickListener { showBenchmarks() }
        binding.versionManagerButton.setOnClickListener { openVersionManager() }
        binding.hybridExportSwitch.isChecked = profilePrefs.getBoolean("hybridExport",false)
        binding.hybridExportSwitch.setOnCheckedChangeListener { _,v -> profilePrefs.edit().putBoolean("hybridExport",v).apply(); if(v) binding.fastExportSwitch.isChecked=false; updateExportModeSummary(); refreshPersonalTimings() }
        // Every selectable scan profile enables the index internally. Retain the legacy preference
        // for saved jobs and historical comparisons, without presenting a switch that has no effect.
        binding.indexedRefinementSwitch.visibility = View.GONE
        binding.indexedRefinementSwitch.isChecked = profilePrefs.getBoolean("indexed",false)
        binding.indexedRefinementSwitch.setOnCheckedChangeListener { _,v -> profilePrefs.edit().putBoolean("indexed",v).apply(); refreshPersonalTimings() }
        binding.fastExportSwitch.isChecked = profilePrefs.getBoolean("fastExport",false)
        binding.fastExportSwitch.setOnCheckedChangeListener { _,v -> profilePrefs.edit().putBoolean("fastExport",v).apply(); if(v) binding.hybridExportSwitch.isChecked=false; updateExportModeSummary(); refreshPersonalTimings() }
        updateExportModeSummary()
        binding.batchResultsButton.setOnClickListener { showBatchHistory() }
        setUpCompletionControls()

        compilationPreview.setOnPreparedListener { mediaPlayer ->
            val duration = max(1, mediaPlayer.duration)
            compilationPreviewSeekBar.max = duration
            compilationPreviewSeekBar.progress = 0
            compilationPreviewSeekBar.isEnabled = true
            selectedCompilationPreviewMs = 0
            compilationPreview.seekTo(0)
            compilationPreview.pause()
            playCompilationPreviewButton.text = "Play"
            startCompilationPreviewProgressUpdates()
        }

        compilationPreview.setOnCompletionListener {
            selectedCompilationPreviewMs = 0
            compilationPreviewSeekBar.progress = 0
            playCompilationPreviewButton.text = "Play"
        }

        compilationPreviewSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                isCompilationPreviewScrubbing = true
                selectedCompilationPreviewMs = progress
                compilationPreview.seekTo(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                isCompilationPreviewScrubbing = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                selectedCompilationPreviewMs = seekBar.progress
                compilationPreview.seekTo(selectedCompilationPreviewMs)
                isCompilationPreviewScrubbing = false
            }
        })

        playCompilationPreviewButton.setOnClickListener {
            if (pendingCompilationFile == null) {
                emitTransientStatus("Build a compilation preview first.")
                return@setOnClickListener
            }
            if (compilationPreview.isPlaying) {
                compilationPreview.pause()
                playCompilationPreviewButton.text = "Play"
            } else {
                compilationPreview.start()
                playCompilationPreviewButton.text = "Pause"
                startCompilationPreviewProgressUpdates()
            }
        }

        saveCompilationButton.setOnClickListener {
            savePendingCompilation()
        }

        shareCompilationButton.setOnClickListener {
            sharePendingCompilation()
        }

        openCompilationButton.setOnClickListener {
            openPendingCompilation()
        }

        discardCompilationButton.setOnClickListener {
            clearPendingCompilationPreview(deleteFile = true)
            persistDraftState(CompilationPipelineState.READY, "Compilation preview discarded")
            emitTransientStatus("Compilation preview discarded.")
        }

        binding.processButton.setOnClickListener {
            if (isBusy || compilationStartInFlight || hasActiveCompilation()) return@setOnClickListener
            if (selectedBatchUris.size > 1) {
                val quality = qualityOptions.getOrElse(qualitySpinner.selectedItemPosition) { ExportQuality.Low }
                val format = formatOptions.getOrElse(formatSpinner.selectedItemPosition) { ExportFormat.Mp4 }
                val transitionStyle = transitionStyleOptions.getOrElse(transitionStyleSpinner.selectedItemPosition) { TransitionStyle.Gradual }
                compilationStartInFlight = true
                setUiBusy(true)
                startBatchCompilation(selectedBatchUris, quality, format, transitionStyle)
                return@setOnClickListener
            }
            val source = selectedVideoUri
            if (source == null) {
                Toast.makeText(this, "Pick a video first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val quality = qualityOptions.getOrElse(qualitySpinner.selectedItemPosition) { ExportQuality.Low }
            val format = formatOptions.getOrElse(formatSpinner.selectedItemPosition) { ExportFormat.Mp4 }
            val transitionStyle = transitionStyleOptions.getOrElse(transitionStyleSpinner.selectedItemPosition) { TransitionStyle.Gradual }
            compilationStartInFlight = true
            setUiBusy(true)
            startCompilationJob(source, quality, format, transitionStyle)
        }
        qualitySpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            qualityOptions.map { it.label },
        )

        qualitySpinner.setSelection(selectorPosition(qualityOptions, null, ExportQuality.Low.ordinal) { it.ordinal }, false)
        formatSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            formatOptions.map { it.label },
        )
        formatSpinner.setSelection(selectorPosition(formatOptions, null, ExportFormat.Mp4.ordinal) { it.ordinal }, false)
        applyScanHistory(emptyList())
        scanSpeedSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                checkpointProfiles.getOrNull(position)?.scannerProfileId?.let {
                    profilePrefs.edit().putString("profile", it).apply()
                }
                binding.turboRiskHint.visibility = if (checkpointProfiles.getOrNull(position)?.scannerProfileId in setOf("FAST_TURBO_45","HYPER_15","HYPER_10")) View.VISIBLE else View.GONE
            }
        }
        binding.personalTimingsButton.setOnClickListener { refreshPersonalTimings(showReport = true) }
        transitionStyleSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            transitionStyleOptions.map { it.label },
        )
        transitionStyleSpinner.setSelection(selectorPosition(transitionStyleOptions, null, TransitionStyle.Gradual.ordinal) { it.ordinal }, false)
        transitionStyleSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshPersonalTimings()
            }
        }
        binding.progressBar.max = 100
        progressPercentText.text = "0%"
        clearStatusFeed("Ready")
        if (readCrashReport(this) != null) {
            emitLogStatus("Crash log available. Tap Open crash log.")
        }
        val batch = batchQueue.focused()
        if (batch != null) observeBatch(batch) else restoreActiveCompilationWork()
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.READ_MEDIA_VIDEO
            needed += Manifest.permission.POST_NOTIFICATIONS
        } else {
            needed += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (needed.isNotEmpty() && needed.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            permissionRequestLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startCompilationJob(
        uri: Uri,
        quality: ExportQuality,
        format: ExportFormat,
        transitionStyle: TransitionStyle
    ) {
        lifecycleScope.launch {
            try {
                startCompilationJobOnBackgroundThread(uri, quality, format, transitionStyle)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                recordHandledWorkerFailure(
                    this@MainActivity,
                    logTag,
                    "Compilation enqueue failed",
                    failure
                )
                currentPipelineState = CompilationPipelineState.FAILED
                emitCompilationProgress(
                    "Unable to queue compilation: ${failure.message ?: failure::class.java.simpleName}",
                    100
                )
                setUiBusy(false)
                isBusy = false
            } finally {
                compilationStartInFlight = false
            }
        }
    }

    private suspend fun startCompilationJobOnBackgroundThread(
        uri: Uri,
        quality: ExportQuality,
        format: ExportFormat,
        transitionStyle: TransitionStyle
    ) {
        val previousRecord = compilationJobStore.load()
        val uniqueWorkInfos = withContext(Dispatchers.IO) {
            workManager.getWorkInfosForUniqueWork(compilationWorkName).get()
        }
        val preflightDecision = decideUniqueCompilationEnqueue(
            proposedWorkId = "pending-explicit-request",
            persistedWorkId = previousRecord?.workId,
            persistedWorkIsActive = previousRecord?.state?.isActive == true,
            uniqueWork = uniqueWorkInfos.map { workInfo ->
                UniqueCompilationWorkSnapshot(
                    workId = workInfo.id.toString(),
                    isActive = isActiveWorkManagerState(workInfo.state)
                )
            }
        )
        if (preflightDecision.action == CompilationEnqueueAction.ATTACH_EXISTING) {
            val existing = uniqueWorkInfos.firstOrNull {
                it.id.toString() == preflightDecision.workIdToPersistAndObserve
            } ?: throw IllegalStateException("Persisted active work disappeared during enqueue preflight")
            AppLog.i(
                this@MainActivity,
                logTag,
                "work UUID=${existing.id} unique work name=$compilationWorkName enqueue policy=KEEP " +
                    "previous job state=${existing.state} new job state=ATTACHED cancellation reason=none"
            )
            attachToCompilationWork(existing, previousRecord)
            emitTransientStatus("Compilation already active; reconnected to ${existing.id}")
            return
        }
        val replaceStaleWork = preflightDecision.action == CompilationEnqueueAction.REPLACE_STALE
        if (replaceStaleWork) {
            AppLog.w(
                this@MainActivity,
                logTag,
                "Explicit new compilation will REPLACE orphaned active unique work because no matching active durable record exists"
            )
        }

        val scanProfile = selectedCheckpointProfile()
        val requestedScanMode = scanProfile.mode

        clearPendingCompilationPreview(deleteFile = false)
        setUiBusy(true)
        isBusy = true
        clearStatusFeed("Queued")

        val scanWindowJson = scanArea.toAreaJson()
        val expectedOutput = createExpectedCompilationOutput(format)

        val inputData = Data.Builder()
            .putString(CompilationWorker.KEY_SOURCE_URI, uri.toString())
            .putString(CompilationWorker.KEY_SCAN_WINDOW, scanWindowJson)
            .putInt(CompilationWorker.KEY_SCAN_MODE, requestedScanMode.ordinal)
            .putLong(CompilationWorker.KEY_CHECKPOINT_INTERVAL_MS, scanProfile.frameStepMs)
            .putString(CompilationWorker.KEY_SCANNER_PROFILE_ID, scanProfile.scannerProfileId)
            .putBoolean("indexedRefinement",profilePrefs.getBoolean("indexed",false))
            .putBoolean("fastExport",profilePrefs.getBoolean("fastExport",false))
            .putBoolean("hybridExport",profilePrefs.getBoolean("hybridExport",false))
            .putInt(CompilationWorker.KEY_EXPERIMENTAL_DOWNSCALE, 0)
            .putInt(CompilationWorker.KEY_QUALITY_ORDINAL, quality.ordinal)
            .putInt(CompilationWorker.KEY_FORMAT_ORDINAL, format.ordinal)
            .putInt(CompilationWorker.KEY_TRANSITION_STYLE_ORDINAL, transitionStyle.ordinal)
            .putInt(CompilationWorker.KEY_VIDEO_ROTATION, 0)
            .putString(CompilationJobContract.KEY_EXPECTED_OUTPUT_PATH, expectedOutput.absolutePath)
            .build()

        val request = OneTimeWorkRequestBuilder<CompilationWorker>()
            .setInputData(inputData)
            .build()
        val enqueuePolicy = if (replaceStaleWork) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

        val now = System.currentTimeMillis()
        val record = CompilationJobRecord(
            workId = request.id.toString(),
            uniqueWorkName = compilationWorkName,
            sourceUri = uri.toString(),
            expectedOutputPath = expectedOutput.absolutePath,
            state = CompilationPipelineState.QUEUED,
            stage = "queued",
            progressPercent = 0,
            progressMessage = "Compilation queued",
            createdAtMs = now,
            updatedAtMs = now,
            outputUri = compilationContentUri(expectedOutput).toString(),
            sourcePermissionPersisted = contentResolver.persistedUriPermissions.any { permission ->
                permission.uri == uri && permission.isReadPermission
            },
            settings = CompilationJobSettings(
                scanWindowJson = scanWindowJson,
                scanModeOrdinal = requestedScanMode.ordinal,
                checkpointIntervalMs = scanProfile.frameStepMs,
                experimentalDownscale = 0,
                qualityOrdinal = quality.ordinal,
                formatOrdinal = format.ordinal,
                transitionStyleOrdinal = transitionStyle.ordinal,
                videoRotation = 0
            )
        )
        if (!compilationJobStore.save(record)) {
            expectedOutput.delete()
            throw IllegalStateException("Could not persist compilation job before enqueue")
        }
        currentPipelineState = CompilationPipelineState.QUEUED
        emitCompilationProgress(
            "Starting ${if (requestedScanMode == ScanMode.Experimental) "legacy experimental" else "PTS-aware OCR"} scan " +
                "(${scanProfile.label}) and preparing output...",
            0
        )

        val accepted = withContext(Dispatchers.IO) {
            workManager.enqueueUniqueWork(compilationWorkName, enqueuePolicy, request).result.get()
            val unique = workManager.getWorkInfosForUniqueWork(compilationWorkName).get()
            unique.firstOrNull { isActiveWorkManagerState(it.state) }
                ?: run {
                    val requested = workManager.getWorkInfoById(request.id).get()
                    if (requested?.state?.let(::isActiveWorkManagerState) == true) requested else null
                }
                ?: workManager.getWorkInfoById(request.id).get()
        } ?: throw IllegalStateException("WorkManager did not retain the queued compilation")

        if (accepted.id != request.id) {
            expectedOutput.delete()
            val acceptedRecord = previousRecord?.takeIf { it.workId == accepted.id.toString() }
                ?: record.copy(
                    workId = accepted.id.toString(),
                    expectedOutputPath = "",
                    outputUri = "",
                    stage = "metadata recovery",
                    progressMessage = "Attached to existing unique work; original output metadata was unavailable",
                    errorStage = "metadata recovery",
                    errorMessage = "$enqueuePolicy retained a different WorkRequest"
                )
            compilationJobStore.save(acceptedRecord)
            AppLog.w(
                this@MainActivity,
                logTag,
                "KEEP attached existing UUID=${accepted.id}; generated UUID=${request.id} was not accepted"
            )
            emitLogStatus("Compilation queue returned ${accepted.id}, not ${request.id}. Continuing with active queued work request.")
        }

        if (accepted.id != request.id && previousRecord == null && accepted.state.let { terminalState ->
                terminalState == WorkInfo.State.SUCCEEDED ||
                    terminalState == WorkInfo.State.FAILED ||
                    terminalState == WorkInfo.State.CANCELLED
            }) {
            currentPipelineState = CompilationPipelineState.FAILED
            emitCompilationProgress(
                "Unable to start new compilation queue. The queued request was already terminal.",
                100
            )
            setUiBusy(false)
            isBusy = false
            return
        }
        AppLog.i(
            this@MainActivity,
            logTag,
            "work UUID=${accepted.id} unique work name=$compilationWorkName enqueue policy=$enqueuePolicy " +
                "previous job state=${previousRecord?.state ?: "none"} new job state=${accepted.state} cancellation reason=none"
        )
        attachToCompilationWork(accepted, compilationJobStore.load())
    }

    private fun startBatchCompilation(uris: List<Uri>, quality: ExportQuality, format: ExportFormat, transitionStyle: TransitionStyle) {
        isBusy = true
        val area = scanArea.toAreaJson()
        val profile = requireNotNull(selectedCheckpointProfile().scannerProfileId)
        lifecycleScope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    val items = uris.distinct().map { uri ->
                        BatchItem(UUID.randomUUID(), uri.toString(), sourceDisplayName(this@MainActivity, uri),
                            createExpectedCompilationOutput(format).absolutePath)
                    }
                    BatchPlan("${System.currentTimeMillis()}-${UUID.randomUUID()}", items, area, profile,
                        quality.ordinal, format.ordinal, transitionStyle.ordinal, indexedRefinement=profilePrefs.getBoolean("indexed",false), fastExport=profilePrefs.getBoolean("fastExport",false),hybridExport=profilePrefs.getBoolean("hybridExport",false)).also(batchQueue::remember)
                }
                dismissCompilationWorkObserver()
                observeBatch(plan)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showBatchError(e) }
        }
    }

    private fun clearBatchFocus() {
        batchInfo?.removeObservers(this)
        batchInfo = null
        activeBatch = null
        batchQueue.leaveResults()
        binding.batchResultsButton.visibility = View.GONE
    }

    private fun showBatchError(e: Exception) {
        activeBatch = null
        isBusy = false
        compilationStartInFlight = false
        setUiBusy(false)
        emitCompilationProgress("Could not queue batch: ${e.message}", 0, "Queue error")
    }

    private fun observeBatch(plan: BatchPlan) {
        activeBatch = plan
        isBusy = true
        selectedBatchUris = plan.items.map { Uri.parse(it.uri) }
        selectedVideoUri = selectedBatchUris.first()
        binding.selectedVideo.text = "${plan.items.size} videos selected"
        binding.processButton.text = "Build ${plan.items.size} compilations"
        binding.batchResultsButton.visibility = View.VISIBLE
        setUiBusy(true)
        emitCompilationProgress("Opening batch queue", 0, "Queued")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { batchQueue.ensureEnqueued(plan) }
                compilationStartInFlight = false
                batchInfo?.removeObservers(this@MainActivity)
                batchInfo = workManager.getWorkInfosForUniqueWorkLiveData(plan.workName).also { live ->
                    live.observe(this@MainActivity) { infos ->
                        val byId = infos.associateBy { it.id }
                        val batchWorker = byId[plan.workerId]
                        val states = plan.items.map { item ->
                            if (infos.isEmpty() && batchQueue.result(item.id) == null) {
                                batchQueue.finish(item.id,BatchResult(BatchOutcome.FAILED,"Android no longer has this job"))
                            }
                            if (plan.continuous) batchQueue.continuousProgress(item,batchWorker)
                            else batchQueue.progress(item,byId[item.id])
                        }
                        val pending = states.indexOfFirst { it.result == null }
                        if (pending == -1) {
                            val ready = states.count { it.result?.outcome == BatchOutcome.SAVED }
                            val empty = states.count { it.result?.outcome == BatchOutcome.NO_MATCHES }
                            val failed = states.count { it.result?.outcome == BatchOutcome.FAILED }
                            val cancelled = states.count { it.result?.outcome == BatchOutcome.CANCELLED }
                            val summary = listOf(ready to "ready", empty to "no matches", failed to "failed", cancelled to "cancelled")
                                .filter { it.first > 0 }.joinToString(" · ") { "${it.first} ${it.second}" }
                            emitCompilationProgress(summary, 100, "Batch complete")
                            activeBatch = null
                            isBusy = false
                            setUiBusy(false)
                            refreshCompletionControls()
                            offerCompletionDeletion()
                        } else {
                            val item = plan.items[pending]
                            val info = if (plan.continuous) batchWorker?.takeIf { it.progress.getString(BatchQueue.KEY_ACTIVE_ITEM) == item.id.toString() } else byId[item.id]
                            val phase = info?.progress?.getString(CompilationWorker.KEY_PROGRESS_PHASE) ?: "Queued"
                            val live = decodeLiveBatchItems(batchWorker?.progress?.getString(BatchQueue.KEY_ACTIVE_ITEMS))
                                .filter { row -> plan.items.any { it.id == row.id && batchQueue.result(it.id) == null } }
                            val label = if (live.isNotEmpty()) {
                                "${states.count { it.result != null }}/${states.size} finished · ${live.size} active"
                            } else "Video ${pending + 1} of ${states.size} · $phase"
                            val detail = if (live.isNotEmpty()) live.joinToString(" · ") { row ->
                                val name = plan.items.first { it.id == row.id }.name
                                "$name: ${row.phase} ${row.percent}%"
                            } else item.name
                            emitCompilationProgress("$label · $detail", batchPercent(states), label)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showBatchError(e) }
        }
    }

    private fun showBatchHistory() {
        val batches = batchQueue.history()
        if (batches.isEmpty()) {
            Toast.makeText(this,"No batch results yet",Toast.LENGTH_SHORT).show()
            return
        }
        if (batches.size == 1) return showBatchResults(batches.first())
        val labels = batches.map {
            val date = DateFormat.format("MMM d, HH:mm", it.id.substringBefore('-').toLong())
            "$date · ${it.items.size} videos"
        }
        AlertDialog.Builder(this).setTitle("Batch results").setItems(labels.toTypedArray()) { _,i ->
            showBatchResults(batches[i])
        }.setNegativeButton("Close", null).show()
    }

    private fun showBatchResults(plan: BatchPlan) {
        val labels = plan.items.map { item ->
            val result = batchQueue.result(item.id)
            val status = when (result?.outcome) {
                BatchOutcome.SAVED -> "Ready"
                BatchOutcome.NO_MATCHES -> if (result.checkScanArea) "Check scan area" else "No matches"
                BatchOutcome.FAILED -> "Failed"
                BatchOutcome.CANCELLED -> "Cancelled"
                null -> "In queue"
            }
            "$status · ${item.name}${if (result?.outcome == BatchOutcome.SAVED) " · ${result.detail}" else ""}"
        }
        val dialog = AlertDialog.Builder(this).setTitle("Batch results").setItems(labels.toTypedArray()) { _, index ->
            val item = plan.items[index]
            val result = batchQueue.result(item.id)
            val file = File(item.path)
            if (result?.outcome != BatchOutcome.SAVED || !file.isFile) {
                val detail = if (result?.outcome == BatchOutcome.SAVED) "Output is no longer available" else result?.detail ?: "Waiting for this video"
                Toast.makeText(this,detail,Toast.LENGTH_LONG).show()
                return@setItems
            }
            val format = exportFormatFromOrdinal(plan.format)
            AlertDialog.Builder(this).setTitle(item.name).setItems(arrayOf("Open compilation","Save to Movies")) { _, action ->
                if (action == 0) {
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(compilationContentUri(file),format.mimeType)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    runCatching { startActivity(intent) }.onFailure { emitTransientStatus("No video player available") }
                } else lifecycleScope.launch {
                    try {
                        saveToPhoneStorage(file, format)
                        emitTransientStatus("Saved ${item.name} compilation")
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { emitTransientStatus("Could not save: ${e.message}") }
                }
            }.show()
        }.setNegativeButton("Close",null)
        val retryItems = plan.items.filter {
            val outcome = batchQueue.result(it.id)?.outcome
            outcome == BatchOutcome.FAILED || outcome == BatchOutcome.CANCELLED
        }
        if (retryItems.isNotEmpty() && plan.items.all { batchQueue.result(it.id) != null } && !isBusy && activeBatch == null) {
            dialog.setNeutralButton("Retry sequentially (${retryItems.size})") { _, _ ->
                retryBatch(plan,retryItems)
            }
        }
        dialog.show()
    }

    private fun retryBatch(previous: BatchPlan, items: List<BatchItem>) {
        if (isBusy || activeBatch != null) return
        isBusy = true
        setUiBusy(true)
        lifecycleScope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    previous.copy(
                        id = "${System.currentTimeMillis()}-${UUID.randomUUID()}",
                        items = items.map { item -> item.copy(id = UUID.randomUUID(),
                            path = createExpectedCompilationOutput(exportFormatFromOrdinal(previous.format)).absolutePath) },
                        continuous = true,
                        parallelism = 1
                    ).also(batchQueue::remember)
                }
                dismissCompilationWorkObserver()
                observeBatch(plan)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showBatchError(e) }
        }
    }

    private fun updateExportModeSummary() {
        binding.exportModeSummary.text = when {
            binding.hybridExportSwitch.isChecked -> "Hybrid trim can switch to standard encoding for incompatible cuts."
            binding.fastExportSwitch.isChecked -> "Fast Export keeps exact cuts. It copies compatible video and re-encodes when needed."
            else -> "Standard export selected."
        }
    }
    private data class SelectedTimingMedia(
        val durationMs: Long,
        val resolution: Int,
        val frameRate: Int,
        val videoCodec: String,
        val audioCodec: String,
    )

    private fun readSelectedTimingMedia(uri: Uri): SelectedTimingMedia? = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(applicationContext, uri, null)
            val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
            fun isType(format: MediaFormat, type: String) =
                format.getString(MediaFormat.KEY_MIME)?.startsWith(type) == true
            val video = formats.singleOrNull { isType(it, "video/") } ?: return null
            val audio = formats.filter { isType(it, "audio/") }
            if (audio.size > 1) return null
            val duration = video.getLong(MediaFormat.KEY_DURATION) / 1_000
            if (duration <= 0) return null
            val width = video.getInteger(MediaFormat.KEY_WIDTH).toLong()
            val height = video.getInteger(MediaFormat.KEY_HEIGHT).toLong()
            val fps = runCatching { video.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrElse {
                video.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
            }
            SelectedTimingMedia(duration,
                PerformanceHistoryBuckets.resolution(width, height) ?: return null,
                PerformanceHistoryBuckets.frameRate(fps) ?: return null,
                LocalPerformanceHistory.videoCodec(video.getString(MediaFormat.KEY_MIME)) ?: return null,
                LocalPerformanceHistory.audioCodec(audio.singleOrNull()?.getString(MediaFormat.KEY_MIME) ?: "none") ?: return null)
        } finally { extractor.release() }
    }.getOrNull()

    private var timingRefreshToken = 0
    private var timingRefreshJob: kotlinx.coroutines.Job? = null

    private fun refreshPersonalTimings(showReport: Boolean = false) {
        if (!::scanSpeedSpinner.isInitialized || !::qualitySpinner.isInitialized || scanSpeedSpinner.adapter == null) return
        timingRefreshJob?.cancel()
        val token = ++timingRefreshToken
        val source = selectedVideoUri
        val isBatch = selectedBatchUris.size > 1
        val current = currentJobSettings()
        val flags = Triple(profilePrefs.getBoolean("indexed", false), binding.fastExportSwitch.isChecked,
            binding.hybridExportSwitch.isChecked)
        val roi = PerformanceHistoryBuckets.roiKey(scanArea)
        timingRefreshJob = lifecycleScope.launch {
            val (historySnapshot, media) = withContext(Dispatchers.IO) {
                LocalPerformanceHistory(applicationContext).readSnapshot() to
                    source?.let(::readSelectedTimingMedia)
            }
            if (token != timingRefreshToken || source != selectedVideoUri || isBatch != (selectedBatchUris.size > 1)) {
                return@launch
            }
            val history = historySnapshot.entries
            val eligible = history.asSequence().filter {
                isEligibleLocalTiming(it, if (source == null) null else isBatch)
            }.filter { entry ->
                if (source == null) return@filter true
                val input = media ?: return@filter false
                val w = entry.workload
                comparableDuration(input.durationMs, w.inputDurationMs) &&
                    w.resolutionBucket == input.resolution && w.frameRateBucket == input.frameRate &&
                    w.videoCodec == input.videoCodec && w.audioCodec == input.audioCodec &&
                    w.quality == ExportQuality.entries.getOrNull(current.qualityOrdinal)?.name &&
                    w.format == ExportFormat.entries.getOrNull(current.formatOrdinal)?.name &&
                    w.transitionStyle == TransitionStyle.entries.getOrNull(current.transitionStyleOrdinal)?.name &&
                    Triple(w.indexed, w.fast, w.hybrid) == flags && w.roiKey == roi
            }.toList()
            val context = eligible.maxByOrNull { it.completedAtMs }
            applyScanHistory(history, context, source != null, historySnapshot.attemptedProfileIds)
            if (showReport) {
                val scanId = selectedCheckpointProfile().scannerProfileId
                val reportContext = eligible.filter { it.profileId == scanId }.maxByOrNull { it.completedAtMs }
                showPersonalTimings(history, reportContext, source != null, scanId)
            }
        }
    }

    private fun applyScanHistory(
        history: List<PerformanceHistoryEntry>,
        context: PerformanceHistoryEntry? = null,
        selectedInput: Boolean = false,
        attemptedProfiles: Set<String> = emptySet(),
    ) {
        val selectedId = profilePrefs.getString("profile", "FAST_REUSE")
        val matched = history.filter { row -> context != null && row.hasComparableTiming() &&
            comparableTimingWorkloads(row.workload, context.workload) && comparableTimingRuns(row, context) }
        val times = localTimingOrder(matched, { it.totalMs }, { it.profileId })
        val used = attemptedProfiles + history.map { it.profileId }
        val sampleCounts = matched.groupingBy { it.profileId }.eachCount()
        val experimental = profilePrefs.getBoolean("showExperimentalProfiles", false)
        checkpointProfiles = orderSelectorOptions(visibleScanProfiles(selectedId, experimental), times) {
            it.scannerProfileId.orEmpty()
        }
        val listener = scanSpeedSpinner.onItemSelectedListener
        scanSpeedSpinner.onItemSelectedListener = null
        scanSpeedSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            checkpointProfiles.map { localTimingLabel(it.scannerProfileId.orEmpty(), it.label, used, times, sampleCounts) })
        val position = selectorPosition(checkpointProfiles, selectedId, "FAST_REUSE") { it.scannerProfileId.orEmpty() }
        scanSpeedSpinner.setSelection(position, false)
        scanSpeedSpinner.onItemSelectedListener = listener
        binding.turboRiskHint.visibility =
            if (checkpointProfiles.getOrNull(position)?.scannerProfileId in setOf("FAST_TURBO_45", "HYPER_15", "HYPER_10"))
                View.VISIBLE else View.GONE
        binding.personalTimingHint.text = if (context == null) "Personal order: No comparable completed runs"
            else if (selectedInput && context.batch) "Personal order: similar first batch video; per-item scan + export"
            else if (selectedInput) "Personal order: similar selected video; scan + export"
            else "Personal order: last comparable job (${inputDurationLabel(context.workload.inputDurationBucket)} input; scan + export)"
        binding.labReferenceHint.text = if (experimental) {
            formatLabReference(ordinaryScanLabReference) { id ->
                compilationScanProfiles().firstOrNull { it.scannerProfileId == id }?.label ?: id
            }
        } else "Adaptive can reuse verified cuts for unchanged videos. Choose Rescan for a fresh check."
    }

    private fun inputDurationLabel(bucket: Int?) = when (bucket) {
        0 -> "under 5 min"
        1 -> "5–20 min"
        2 -> "20–45 min"
        3 -> "45–75 min"
        4 -> "75 min or longer"
        else -> "unknown duration"
    }

    private fun showPersonalTimings(
        history: List<PerformanceHistoryEntry>,
        context: PerformanceHistoryEntry?,
        selectedInput: Boolean,
        scanId: String?,
    ) {
        val message = if (context == null) {
            "No comparable completed runs for ${scanId ?: "the selected scan profile"} on this device."
        } else {
            val eligible = history.filter {
                it.hasComparableTiming() && it.profileId == context.profileId &&
                    comparableTimingRuns(it, context)
            }
            fun mode(e: PerformanceHistoryEntry) = when {
                e.workload.hybrid -> "Hybrid"
                e.workload.fast -> "Fast copy requested"
                else -> "Standard"
            }
            fun section(
                title: String,
                choices: Map<String, String>,
                key: (PerformanceHistoryEntry) -> String,
                metric: (PerformanceHistoryEntry) -> Long,
                normalizeFactor: (PerformanceWorkload) -> PerformanceWorkload,
                aliases: Map<String, String> = emptyMap(),
            ): String {
                val rows = eligible.filter {
                    key(it) !in aliases && comparableTimingWorkloads(normalizeFactor(it.workload), context.workload)
                }
                val times = localTimingOrder(rows, metric, key)
                val used = history.map(key).toSet()
                val counts = rows.groupingBy(key).eachCount()
                return title + "\n" + orderSelectorOptions(choices.keys.toList(), times) { it }
                    .joinToString("\n") { id ->
                        val label = choices.getValue(id)
                        aliases[id]?.let { "$label · $it" } ?: localTimingLabel(id, label, used, times, counts)
                    }
            }
            val modes = listOf("Standard", "Fast copy requested", "Hybrid").associateWith { it }
            val sameExportMode = { w: PerformanceWorkload ->
                w.copy(fast = context.workload.fast, hybrid = context.workload.hybrid)
            }
            val export: (PerformanceHistoryEntry) -> Long = { it.exportMs }
            val total: (PerformanceHistoryEntry) -> Long = { it.totalMs }
            val quality = ExportQuality.entries.associate { it.name to it.name }
            val formats = ExportFormat.entries.associate { it.name to it.label }
            val transitions = TransitionStyle.entries.associate { it.name to it.label }
            val body = listOf(
                section("Compile (scan + export)", modes, ::mode, total, sameExportMode),
                section("Export only", modes, ::mode, export, sameExportMode),
                section("Export quality requested", quality, { it.workload.quality.orEmpty() }, export,
                    { it.copy(quality = context.workload.quality) }),
                section("Export format requested", formats, { it.workload.format.orEmpty() }, export,
                    { it.copy(format = context.workload.format) }, aliases = mapOf("Webm" to "Uses MP4; no separate rank")),
                section("Transitions requested (compile)", transitions, { it.workload.transitionStyle.orEmpty() }, total,
                    { it.copy(transitionStyle = context.workload.transitionStyle) }),
            )
            (if (selectedInput && context.batch) "Similar first batch video (per-item): " else if (selectedInput) "Similar selected video: " else if (context.batch) "Last comparable batch item: " else "Last comparable job: ") +
                "${inputDurationLabel(context.workload.inputDurationBucket)} input, " +
                "${context.profileId}. One setting changes per group. Requested modes may fall back.\n\n" +
                body.joinToString("\n\n")
        }
        AlertDialog.Builder(this).setTitle("Personal compilation timings")
            .setMessage(message + "\n\n" + ordinaryExportLabNote()).setPositiveButton("Close", null).show()
    }

    private fun selectedCheckpointProfile(): ScanProfile {
        val fallback = selectorPosition(checkpointProfiles, null, "FAST_REUSE") { it.scannerProfileId.orEmpty() }
        return checkpointProfiles.getOrElse(scanSpeedSpinner.selectedItemPosition) { checkpointProfiles[fallback] }
    }

    private fun observeCompilationWork(workId: UUID) {
        dismissCompilationWorkObserver()
        activeWorkObserver = Observer { workInfo ->
            if (workInfo == null) {
                compilationJobStore.load()?.takeIf { it.workId == workId.toString() && it.state.isActive }?.let {
                    handleMissingWorkInfo(it)
                }
                return@Observer
            }
            handleCompilationWorkInfo(workInfo)
        }
        activeWorkInfoLiveData = workManager.getWorkInfoByIdLiveData(workId)
        activeWorkInfoLiveData?.observe(this, activeWorkObserver!!)
    }

    private fun attachToCompilationWork(workInfo: WorkInfo, savedRecord: CompilationJobRecord?) {
        val existing = savedRecord?.takeIf { it.workId == workInfo.id.toString() }
        val now = System.currentTimeMillis()
        val recovered = existing ?: CompilationJobRecord(
            workId = workInfo.id.toString(),
            uniqueWorkName = compilationWorkName,
            sourceUri = savedRecord?.sourceUri.orEmpty(),
            expectedOutputPath = savedRecord?.expectedOutputPath.orEmpty(),
            state = if (isActiveWorkManagerState(workInfo.state)) CompilationPipelineState.QUEUED else CompilationPipelineState.IDLE,
            stage = "work recovery",
            progressPercent = savedRecord?.progressPercent ?: 0,
            progressMessage = "Recovered WorkManager job ${workInfo.id}",
            createdAtMs = savedRecord?.createdAtMs?.takeIf { it > 0L } ?: now,
            updatedAtMs = now,
            settings = savedRecord?.settings ?: CompilationJobSettings(),
            errorStage = if (savedRecord == null) "metadata recovery" else "",
            errorMessage = if (savedRecord == null) "Persisted job metadata was missing; attached by unique work name" else ""
        )
        compilationJobStore.save(recovered)
        currentPipelineState = recovered.state
        compilationWorkId = workInfo.id
        latestWorkManagerState = workInfo.state
        clearProgressNotification()
        observeCompilationWork(workInfo.id)
        handleCompilationWorkInfo(workInfo)
    }

    private fun handleCompilationWorkInfo(workInfo: WorkInfo) {
        latestWorkManagerState = workInfo.state
        when (workInfo.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED -> {
                val data = workInfo.progress
                val phase = data.getString(CompilationWorker.KEY_PROGRESS_PHASE)
                    ?: if (workInfo.state == WorkInfo.State.BLOCKED) "queued" else "preparing"
                val percent = data.getInt(
                    CompilationWorker.KEY_PROGRESS_PERCENT,
                    compilationJobStore.load()?.progressPercent ?: 0
                )
                val message = data.getString(CompilationWorker.KEY_PROGRESS_MESSAGE)
                    ?: if (workInfo.state == WorkInfo.State.BLOCKED) {
                        "Compilation is waiting for WorkManager prerequisites"
                    } else {
                        "Compilation $phase"
                    }
                val explicitState = data.getString(CompilationJobContract.KEY_PIPELINE_STATE)?.let { raw ->
                    runCatching { CompilationPipelineState.valueOf(raw) }.getOrNull()
                }
                val nextState = explicitState ?: pipelineStateForProgressPhase(phase, currentPipelineState.takeIf { it.isActive }
                    ?: CompilationPipelineState.PREPARING)
                currentPipelineState = nextState
                compilationJobStore.updateState(workInfo.id.toString(), nextState, phase, message, percent)
                emitCompilationProgress("$phase: $message", percent)
                isBusy = true
                setUiBusy(true)
            }
            WorkInfo.State.SUCCEEDED -> handleSucceededCompilation(workInfo)
            WorkInfo.State.FAILED -> handleFailedCompilation(workInfo)
            WorkInfo.State.CANCELLED -> handleCancelledCompilation(workInfo)
        }
    }

    private fun handleSucceededCompilation(workInfo: WorkInfo) {
        if (terminalHandlingWorkId == workInfo.id) return
        terminalHandlingWorkId = workInfo.id
        dismissCompilationWorkObserver()
        lifecycleScope.launch {
            val saved = compilationJobStore.load()
            val reportedTerminalState = workInfo.outputData
                .getString(CompilationJobContract.KEY_PIPELINE_STATE)
                ?.let { raw -> runCatching { CompilationPipelineState.valueOf(raw) }.getOrNull() }
            val previewClassification = workInfo.outputData
                .getString(CompilationJobContract.KEY_PREVIEW_CLASSIFICATION)
                ?.let { raw -> runCatching { CompilationPreviewClassification.valueOf(raw) }.getOrNull() }
                ?: saved?.previewClassification
                ?: CompilationPreviewClassification.NONE
            val terminalState = if (
                reportedTerminalState == CompilationPipelineState.PROVISIONAL_SUCCEEDED ||
                previewClassification == CompilationPreviewClassification.PROVISIONAL
            ) {
                CompilationPipelineState.PROVISIONAL_SUCCEEDED
            } else {
                CompilationPipelineState.SUCCEEDED
            }
            val completionMessage = if (terminalState == CompilationPipelineState.PROVISIONAL_SUCCEEDED) {
                "Provisional preview ready"
            } else {
                "Compilation complete"
            }
            val outputPath = workInfo.outputData.getString(CompilationWorker.KEY_OUTPUT_PATH)
                .orEmpty().ifBlank { saved?.expectedOutputPath.orEmpty() }
            val outputUri = workInfo.outputData.getString(CompilationJobContract.KEY_OUTPUT_URI)
                .orEmpty().ifBlank { saved?.outputUri.orEmpty() }
            val outputFormat = exportFormatFromOrdinal(
                workInfo.outputData.getInt(
                    CompilationWorker.KEY_FORMAT_ORDINAL,
                    saved?.settings?.formatOrdinal ?: ExportFormat.Mp4.ordinal
                )
            )
            val verified = withContext(Dispatchers.IO) { verifyCompilationOutput(outputPath, outputUri) }
            if (verified == null) {
                val message = "Worker reported success but the output is missing or not a readable video"
                compilationJobStore.update(workInfo.id.toString()) { record ->
                    record.copy(
                        state = CompilationPipelineState.FAILED,
                        stage = "output verification",
                        progressPercent = 100,
                        progressMessage = message,
                        completedAtMs = System.currentTimeMillis(),
                        errorStage = "output verification",
                        errorType = "InvalidOutput",
                        errorMessage = message,
                        previewAvailable = false
                    )
                }
                currentPipelineState = CompilationPipelineState.FAILED
                emitCompilationProgress("Compilation failed during output verification: $message", 100)
                finalizeCompilationWork(workInfo.id, clearBusy = true)
                return@launch
            }

            val completed = compilationJobStore.update(workInfo.id.toString()) { record ->
                record.copy(
                    state = terminalState,
                    stage = if (terminalState == CompilationPipelineState.PROVISIONAL_SUCCEEDED) {
                        "provisional succeeded"
                    } else {
                        "succeeded"
                    },
                    progressPercent = 100,
                    progressMessage = completionMessage,
                    completedAtMs = System.currentTimeMillis(),
                    outputUri = verified.uri.toString(),
                    outputPath = verified.file.absolutePath,
                    outputSizeBytes = verified.sizeBytes,
                    outputDurationMs = verified.durationMs,
                    previewAvailable = true,
                    previewClassification = previewClassification.takeIf {
                        it != CompilationPreviewClassification.NONE
                    } ?: CompilationPreviewClassification.CONFIRMED,
                    lastSuccessfulStage = "preview",
                    errorStage = "",
                    errorType = "",
                    errorMessage = ""
                )
            }
            currentPipelineState = terminalState
            showPendingCompilationPreview(verified.file, outputFormat, verified.uri)
            emitCompilationProgress(
                "$completionMessage: ${formatBytes(verified.sizeBytes)}, ${formatDurationMs(verified.durationMs)} · ${workInfo.outputData.getString(CompletionAutomation.KEY_COMPLETION_STATUS) ?: "Original kept"}",
                100
            )
            AppLog.i(this@MainActivity, logTag, "Restored output URI=${completed?.outputUri} size=${verified.sizeBytes} durationMs=${verified.durationMs}")
            finalizeCompilationWork(workInfo.id, clearBusy = true)
            refreshCompletionControls()
            if (terminalState == CompilationPipelineState.SUCCEEDED) offerCompletionDeletion()
        }
    }

    private fun deleteSourceVideo(workId: String, sourceUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val deleted = contentResolver.delete(sourceUri, null, null)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        if (deleted > 0) "Original source deleted" else "Original source was not found",
                        Toast.LENGTH_LONG
                    ).show()
                    AppLog.i(this@MainActivity, logTag, "source deletion result=$deleted workId=$workId uri=$sourceUri")
                }
            } catch (security: android.app.RecoverableSecurityException) {
                withContext(Dispatchers.Main) {
                    runCatching {
                        startIntentSenderForResult(
                            security.userAction.actionIntent.intentSender,
                            7401,
                            null,
                            0,
                            0,
                            0,
                            null
                        )
                    }.onFailure {
                        Toast.makeText(this@MainActivity, "Android could not authorize source deletion", Toast.LENGTH_LONG).show()
                        AppLog.w(this@MainActivity, logTag, "source deletion authorization failed workId=$workId", it)
                    }
                }
            } catch (security: SecurityException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Source deletion was not authorized", Toast.LENGTH_LONG).show()
                    AppLog.w(this@MainActivity, logTag, "source deletion denied workId=$workId uri=$sourceUri", security)
                }
            }
        }
    }

    private fun handleFailedCompilation(workInfo: WorkInfo) {
        val noResults = workInfo.outputData.getBoolean(CompilationWorker.KEY_NO_TRANSITIONS_DETECTED, false)
        val stage = workInfo.outputData.getString(CompilationJobContract.KEY_ERROR_STAGE) ?: "worker"
        val errorType = workInfo.outputData.getString(CompilationJobContract.KEY_ERROR_TYPE) ?: "CompilationFailure"
        val reason = workInfo.outputData.getString(CompilationWorker.KEY_ERROR_MESSAGE)
            ?: if (noResults) "No transitions detected before scan budget expired" else "Compilation failed"
        val terminalState = if (noResults) CompilationPipelineState.NO_RESULTS else CompilationPipelineState.FAILED
        currentPipelineState = terminalState
        compilationJobStore.update(workInfo.id.toString()) { record ->
            record.copy(
                state = terminalState,
                stage = stage,
                progressPercent = 100,
                progressMessage = reason,
                completedAtMs = System.currentTimeMillis(),
                errorStage = stage,
                errorType = errorType,
                errorMessage = reason,
                previewAvailable = false
            )
        }
        emitCompilationProgress(
            if (noResults) "No results: $reason" else "Compilation failed at $stage: $reason",
            100
        )
        finalizeCompilationWork(workInfo.id, clearBusy = true)
    }

    private fun handleCancelledCompilation(workInfo: WorkInfo) {
        val expected = compilationJobStore.load()?.expectedOutputPath.orEmpty()
        if (expected.isNotBlank()) {
            val partial = File(expected)
            if (partial.exists()) {
                runCatching { check(partial.delete()) { "Unable to delete partial output ${partial.absolutePath}" } }
                    .onFailure { AppLog.w(this, logTag, "Cancelled-output cleanup failed", it) }
            }
        }
        AppLog.i(
            this,
            logTag,
            "work UUID=${workInfo.id} unique work name=$compilationWorkName enqueue policy=KEEP " +
                "previous job state=${compilationJobStore.load()?.state ?: "unknown"} new job state=CANCELLED cancellation reason=user/notification"
        )
        currentPipelineState = CompilationPipelineState.CANCELLED
        compilationJobStore.update(workInfo.id.toString()) { record ->
            record.copy(
                state = CompilationPipelineState.CANCELLED,
                stage = "cancelled",
                progressPercent = record.progressPercent,
                progressMessage = "Compilation cancelled",
                completedAtMs = System.currentTimeMillis(),
                errorStage = "",
                errorType = "",
                errorMessage = "",
                previewAvailable = false
            )
        }
        emitCompilationProgress("Compilation cancelled", compilationJobStore.load()?.progressPercent ?: 0)
        finalizeCompilationWork(workInfo.id, clearBusy = true)
    }

    private fun finalizeCompilationWork(workId: UUID, clearBusy: Boolean) {
        dismissCompilationWorkObserver()
        if (clearBusy) {
            isBusy = false
            setUiBusy(false)
            clearProgressNotification()
        }
        if (compilationWorkId == workId) {
            compilationWorkId = null
        }
        terminalHandlingWorkId = null
    }

    private fun dismissCompilationWorkObserver() {
        activeWorkObserver?.let { observer ->
            activeWorkInfoLiveData?.removeObserver(observer)
        }
        activeWorkInfoLiveData = null
        activeWorkObserver = null
    }

    private fun restoreActiveCompilationWork() {
        if (compilationRestoreInFlight) return
        compilationRestoreInFlight = true
        val revision = selectionRevision
        lifecycleScope.launch {
            try {
                val saved = compilationJobStore.load() ?: compilationJobStore.loadLastSuccess()
                val parsed = saved?.workId?.takeIf { it.isNotBlank() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                val status = withContext(Dispatchers.IO) {
                    val byId = parsed?.let { workManager.getWorkInfoById(it).get() }
                    byId ?: workManager.getWorkInfosForUniqueWork(compilationWorkName).get()
                        .firstOrNull { isActiveWorkManagerState(it.state) }
                }

                if (revision != selectionRevision || activeBatch != null) return@launch
                saved?.let { restoreSavedJobSelection(it) }
                when {
                    status != null -> attachToCompilationWork(status, saved)
                    saved == null -> {
                        currentPipelineState = CompilationPipelineState.IDLE
                        latestWorkManagerState = null
                        setUiBusy(false)
                    }
                    saved.state.isActive -> handleMissingWorkInfo(saved)
                    else -> restorePersistedTerminalOrDraft(saved)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                recordHandledWorkerFailure(this@MainActivity, logTag, "Compilation state restoration failed", failure)
                emitTransientStatus("Could not restore compilation state: ${failure.message ?: failure::class.java.simpleName}")
            } finally {
                compilationRestoreInFlight = false
            }
        }
    }

    private fun hasActiveCompilation(): Boolean {
        return isBusy || compilationStartInFlight || activeBatch != null || isActiveWorkManagerState(latestWorkManagerState) ||
            currentPipelineState.isActive ||
            compilationJobStore.load()?.state?.isActive == true
    }

    private fun currentJobSettings(): CompilationJobSettings {
        val profile = selectedCheckpointProfile()
        return CompilationJobSettings(
            scanWindowJson = scanArea.toAreaJson(),
            scanModeOrdinal = profile.mode.ordinal,
            checkpointIntervalMs = profile.frameStepMs,
            experimentalDownscale = 0,
            qualityOrdinal = qualityOptions.getOrElse(qualitySpinner.selectedItemPosition) { ExportQuality.Low }.ordinal,
            formatOrdinal = formatOptions.getOrElse(formatSpinner.selectedItemPosition) { ExportFormat.Mp4 }.ordinal,
            transitionStyleOrdinal = transitionStyleOptions.getOrElse(transitionStyleSpinner.selectedItemPosition) { TransitionStyle.Gradual }.ordinal,
            videoRotation = 0
        )
    }

    private fun persistDraftState(state: CompilationPipelineState, message: String) {
        if (compilationJobStore.load()?.state?.isActive == true) return
        val now = System.currentTimeMillis()
        compilationJobStore.save(
            CompilationJobRecord(
                workId = "",
                uniqueWorkName = compilationWorkName,
                sourceUri = selectedVideoUri?.toString().orEmpty(),
                expectedOutputPath = "",
                state = state,
                stage = state.name.lowercase(),
                progressPercent = 0,
                progressMessage = message,
                createdAtMs = now,
                updatedAtMs = now,
                settings = currentJobSettings()
            )
        )
        currentPipelineState = state
        latestWorkManagerState = null
    }

    private fun createExpectedCompilationOutput(format: ExportFormat): File {
        val directory = File(filesDir, "compilations").apply {
            if (!exists() && !mkdirs()) throw IllegalStateException("Could not create compilation output directory")
        }
        val safeFormat = if (format == ExportFormat.Webm) ExportFormat.Mp4 else format
        return File(directory, "compilation-${System.currentTimeMillis()}-${UUID.randomUUID()}.${safeFormat.extension}")
    }

    private fun compilationContentUri(file: File): Uri = FileProvider.getUriForFile(
        this,
        "$packageName.updateprovider",
        file
    )

    private data class ActivityVerifiedOutput(
        val file: File,
        val uri: Uri,
        val sizeBytes: Long,
        val durationMs: Long
    )

    private fun verifyCompilationOutput(outputPath: String, outputUri: String): ActivityVerifiedOutput? {
        val file = outputPath.takeIf { it.isNotBlank() }?.let(::File)
            ?: outputUri.takeIf { it.startsWith("file:") }?.let { File(Uri.parse(it).path.orEmpty()) }
            ?: return null
        if (!file.exists() || !file.isFile || !file.canRead() || file.length() <= 0L) return null
        val uri = runCatching {
            outputUri.takeIf { it.isNotBlank() }?.let(Uri::parse)?.takeIf { candidate ->
                candidate.scheme == ContentResolver.SCHEME_CONTENT && runCatching {
                    contentResolver.openInputStream(candidate).use { input -> input != null && input.read() >= 0 }
                }.getOrDefault(false)
            } ?: compilationContentUri(file)
        }.getOrNull() ?: return null
        val canOpen = runCatching {
            contentResolver.openInputStream(uri).use { input -> input != null && input.read() >= 0 }
        }.getOrDefault(false)
        if (!canOpen) return null

        val retriever = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        val durationMs = try {
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            extractor.setDataSource(file.absolutePath)
            val hasVideo = (0 until extractor.trackCount).any { trackIndex ->
                extractor.getTrackFormat(trackIndex).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            if (!hasVideo) return null
            duration
        } catch (failure: Exception) {
            recordHandledWorkerFailure(this, logTag, "Saved compilation output verification failed", failure)
            return null
        } finally {
            runCatching { retriever.release() }
                .onFailure { AppLog.w(this, logTag, "Output retriever cleanup failed", it) }
            runCatching { extractor.release() }
                .onFailure { AppLog.w(this, logTag, "Output extractor cleanup failed", it) }
        }
        if (durationMs <= 0L) return null
        return ActivityVerifiedOutput(file, uri, file.length(), durationMs)
    }

    private fun restoreSavedJobSelection(record: CompilationJobRecord) {
        val settings = record.settings
        if (record.sourceUri.isNotBlank()) {
            selectedVideoUri = runCatching { Uri.parse(record.sourceUri) }.getOrNull()
            binding.selectedVideo.text = record.sourceUri
        }
        qualitySpinner.setSelection(selectorPosition(qualityOptions, settings.qualityOrdinal, ExportQuality.Low.ordinal) { it.ordinal }, false)
        formatSpinner.setSelection(selectorPosition(formatOptions, settings.formatOrdinal, ExportFormat.Mp4.ordinal) { it.ordinal }, false)
        transitionStyleSpinner.setSelection(selectorPosition(transitionStyleOptions, settings.transitionStyleOrdinal, TransitionStyle.Gradual.ordinal) { it.ordinal }, false)
        if (selectedBatchUris.size > 1) {
            selectedVideoUri = selectedBatchUris.first()
            binding.selectedVideo.text = "${selectedBatchUris.size} videos selected"
            binding.processButton.text = "Build ${selectedBatchUris.size} compilations"
        } else {
            selectedVideoUri?.let { binding.selectedVideo.text = sourceDisplayName(this,it) }
        }
    }

    private fun restorePersistedTerminalOrDraft(record: CompilationJobRecord) {
        currentPipelineState = record.state
        latestWorkManagerState = null
        when (record.state) {
            CompilationPipelineState.SUCCEEDED,
            CompilationPipelineState.PROVISIONAL_SUCCEEDED -> restoreSuccessfulRecord(record)
            CompilationPipelineState.FAILED -> {
                emitCompilationProgress(
                    "Compilation failed at ${record.errorStage.ifBlank { record.stage }}: ${record.errorMessage.ifBlank { record.progressMessage }}",
                    100
                )
                setUiBusy(false)
                isBusy = false
            }
            CompilationPipelineState.CANCELLED -> {
                emitCompilationProgress("Compilation cancelled", record.progressPercent)
                setUiBusy(false)
                isBusy = false
            }
            CompilationPipelineState.NO_RESULTS -> {
                emitCompilationProgress(
                    record.errorMessage.ifBlank { "No transitions detected before scan budget expired" },
                    100
                )
                setUiBusy(false)
                isBusy = false
            }
            else -> {
                setUiBusy(false)
                isBusy = false
                emitRoiStatus(record.progressMessage.ifBlank { "ROI setup ready" })
            }
        }
    }

    private fun restoreSuccessfulRecord(record: CompilationJobRecord) {
        lifecycleScope.launch {
            val provisional = record.state == CompilationPipelineState.PROVISIONAL_SUCCEEDED ||
                record.previewClassification == CompilationPreviewClassification.PROVISIONAL
            val completionMessage = if (provisional) "Provisional preview ready" else "Compilation complete"
            val verified = withContext(Dispatchers.IO) {
                verifyCompilationOutput(record.outputPath.ifBlank { record.expectedOutputPath }, record.outputUri)
            }
            if (verified == null) {
                val message = "Saved compilation output is missing or unreadable"
                compilationJobStore.update(record.workId) { saved ->
                    saved.copy(
                        state = CompilationPipelineState.FAILED,
                        stage = "output restoration",
                        progressMessage = message,
                        errorStage = "output restoration",
                        errorType = "MissingOutput",
                        errorMessage = message,
                        previewAvailable = false,
                        completedAtMs = System.currentTimeMillis()
                    )
                }
                currentPipelineState = CompilationPipelineState.FAILED
                emitCompilationProgress("Compilation output unavailable: $message", 100)
                setUiBusy(false)
                return@launch
            }
            val format = exportFormatFromOrdinal(record.settings.formatOrdinal)
            showPendingCompilationPreview(verified.file, format, verified.uri)
            compilationJobStore.update(record.workId) { saved ->
                saved.copy(
                    outputPath = verified.file.absolutePath,
                    outputUri = verified.uri.toString(),
                    outputSizeBytes = verified.sizeBytes,
                    outputDurationMs = verified.durationMs,
                    previewAvailable = true,
                    previewClassification = if (provisional) {
                        CompilationPreviewClassification.PROVISIONAL
                    } else {
                        CompilationPreviewClassification.CONFIRMED
                    },
                    lastSuccessfulStage = "preview"
                )
            }
            emitCompilationProgress(
                "$completionMessage: ${formatBytes(verified.sizeBytes)}, ${formatDurationMs(verified.durationMs)}",
                100
            )
            setUiBusy(false)
            isBusy = false
        }
    }

    private fun handleMissingWorkInfo(record: CompilationJobRecord) {
        if (!record.state.isActive) return
        dismissCompilationWorkObserver()
        compilationWorkId = null
        latestWorkManagerState = null
        lifecycleScope.launch {
            val verified = withContext(Dispatchers.IO) {
                verifyCompilationOutput(record.outputPath.ifBlank { record.expectedOutputPath }, record.outputUri)
            }
            if (verified != null) {
                val recoveredState = if (
                    record.previewClassification == CompilationPreviewClassification.PROVISIONAL
                ) {
                    CompilationPipelineState.PROVISIONAL_SUCCEEDED
                } else {
                    CompilationPipelineState.SUCCEEDED
                }
                val recoveredMessage = if (recoveredState == CompilationPipelineState.PROVISIONAL_SUCCEEDED) {
                    "WorkManager history missing; verified provisional preview"
                } else {
                    "WorkManager history missing; verified completed output"
                }
                val recovered = record.copy(
                    state = recoveredState,
                    stage = "recovered output",
                    progressPercent = 100,
                    progressMessage = recoveredMessage,
                    completedAtMs = System.currentTimeMillis(),
                    outputPath = verified.file.absolutePath,
                    outputUri = verified.uri.toString(),
                    outputSizeBytes = verified.sizeBytes,
                    outputDurationMs = verified.durationMs,
                    previewAvailable = true,
                    lastSuccessfulStage = "preview"
                )
                compilationJobStore.save(recovered)
                currentPipelineState = recoveredState
                restoreSuccessfulRecord(recovered)
                return@launch
            }
            val reason = "WorkManager no longer has job ${record.workId}; persisted metadata was retained and no verified output exists"
            compilationJobStore.save(
                record.copy(
                    state = CompilationPipelineState.FAILED,
                    stage = "work lookup",
                    progressMessage = reason,
                    completedAtMs = System.currentTimeMillis(),
                    errorStage = "work lookup",
                    errorType = "MissingWorkInfo",
                    errorMessage = reason,
                    previewAvailable = false,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            currentPipelineState = CompilationPipelineState.FAILED
            emitCompilationProgress("Compilation state unavailable: $reason", 100)
            setUiBusy(false)
            isBusy = false
        }
    }

    private fun exportFormatFromOrdinal(ordinal: Int): ExportFormat = when (ordinal) {
        ExportFormat.Webm.ordinal -> ExportFormat.Webm
        ExportFormat.Mov.ordinal -> ExportFormat.Mov
        else -> ExportFormat.Mp4
    }

    private val compilationPreviewProgressUpdater = object : Runnable {
        override fun run() {
            if (compilationPreview.isPlaying && compilationPreviewSeekBar.isEnabled && !isCompilationPreviewScrubbing) {
                val current = compilationPreview.currentPosition
                if (current >= 0 && current <= compilationPreviewSeekBar.max) {
                    selectedCompilationPreviewMs = current
                    if (!compilationPreviewSeekBar.isPressed) {
                        compilationPreviewSeekBar.progress = current
                    }
                }
            }
            previewHandler.postDelayed(this, 250L)
        }
    }

    private fun startCompilationPreviewProgressUpdates() {
        stopCompilationPreviewProgressUpdates()
        previewHandler.postDelayed(compilationPreviewProgressUpdater, 250L)
    }

    private fun stopCompilationPreviewProgressUpdates() {
        previewHandler.removeCallbacks(compilationPreviewProgressUpdater)
    }

    private fun showPendingCompilationPreview(
        file: File,
        format: ExportFormat,
        uri: Uri = compilationContentUri(file)
    ) {
        pendingCompilationFile = file
        pendingCompilationFormat = format
        pendingCompilationUri = uri
        binding.compilationPreviewContainer.visibility = View.VISIBLE
        compilationPreviewSeekBar.isEnabled = false
        compilationPreviewSeekBar.progress = 0
        selectedCompilationPreviewMs = 0
        playCompilationPreviewButton.text = "Play"
        playCompilationPreviewButton.isEnabled = true
        saveCompilationButton.isEnabled = true
        discardCompilationButton.isEnabled = true
        shareCompilationButton.isEnabled = true
        openCompilationButton.isEnabled = true
        compilationPreview.setVideoURI(uri)
        compilationPreview.seekTo(0)
        compilationPreview.pause()
    }

    private fun clearPendingCompilationPreview(deleteFile: Boolean) {
        stopCompilationPreviewProgressUpdates()
        runCatching { compilationPreview.stopPlayback() }
        if (deleteFile) {
            pendingCompilationFile?.delete()
        }
        pendingCompilationFile = null
        pendingCompilationFormat = null
        pendingCompilationUri = null
        selectedCompilationPreviewMs = 0
        compilationPreviewSeekBar.progress = 0
        compilationPreviewSeekBar.isEnabled = false
        playCompilationPreviewButton.text = "Play"
        shareCompilationButton.isEnabled = false
        openCompilationButton.isEnabled = false
        binding.compilationPreviewContainer.visibility = View.GONE
    }

    private fun sharePendingCompilation() {
        val uri = pendingCompilationUri
        val format = pendingCompilationFormat
        if (uri == null || format == null) {
            emitTransientStatus("No verified compilation is available to share.")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(contentResolver, "Compilation", uri)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share compilation")) }
            .onFailure {
                AppLog.w(this@MainActivity, logTag, "Could not share compilation", it)
                emitTransientStatus("No app could share the compilation.")
            }
    }

    private fun openPendingCompilation() {
        val uri = pendingCompilationUri
        val format = pendingCompilationFormat
        if (uri == null || format == null) {
            emitTransientStatus("No verified compilation is available to open.")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, format.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(contentResolver, "Compilation", uri)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                AppLog.w(this@MainActivity, logTag, "Could not open compilation", it)
                emitTransientStatus("No video app could open the compilation.")
            }
    }

    private fun savePendingCompilation() {
        val output = pendingCompilationFile
        val format = pendingCompilationFormat
        if (output == null || format == null) {
            emitTransientStatus("No compilation preview is ready to save.")
            return
        }

        lifecycleScope.launch {
            isBusy = true
            setUiBusy(true)
            try {
                var savedDestination = ""
                val saveTiming = measureTimeMillis {
                    savedDestination = saveToPhoneStorage(output, format)
                }
                AppLog.i(this@MainActivity, logTag, "Saved compilation to $savedDestination in ${saveTiming}ms")
                emitTransientStatus("Compilation saved to Movies/CompilationMaker")
                Toast.makeText(this@MainActivity, "Export saved", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                AppLog.e(this@MainActivity, logTag, "Save failed", e)
                emitTransientStatus("Save failed: ${e.message ?: "failed"}")
            } finally {
                isBusy = false
                setUiBusy(false)
            }
        }
    }

    private suspend fun saveToPhoneStorage(file: File, format: ExportFormat): String = withContext(Dispatchers.IO) {
        val filename = "compilation_${System.currentTimeMillis()}"
        val safeFormat = if (format == ExportFormat.Webm) ExportFormat.Mp4 else format
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$filename.${safeFormat.extension}")
            put(MediaStore.Video.Media.MIME_TYPE, safeFormat.mimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/CompilationMaker")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver: ContentResolver = contentResolver
        fun copyWithProgress(input: java.io.InputStream, out: java.io.OutputStream) {
            val buffer = ByteArray(1024 * 1024)
            var bytes = 0L
            var read: Int
            val sourceLength = file.length().coerceAtLeast(1L)
            var lastReportMs = 0L
            while (true) {
                read = input.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
                bytes += read
                val now = SystemClock.elapsedRealtime()
                if (now - lastReportMs >= 300L) {
                    val savedPercent = ((bytes * 100L) / sourceLength).coerceIn(0L, 100L).toInt()
                    emitTransientStatus("Saving output: ${formatBytes(bytes)} / ${formatBytes(sourceLength)} ($savedPercent%)")
                    lastReportMs = now
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
            if (uri != null) {
                try {
                    resolver.openOutputStream(uri, "w").use { out ->
                        file.inputStream().use { input ->
                            copyWithProgress(input, out ?: throw IllegalStateException("No output stream"))
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    check(resolver.update(uri, values, null, null) == 1) { "Could not publish export" }
                    runCatching { DeviceCleanupIndex(applicationContext).rememberCopy(file,uri) }.onFailure {
                        AppLog.w(this@MainActivity,logTag,"Could not index public copy",it)
                    }
                    return@withContext uri.toString()
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            }
        }

        val fallbackDir = Environment.getExternalStoragePublicDirectory("${Environment.DIRECTORY_MOVIES}/CompilationMaker")
        fallbackDir.mkdirs()
        val outFile = File(fallbackDir, "$filename.${safeFormat.extension}")
        runCatching {
            file.inputStream().use { input ->
                outFile.outputStream().use { out ->
                    copyWithProgress(input, out)
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                MediaScannerConnection.scanFile(this@MainActivity, arrayOf(outFile.absolutePath), arrayOf(safeFormat.mimeType)) { p, uri ->
                    AppLog.d(this@MainActivity, logTag, "Scanned output: $p -> $uri")
                }
            }
            return@withContext outFile.absolutePath
        }

        val privateBase = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: throw IllegalStateException("No app output directory available")
        val privateDir = File(privateBase, "CompilationMaker").apply { mkdirs() }
        val privateOut = File(privateDir, "$filename.${safeFormat.extension}")
        privateOut.outputStream().use { out ->
            file.inputStream().use { input ->
                copyWithProgress(input, out)
            }
        }
        return@withContext privateOut.absolutePath
    }

    private fun confirmStopCompilation() {
        if (compilationStartInFlight) {
            emitTransientStatus("Compilation is being queued. Stop is available once queued.")
            return
        }
        val batch = activeBatch
        val workId = compilationWorkId
        if (batch == null && workId == null) {
            emitTransientStatus("No active compilation to stop.")
            return
        }
        AlertDialog.Builder(this).setTitle("Stop compilation?")
            .setMessage("Stop the active compilation or entire batch, including queued videos. Completed outputs are kept.")
            .setPositiveButton("Stop") { _, _ ->
                // Cancel only the specific work selected when the dialog opened.
                if (batch != null && activeBatch?.id == batch.id) {
                    workManager.cancelUniqueWork(batch.workName)
                } else if (batch == null && workId != null && compilationWorkId == workId) {
                    workManager.cancelWorkById(workId)
                } else {
                    emitTransientStatus("The selected compilation is no longer active.")
                    return@setPositiveButton
                }
                binding.stopCompilationButton.isEnabled = false
                emitTransientStatus("Stopping compilation…")
            }.setNegativeButton("Continue", null).show()
    }

    private fun setUiBusy(busy: Boolean) {
        runOnUiThread {
            binding.stopCompilationButton.visibility = if(busy) View.VISIBLE else View.GONE
            binding.stopCompilationButton.isEnabled = busy
            binding.selectButton.isEnabled = !busy
            binding.processButton.isEnabled = !busy && selectedVideoUri != null
            scanSpeedSpinner.isEnabled = !busy
            transitionStyleSpinner.isEnabled = !busy
            saveCompilationButton.isEnabled = !busy && pendingCompilationFile != null
            discardCompilationButton.isEnabled = !busy && pendingCompilationFile != null
            playCompilationPreviewButton.isEnabled = !busy && pendingCompilationFile != null
            shareCompilationButton.isEnabled = !busy && pendingCompilationUri != null
            openCompilationButton.isEnabled = !busy && pendingCompilationUri != null
            binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
            progressPercentText.visibility = if (busy || lastProgressPercent > 0) View.VISIBLE else View.GONE
        }
    }

    private fun emitCompilationProgress(message: String, percent: Int, shortStage: String = message.substringBefore(':').take(42)) {
        val percentValue = percent.coerceIn(0, 100)
        val now = SystemClock.elapsedRealtime()
        if (percentValue == lastProgressPercent && message == lastProgressText && now - lastProgressUpdateMs < 250L) return
        lastProgressText = message
        lastProgressPercent = percentValue
        lastProgressUpdateMs = now
        AppLog.i(this, logTag, "Progress $percentValue%: $message")
        runOnUiThread {
            binding.statusText.text = message
            progressPercentText.text = "$percentValue%"
            binding.progressBar.progress = percentValue
            pipStage = shortStage
            binding.pipPercent.text = "$percentValue%"
            binding.pipStage.text = shortStage
            addStatusLine(message)
        }
        updateProgressNotification(message, percentValue, percentValue < 100)
    }

    private fun emitRoiStatus(message: String) {
        emitUiChannelStatus(CompilationUiChannel.ROI, message)
    }

    private fun emitUpdateStatus(message: String) {
        emitUiChannelStatus(CompilationUiChannel.UPDATE, message)
    }

    private fun emitLogStatus(message: String) {
        emitUiChannelStatus(CompilationUiChannel.LOG, message)
    }

    private fun emitTransientStatus(message: String) {
        emitUiChannelStatus(CompilationUiChannel.TRANSIENT, message)
    }

    private fun emitUiChannelStatus(channel: CompilationUiChannel, message: String) {
        check(!shouldWriteCompilationProgress(channel)) { "Compilation status must use emitCompilationProgress" }
        AppLog.i(this, logTag, "${channel.name.lowercase()}: $message")
        runOnUiThread {
            when (channel) {
                CompilationUiChannel.ROI -> addStatusLine(message)
                CompilationUiChannel.UPDATE -> { binding.updateStatusText.text = message; binding.updateStatusText.visibility = View.VISIBLE }
                CompilationUiChannel.LOG -> addStatusLine("Log: $message")
                CompilationUiChannel.TRANSIENT -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                CompilationUiChannel.COMPILATION -> Unit
            }
        }
    }

    private fun ensureProgressNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || notificationChannelReady) return
        val channel = NotificationChannel(
            progressNotificationChannelId,
            "Compilation progress",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows export progress while compilations are running"
            setShowBadge(false)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
        notificationChannelReady = true
    }

    private fun updateProgressNotification(message: String, percent: Int, ongoing: Boolean) {
        if (compilationWorkId != null) return
        if (activeBatch != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        val shouldNotify = !ongoing || percent != lastNotificationProgressPercent || now - lastNotificationUpdateMs >= 750L
        if (!shouldNotify) return
        lastNotificationProgressPercent = percent
        lastNotificationUpdateMs = now

        ensureProgressNotificationChannel()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, progressNotificationChannelId)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(
                when {
                    message.startsWith("Error:", ignoreCase = true) -> "Compilation failed"
                    ongoing -> "Compilation in progress"
                    else -> "Compilation complete"
                }
            )
            .setContentText(message.take(90))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setProgress(100, percent.coerceIn(0, 100), false)
            .build()

        try {
            NotificationManagerCompat.from(this).notify(progressNotificationId, notification)
        } catch (e: SecurityException) {
            AppLog.w(this@MainActivity, logTag, "Notification permission unavailable", e)
        }
    }

    private fun clearProgressNotification() {
        NotificationManagerCompat.from(this).cancel(progressNotificationId)
    }

    private fun formatDurationMs(totalMs: Long): String {
        val totalSec = max(0L, totalMs) / 1000
        val sec = totalSec % 60
        val min = totalSec / 60
        val ms = max(0L, totalMs) % 1000
        return String.format(Locale.US, "%02d:%02d.%03d", min, sec, ms)
    }

    private fun formatDurationUs(totalUs: Long): String {
        return formatDurationMs(totalUs / 1000L)
    }

    private fun formatBytes(totalBytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = totalBytes.toDouble()
        var idx = 0
        while (value >= 1024.0 && idx < units.lastIndex) {
            value /= 1024.0
            idx++
        }
        return if (idx == 0) {
            String.format(Locale.US, "%d%s", totalBytes, units[idx])
        } else {
            String.format(Locale.US, "%.2f%s", value, units[idx])
        }
    }

    private fun clearStatusFeed(initialMessage: String) {
        lastProgressPercent = 0
        statusFeedLines.clear()
        addStatusLine(initialMessage)
        binding.statusText.text = initialMessage
        progressPercentText.text = "0%"
        binding.progressBar.progress = 0
        binding.pipPercent.text = "0%"
    }

    private var benchmarkToSave = ""
    private val benchmarkSave = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            val content = benchmarkToSave
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) } ?: error("Cannot open destination") }
                    emitTransientStatus("Benchmark saved")
                } catch (e: Exception) { emitTransientStatus("Save failed: ${e.message}") }
            }
        }
    }
    private fun showBenchmarks() {
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                File(filesDir,"benchmarks").listFiles().orEmpty().filter { it.extension == "json" }
                    .sortedByDescending { it.lastModified() }.take(30).joinToString("\n\n") { it.readText() }
            }.ifBlank { "No benchmark runs recorded yet." }
            val view = TextView(this@MainActivity).apply { text=message;setTextIsSelectable(true);setPadding(24,16,24,16);textSize=12f }
            AlertDialog.Builder(this@MainActivity).setTitle("Benchmark logs · latest 30")
                .setView(ScrollView(this@MainActivity).apply { addView(view) })
                .setPositiveButton("Copy") { _,_ -> (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Benchmarks",message)) }
                .setNeutralButton("Save") { _,_ -> benchmarkToSave=message;benchmarkSave.launch("CompilationMaker-benchmarks.txt") }
                .setNegativeButton("Close",null).show()
        }
    }

    private fun showCrashLogDialog() {
        val savedLog = readSavedLog(this)
        val message = savedLog?.text ?: "No saved log captured yet."
        val title = savedLog?.title ?: "Saved log"
        val logView = TextView(this).apply {
            setTextIsSelectable(true)
            setText(message)
            setPadding(32, 24, 32, 24)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
        }
        val scrollView = ScrollView(this).apply {
            addView(logView)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scrollView)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("CompilationMaker log", message))
                emitLogStatus("Log copied to clipboard.")
            }
            .setNeutralButton("Clear log") { _, _ ->
                clearCrashReport(this)
                emitLogStatus("Saved log cleared.")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun addStatusLine(message: String) {
        val ts = DateFormat.format("HH:mm:ss", System.currentTimeMillis())
        statusFeedLines.addLast("[$ts] $message")
        while (statusFeedLines.size > 12) {
            statusFeedLines.removeFirst()
        }
    }

    private fun checkForUpdates(force: Boolean = false) {
        if (updateCheckInFlight) return
        val now = System.currentTimeMillis()
        if (!force && now - updatePrefs.getLong("last_update_check_ms",0L) in 0 until updateCooldownMs) return
        updateCheckInFlight = true
        lifecycleScope.launch {
            try {
                val updates = withContext(Dispatchers.IO) { fetchAvailableUpdates() }
                if (updates.isEmpty()) {
                    if (force) emitUpdateStatus("Could not check GitHub releases. Try again.")
                    return@launch
                }
                updatePrefs.edit().putLong("last_update_check_ms",now).apply()
                val latest = updates.filter { isRemoteVersionNewer(it.versionName,BuildConfig.VERSION_NAME) }
                    .maxByOrNull { updateVersionCode(it.versionName) }
                if (latest == null) {
                    if (force) emitUpdateStatus("CompilationMaker ${BuildConfig.VERSION_NAME} is up to date.")
                    return@launch
                }
                if (force) {
                    showUpdateAvailableDialog(latest)
                } else {
                    if (updatePrefs.getString("notified_version","") != latest.versionName) {
                        updatePrefs.edit().putString("notified_version",latest.versionName).apply()
                        notifyUserOfUpdate(latest)
                    }
                    emitUpdateStatus("Update ${latest.versionName} available. Open Check for updates to install.")
                }
            } finally { updateCheckInFlight = false }
        }
    }

    private fun openVersionManager() {
        if (updateCheckInFlight || updateDownloadInFlight) return
        updateCheckInFlight=true
        lifecycleScope.launch {
            try {
                val releases=withContext(Dispatchers.IO) { fetchVersionHistory() }
                showUpdateCatalogDialog(releases)
            } finally { updateCheckInFlight=false }
        }
    }

    private fun fetchVersionHistory(): List<UpdateInfo> {
        val rows=mutableListOf<UpdateInfo>()
        for(page in 1..5) {
            val separator=if(fallbackReleasesEndpoint.contains("?")) "&" else "?"
            val raw=fetchUrlText(fallbackReleasesEndpoint+separator+"per_page=100&page=$page") ?: break
            val array=runCatching { JSONArray(raw) }.getOrNull() ?: break
            for(i in 0 until array.length()) parseReleaseToUpdateInfo(array.optJSONObject(i))?.let(rows::add)
            if(array.length()<100) break
        }
        return rows.distinctBy { it.versionName }.sortedByDescending { updateVersionCode(it.versionName) }
    }

    private fun showUpdateCatalogDialog(updates: List<UpdateInfo>) {
        if(updates.isEmpty()) { emitUpdateStatus("No signed releases found.");return }
        val current=BuildConfig.VERSION_NAME
        val labels=updates.map {
            val status=when {
                isRemoteVersionNewer(it.versionName,current) -> "newer"
                isRemoteVersionNewer(current,it.versionName) -> "older"
                else -> "installed"
            }
            "${it.versionName} · $status"
        }
        AlertDialog.Builder(this).setTitle("Version manager · installed $current")
            .setItems(labels.toTypedArray()) { _,i ->
                val info=updates[i]
                val older=isRemoteVersionNewer(current,info.versionName)
                if(older) AlertDialog.Builder(this)
                    .setTitle("Download older version ${info.versionName}")
                    .setMessage("Android blocks ordinary downgrades. Save all unsaved compilations and benchmark logs first. Uninstalling the current app removes private files, settings and history. Public Movies and Downloads files remain. This downloads a signature-checked APK to Downloads; it does not uninstall anything.")
                    .setPositiveButton("Save verified APK") { _,_ -> saveRollbackApk(info) }
                    .setNegativeButton("Cancel",null).show()
                else if(isRemoteVersionNewer(info.versionName,current)) showUpdateAvailableDialog(info)
                else emitUpdateStatus("This version is already installed.")
            }.setNegativeButton("Close",null).show()
    }

    private fun saveRollbackApk(info: UpdateInfo) {
        if(hasActiveCompilation() || updateDownloadInFlight) { emitUpdateStatus("Finish active compilations first.");return }
        if(!isOfficialUpdateUrl(info.downloadUrl,info.versionName)) return
        updateDownloadInFlight=true
        lifecycleScope.launch {
            try {
                val name=withContext(Dispatchers.IO) {
                    val apk=downloadUpdateApk(info,allowOlder=true) ?: error("APK verification failed")
                    if(Build.VERSION.SDK_INT<29) error("Saving rollback APK requires Android 10 or later")
                    val values=android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME,apk.name)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE,"application/vnd.android.package-archive")
                        put(android.provider.MediaStore.Downloads.RELATIVE_PATH,"Download/CompilationMaker")
                        put(android.provider.MediaStore.Downloads.IS_PENDING,1)
                    }
                    val uri=contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values) ?: error("Cannot create Downloads file")
                    try {
                        contentResolver.openOutputStream(uri)?.use { out -> apk.inputStream().use { it.copyTo(out) } } ?: error("Cannot write APK")
                        check(contentResolver.update(uri,android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.IS_PENDING,0) },null,null)==1)
                    } catch(e:Exception) { contentResolver.delete(uri,null,null);throw e }
                    apk.name
                }
                AlertDialog.Builder(this@MainActivity).setTitle("Older APK saved")
                    .setMessage("Downloads/CompilationMaker/$name\n\nAfter backing up private videos and logs, manually uninstall the current app and open this APK from Files. No data has been deleted.")
                    .setPositiveButton("OK",null).show()
            } catch(e:Exception) { emitUpdateStatus("Rollback download failed: ${e.message}") }
            finally { updateDownloadInFlight=false }
        }
    }

    private fun notifyUserOfUpdate(info: UpdateInfo) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            return
        }

        val updateIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        updateIntent.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        val updatePendingIntent = PendingIntent.getActivity(
            this,
            0,
            updateIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, updateNotificationChannelId)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("CompilationMaker update available")
            .setContentText("New version ${info.versionName} is available")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(
                        "New version ${info.versionName} is available. Open the app and tap Check for updates to install."
                            .plus(if (info.releaseNotes.isNotBlank()) "\n\n${info.releaseNotes}" else "")
                    )
            )
            .setContentIntent(updatePendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(this).notify(updateNotificationId, notification)
    }

    private fun showUpdateAvailableDialog(info: UpdateInfo) {
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("Update ${info.versionName} available")
                .setMessage(
                    if (info.releaseNotes.isNotBlank()) {
                        info.releaseNotes
                    } else {
                        "A newer version is ready to install."
                    }
                )
                .setPositiveButton("Install") { _, _ ->
                    downloadAndInstallUpdate(info)
                }
                .setNegativeButton("Later", null)
                .show()
            emitUpdateStatus("Update ${info.versionName} available.")
        }
    }

    private fun downloadAndInstallUpdate(info: UpdateInfo) {
        if (hasActiveCompilation()) {
            emitUpdateStatus("Finish the current compilation before installing an update.")
            return
        }
        if (!isOfficialUpdateUrl(info.downloadUrl,info.versionName) ||
            !isRemoteVersionNewer(info.versionName,BuildConfig.VERSION_NAME)) {
            emitUpdateStatus("No valid newer signed release found.")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            showInstallPermissionDialog()
            return
        }
        if (updateDownloadInFlight) return
        updateDownloadInFlight = true
        lifecycleScope.launch {
            try {
                emitUpdateStatus("Downloading update ${info.versionName}...")
                val apk = withContext(Dispatchers.IO) { downloadUpdateApk(info) }
                if (apk == null) {
                    emitUpdateStatus("Update download or signature verification failed.")
                    return@launch
                }
                if (hasActiveCompilation()) {
                    emitUpdateStatus("Update downloaded. Finish your batch before installing.")
                    return@launch
                }
                emitUpdateStatus("Verified update downloaded. Opening Android installer.")
                installDownloadedApk(apk)
            } finally { updateDownloadInFlight = false }
        }
    }

    private fun downloadUpdateApk(info: UpdateInfo,allowOlder: Boolean=false): File? {
        val targetDir = File(cacheDir, "updates").apply { mkdirs() }
        targetDir.listFiles()
            ?.filter { it.extension.equals("apk", ignoreCase = true) }
            ?.forEach { it.delete() }
        val safeVersion = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(targetDir, "CompilationMaker-$safeVersion.apk")
        val connection = try {
            java.net.URL(info.downloadUrl).openConnection() as java.net.HttpURLConnection
        } catch (e: Exception) {
            AppLog.w(this@MainActivity, logTag, "Unable to open update download connection", e)
            return null
        }

        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/vnd.android.package-archive,*/*")
            connection.connect()
            if (connection.responseCode !in 200..299) {
                AppLog.w(this@MainActivity, logTag, "Update download failed with HTTP ${connection.responseCode}")
                return null
            }
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (target.length() > 0L && validateUpdateApk(target,info.versionName,allowOlder)) target else {
                target.delete()
                null
            }
        } catch (e: Exception) {
            AppLog.w(this@MainActivity, logTag, "Update download failed", e)
            target.delete()
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun installDownloadedApk(apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            showInstallPermissionDialog()
            return
        }

        val apkUri = FileProvider.getUriForFile(
            this,
            "$packageName.updateprovider",
            apk
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        packageManager.queryIntentActivities(installIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .forEach { resolveInfo ->
                grantUriPermission(
                    resolveInfo.activityInfo.packageName,
                    apkUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        try {
            startActivity(installIntent)
        } catch (e: Exception) {
            AppLog.w(this@MainActivity, logTag, "Unable to open Android package installer", e)
            emitUpdateStatus("Could not open Android installer for downloaded update.")
        }
    }

    private fun showInstallPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle("Allow app updates")
            .setMessage("Android needs permission to install updates downloaded by CompilationMaker. Enable Allow from this source, then tap Check for updates again.")
            .setPositiveButton("Open settings") { _, _ ->
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
                startActivity(settingsIntent)
            }
            .setNegativeButton("Cancel", null)
            .show()
        emitUpdateStatus("Enable install permission, then check for updates again.")
    }

    private fun ensureUpdateNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                updateNotificationChannelId,
                "Compilation Updates",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            channel.description = "Notifies when a newer app version is available"
            nm.createNotificationChannel(channel)
        }
    }

    private fun fetchAvailableUpdates(): List<UpdateInfo> {
        // Releases are generated by CI even when app-update.json on master is stale.
        val latest = runCatching {
            fetchUrlText(fallbackReleaseEndpoint)?.let { parseReleaseToUpdateInfo(JSONObject(it)) }
        }.getOrNull()
        if (latest != null) return listOf(latest)
        return runCatching {
            val response = fetchUrlText(fallbackReleasesEndpoint) ?: return@runCatching emptyList()
            val releases = JSONArray(response)
            (0 until releases.length()).mapNotNull { i -> parseReleaseToUpdateInfo(releases.optJSONObject(i)) }
        }.getOrDefault(emptyList())
    }

    private fun fetchManifestUpdateList(): List<UpdateInfo> {
        for (endpoint in listOf(updateManifestRawEndpoint, updateManifestBlobEndpoint)) {
            try {
                val response = fetchUrlText(endpoint) ?: continue
                val manifest = parseUpdateManifest(response) ?: continue
                val listed = manifest.optJSONArray("updates")
                if (listed != null && listed.length() > 0) {
                    val explicit = (0 until listed.length()).mapNotNull { i ->
                        parseManifestUpdate(listed.optJSONObject(i))
                    }
                    if (explicit.isNotEmpty()) {
                        return explicit
                    }
                }
                parseManifestUpdate(manifest)?.let { return listOf(it) }
            } catch (_: Exception) {
                continue
            }
        }
        return emptyList()
    }

    private fun parseManifestUpdate(manifestLike: JSONObject?): UpdateInfo? {
        if (manifestLike == null) return null
        val version = manifestLike.optString("version", "")
            .ifBlank { manifestLike.optString("tag", "") }
            .ifBlank { manifestLike.optString("name", "") }
            .ifBlank { "0.0.0" }
        val apkUrl = (manifestLike.optJSONObject("apk")?.optString("url", "") ?: "")
            .ifBlank { manifestLike.optString("apkUrl", "") }
        val releaseUrl = manifestLike.optString("releaseUrl", "")
            .ifBlank { fallbackReleaseEndpoint }
        val notes = manifestLike.optString("notes", "").ifBlank { manifestLike.optString("changelog", "") }
        if (version.isBlank() && apkUrl.isBlank()) {
            return null
        }
        return UpdateInfo(
            version,
            releaseUrl,
            apkUrl,
            notes
        )
    }

    private fun parseReleaseToUpdateInfo(releaseJson: JSONObject?): UpdateInfo? {
        if (releaseJson == null || releaseJson.optBoolean("draft") || releaseJson.optBoolean("prerelease")) return null
        val version = releaseJson.optString("tag_name", "").ifBlank { releaseJson.optString("name", "") }
            .ifBlank { "0.0.0" }
        val releaseUrl = releaseJson.optString("html_url", "")
        val assets = releaseJson.optJSONArray("assets")
        val download = selectReleaseApkUrl(assets,version)
        if (download.isBlank()) return null
        val notes = releaseJson.optString("body", "").trim()
        return UpdateInfo(version, releaseUrl, download, notes)
    }

    private fun updateVersionCode(version: String): Long {
        return version
            .trim()
            .trimStart('v', 'V')
            .split(".")
            .map { it.toLongOrNull() ?: 0L }
            .fold(0L) { acc, value -> acc * 1000 + value }
    }

    private fun parseUpdateManifest(response: String): JSONObject? {
        val top = JSONObject(response)
        val encoding = top.optString("encoding", "")
        val raw = top.optString("content", "")
        if (encoding == "base64" && raw.isNotBlank()) {
            val manifestContent = String(Base64.decode(raw.replace("\\s".toRegex(), ""), Base64.DEFAULT))
            return JSONObject(manifestContent)
        }
        return top
    }

    private fun selectReleaseApkUrl(assets: JSONArray?, version: String): String {
        if (assets == null) return ""
        val tag = version.trim()
        if (!Regex("v[0-9]+[.][0-9]+[.][0-9]+").matches(tag)) return ""
        val expectedName = "CompilationMaker-$tag.apk"
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val url = asset.optString("browser_download_url","")
            if (asset.optString("name") == expectedName && isOfficialUpdateUrl(url,tag)) return url
        }
        return ""
    }

    private fun isOfficialUpdateUrl(url: String, version: String): Boolean =
        Regex("v[0-9]+[.][0-9]+[.][0-9]+").matches(version) &&
            url == "https://github.com/hughbechainez-byte/CompilationMaker/releases/download/$version/CompilationMaker-$version.apk"

    @Suppress("DEPRECATION")
    private fun validateUpdateApk(file: File, version: String,allowOlder: Boolean=false): Boolean = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = packageManager.getPackageInfo(packageName,flags)
        val archive = packageManager.getPackageArchiveInfo(file.absolutePath,flags) ?: return false
        if (archive.packageName != packageName ||
            archive.versionName?.trimStart('v','V') != version.trimStart('v','V')) return false
        val installedCode = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
        val archiveCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        if (!allowOlder && archiveCode <= installedCode) return false
        if (allowOlder && archiveCode >= installedCode) return false
        val installedSigners = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners else installed.signatures
        val archiveSigners = if (Build.VERSION.SDK_INT >= 28) archive.signingInfo?.apkContentsSigners else archive.signatures
        val expected = installedSigners.orEmpty().map { it.toCharsString() }.toSet()
        expected.isNotEmpty() && expected == archiveSigners.orEmpty().map { it.toCharsString() }.toSet()
    }.getOrDefault(false)

    private fun isRemoteVersionNewer(remote: String, current: String): Boolean {
        val remoteNormalized = remote.trim().trimStart('v', 'V').split(".").map { it.toIntOrNull() ?: 0 }
        val currentNormalized = current.trim().trimStart('v', 'V').split(".").map { it.toIntOrNull() ?: 0 }
        val maxParts = max(remoteNormalized.size, currentNormalized.size)
        for (i in 0 until maxParts) {
            val remotePart = remoteNormalized.getOrElse(i) { 0 }
            val currentPart = currentNormalized.getOrElse(i) { 0 }
            when {
                remotePart > currentPart -> return true
                remotePart < currentPart -> return false
            }
        }
        return false
    }

    private fun fetchUrlText(url: String): String? {
        val connection = try {
            java.net.URL(url).openConnection() as java.net.HttpURLConnection
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "CompilationMaker-UpdateChecker")
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            connection.connect()
            if (connection.responseCode !in 200..299) {
                if (connection.responseCode == 404 && url.contains("/contents/")) {
                    runOnUiThread {
                        emitUpdateStatus("Update manifest not found at app-update.json in your GitHub repo.")
                    }
                } else if (connection.responseCode == 404 && url.contains("/releases/")) {
                    runOnUiThread {
                        emitUpdateStatus("Release endpoint not found. Ensure releases are enabled for your repo.")
                    }
                }
                null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }
}

private data class UpdateInfo(
    val versionName: String,
    val releaseUrl: String,
    val downloadUrl: String,
    val releaseNotes: String
)

internal data class ScanProfile(
    val label: String,
    val frameStepMs: Long,
    val mode: ScanMode,
    val scannerProfileId: String? = null
)

internal fun compilationScanProfiles(): Array<ScanProfile> = arrayOf(
    ScanProfile("Fast 30s · Adaptive", 30_000L, ScanMode.StableCheckpoint, "FAST_REUSE"),
    ScanProfile("Fast 30s · Rescan", 30_000L, ScanMode.StableCheckpoint, "FAST"),
    ScanProfile("Turbo 45s · Experimental", 45_000L, ScanMode.StableCheckpoint, "FAST_TURBO_45"),
    ScanProfile("HyperFast 15s · Prototype",15_000L,ScanMode.StableCheckpoint,"HYPER_15"),
    ScanProfile("HyperFast 10s · Prototype",10_000L,ScanMode.StableCheckpoint,"HYPER_10")
)

internal fun visibleScanProfiles(savedId: String?, experimental: Boolean): List<ScanProfile> =
    compilationScanProfiles().filter { experimental || it.frameStepMs == 30_000L || it.scannerProfileId == savedId }

enum class ScanMode { StableCheckpoint, Experimental }
