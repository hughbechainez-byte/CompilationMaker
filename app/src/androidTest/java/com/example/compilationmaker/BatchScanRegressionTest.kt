package com.example.compilationmaker

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.widget.TextView
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.view.inspector.WindowInspectorCompat
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.CoreMatchers.not
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.rule.IntentsRule
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Fixtures: first 130s of Release fixture A (stream copy) and 65s of blank H.264 video. */
@RunWith(AndroidJUnit4::class)
class BatchScanRegressionTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS)
    @get:Rule val intents = IntentsRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    companion object {
        private val videos = mutableMapOf<String, Uri>()
        private val fixtureFolder = "Movies/CompilationQA/" + UUID.randomUUID()

        @BeforeClass @JvmStatic fun stageVideos() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val resolver = instrumentation.targetContext.contentResolver
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            for (name in listOf("Batch_Match.mp4", "Batch_Empty.mp4")) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$fixtureFolder/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = checkNotNull(resolver.insert(collection, values))
                videos[name] = uri
                val fixture = instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/CompilationQA/$name")
                val bytes = ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
                    checkNotNull(resolver.openOutputStream(uri)).use { output -> input.copyTo(output) }
                }
                check(bytes > 0) { "Empty fixture $name" }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) == 1)
            }
        }

        @AfterClass @JvmStatic fun removeVideos() {
            // Android can require separate consent to delete an indexed MediaStore row.
            // Clean only this run's fixture files with the same shell used to stage them.
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun shell(command: String): String =
                ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
                    .bufferedReader().use { it.readText().trim() }
            val directory = "/sdcard/$fixtureFolder"
            videos.keys.forEach { name -> shell("rm -f $directory/$name") }
            val remaining = shell("ls -A $directory")
            check(remaining.isEmpty()) { "Test fixture cleanup left files in $directory: $remaining" }
            shell("rmdir $directory")
            videos.clear()
        }
    }

    private fun video(name: String): Uri = videos.getValue(name)

    @Test fun freshLongExportPreservesAllFramesAcrossExactCuts(): Unit = runBlocking {
        val file = File(ctx.filesDir, "compilations/direct-${UUID.randomUUID()}.mp4")
        val events = mutableListOf<JSONObject>()
        try {
            val result = VideoCompilationEngine(ctx).use { engine ->
                engine.renderCompilation(
                    video("Batch_Match.mp4"),
                    listOf(SegmentWindow(0, 40_000), SegmentWindow(44_000, 84_000), SegmentWindow(88_000, 128_000)),
                    ExportQuality.Medium, ExportFormat.Mp4, TransitionStyle.Instant,
                    outputFile = file, exportTelemetry = { events += it }, progress = { _, _ -> }
                )
            }
            val final = events.single { it.optString("event") == "verified_final_export" }
            assertEquals("transcoded", final.getString("actualVideoMethod"))
            assertTrue("Expected direct video on the Android 15 lab device: $events", final.getBoolean("directVideo"))
            assertEquals(240, final.getInt("videoFrameCount"))
            assertTrue(kotlin.math.abs(result.durationMs - 120_000L) <= 50)
        } finally {
            file.delete()
        }
    }

    @Test fun completionSwitchesAreVisibleAndPersistAcrossActivityRecreation() {
        val settings = CompletionAutomation(ctx)
        val original = settings.options()
        val ui = ctx.getSharedPreferences("completion_ui",android.content.Context.MODE_PRIVATE)
        val originalExpanded = ui.getBoolean("expanded",true)
        val options = ctx.getSharedPreferences("scan_options", 0)
        val wasShown = options.getBoolean("showExperimentalProfiles", false)
        val originalProfile = options.getString("profile", null)
        options.edit().putBoolean("showExperimentalProfiles", false).putString("profile", "FAST_REUSE").commit()
        settings.setOptions(CompletionOptions())
        ui.edit().putBoolean("expanded",true).commit()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                onView(withId(R.id.menuButton)).perform(scrollTo()).check(matches(isDisplayed()))
                onView(withId(R.id.cleanupShortcut)).check(matches(isDisplayed()))
                onView(withId(R.id.updateShortcut)).check(matches(isDisplayed()))
                onView(withId(R.id.menuButton)).perform(click())
                onView(withText("Change scan area")).check(matches(isDisplayed()))
                scenario.onActivity { activity ->
                    val spinner = activity.findViewById<android.widget.Spinner>(R.id.scanSpeedPicker)
                    assertEquals(2, spinner.adapter.count)
                    assertTrue(spinner.selectedItem.toString().startsWith("Fast 30s · Adaptive"))
                }
                onView(withText("Show experimental scans")).perform(click())
                scenario.onActivity { activity ->
                    val spinner = activity.findViewById<android.widget.Spinner>(R.id.scanSpeedPicker)
                    assertEquals(5,spinner.adapter.count)
                    org.junit.Assert.assertTrue((0 until spinner.adapter.count).any { row -> spinner.adapter.getItem(row).toString().startsWith("Turbo 45s · Experimental") })
                }
                val header = onView(withId(R.id.completionOptionsHeader))
                val save = onView(withId(R.id.autoSaveSwitch))
                val delete = onView(withId(R.id.autoDeleteSwitch))
                header.perform(scrollTo()).check(matches(isDisplayed()))
                save.perform(scrollTo()).check(matches(not(isChecked())))
                delete.perform(scrollTo()).check(matches(not(isChecked())))
                save.perform(click()).check(matches(isChecked()))
                assertTrue(settings.options().autoSave)
                delete.perform(scrollTo(),click())
                onView(withText("Keep originals")).perform(click())
                delete.check(matches(not(isChecked())))
                delete.perform(click())
                onView(withText("Enable")).perform(click())
                delete.check(matches(isChecked()))
                assertTrue(settings.options().autoDelete)
                scenario.recreate()
                save.perform(scrollTo()).check(matches(isChecked()))
                delete.perform(scrollTo()).check(matches(isChecked()))
                save.perform(scrollTo(),click()).check(matches(not(isChecked())))
                delete.check(matches(not(isChecked())))
                assertFalse(settings.options().autoDelete)
                header.perform(scrollTo(),click())
                save.check(matches(not(isDisplayed())))
                header.perform(click())
                save.perform(scrollTo()).check(matches(isDisplayed()))
            }
        } finally {
            settings.setOptions(original)
            options.edit().putBoolean("showExperimentalProfiles", wasShown).putString("profile", originalProfile).commit()
            ui.edit().putBoolean("expanded",originalExpanded).commit()
        }
    }

    @Test fun realSingleCompilationRecordsPersonalTimingAndRestoresProfile() {
        val history = LocalPerformanceHistory(ctx)
        val before = history.snapshot().map { it.executionId }.toSet()
        val profilePrefs = ctx.getSharedPreferences("scan_options", android.content.Context.MODE_PRIVATE)
        val previousProfile = profilePrefs.getString("profile", null)
        val previousFlags = listOf("indexed", "fastExport", "hybridExport")
            .associateWith { key -> profilePrefs.all[key] }
        val areas = SavedScanArea(ctx.getSharedPreferences("roi_prefs", android.content.Context.MODE_PRIVATE))
        val oldArea = areas.load(null)
        val selectedUri = video("Batch_Match.mp4")
        fun await(limitMs: Long, message: () -> String, condition: () -> Boolean) {
            val stop = SystemClock.elapsedRealtime() + limitMs
            while (SystemClock.elapsedRealtime() < stop) {
                if (condition()) return
                SystemClock.sleep(150L)
            }
            error(message())
        }
        try {
            check(profilePrefs.edit().putString("profile", "FAST")
                .putBoolean("indexed", false).putBoolean("fastExport", false).putBoolean("hybridExport", false).commit())
            areas.save(defaultScanArea)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val picker = Intent().apply {
                    data = selectedUri
                    clipData = ClipData.newRawUri("Video", selectedUri)
                }
                Intents.intending(hasAction(Intent.ACTION_OPEN_DOCUMENT))
                    .respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, picker))
                onView(withId(R.id.selectButton)).perform(click())
                await(20_000L, { "Single picker never enabled Build compilation" }) {
                    var ready = false
                    scenario.onActivity { activity ->
                        ready = activity.findViewById<TextView>(R.id.selectedVideo).text.contains("Batch_Match") &&
                            activity.findViewById<View>(R.id.processButton).isEnabled
                    }
                    ready
                }
                scenario.onActivity { activity ->
                    check(activity.findViewById<View>(R.id.processButton).performClick())
                }
                var entry: PerformanceHistoryEntry? = null
                await(240_000L, {
                    val wm = androidx.work.WorkManager.getInstance(ctx)
                    val states = runCatching {
                        wm.getWorkInfosForUniqueWork(CompilationJobContract.UNIQUE_WORK_NAME)
                            .get(3, java.util.concurrent.TimeUnit.SECONDS).map { "${it.state}:${it.outputData}" }
                    }.getOrElse { listOf(it.toString()) }
                    "No newly recorded verified single compile; work=$states"
                }) {
                    entry = history.snapshot().firstOrNull { it.executionId !in before &&
                        !it.batch && it.profileId == "FAST" && it.versionCode == BuildConfig.VERSION_CODE }
                    entry != null
                }
                val recorded = checkNotNull(entry)
                assertTrue(recorded.scanMs > 0 && recorded.exportMs > 0)
                assertEquals(recorded.scanMs + recorded.exportMs, recorded.totalMs)
                assertEquals(CURRENT_TIMING_EPOCH, recorded.timingEpoch)
                assertTrue((recorded.inputDurationMs ?: 0) > 0 && (recorded.outputDurationMs ?: 0) > 0)
                // The worker writes the job benchmark atomically just after updating history.
                val reports = File(ctx.filesDir, "benchmarks")
                fun jobReport() = reports.listFiles()?.firstOrNull { it.name.endsWith("-${recorded.executionId}.json") }
                await(10_000L, { "Missing verified job benchmark" }) { jobReport() != null }
                val benchmark = JSONObject(requireNotNull(jobReport()).readText())
                assertTrue(benchmark.getBoolean("outputMetadataReused"))
                val output = benchmark.getJSONObject("output")
                assertEquals(benchmark.getLong("outputBytes"), output.getLong("bytes"))
                assertEquals(benchmark.getLong("outputDurationMs"), output.getLong("durationMs"))
                assertTrue(output.getJSONArray("tracks").length() >= 2)
                Log.i("BatchScanQA", "Verified job reused output metadata in ${benchmark.getLong("outputMetadataTelemetryMs")} ms")
                val comparable = isEligibleLocalTiming(recorded, false)
                Log.i("CM085PersonalQA", "verified single job=${recorded.executionId} comparable=$comparable " +
                    "scan=${recorded.scanMs} export=${recorded.exportMs} total=${recorded.totalMs} epoch=${recorded.timingEpoch}")
                scenario.recreate()
                var selected = ""
                var hint = ""
                await(20_000L, { "Restored profile/rank mismatch: selected=$selected hint=$hint comparable=$comparable" }) {
                    scenario.onActivity { activity ->
                        val spinner = activity.findViewById<android.widget.Spinner>(R.id.scanSpeedPicker)
                        selected = spinner.selectedItem?.toString().orEmpty()
                        hint = activity.findViewById<TextView>(R.id.personalTimingHint).text.toString()
                    }
                    val sameProfile = profilePrefs.getString("profile", null) == "FAST" &&
                        selected.startsWith("Fast 30s · Rescan")
                    sameProfile && (!comparable || selected.contains("median"))
                }
                if (!comparable) {
                    Log.i("CM085PersonalQA", "Timing recorded but not eligible for rank; profile restoration passed. hint=$hint")
                }
            }
        } finally {
            val restore = profilePrefs.edit()
            if (previousProfile == null) restore.remove("profile") else restore.putString("profile", previousProfile)
            previousFlags.forEach { (k, v) -> if (v is Boolean) restore.putBoolean(k, v) else restore.remove(k) }
            restore.commit()
            areas.save(oldArea)
        }
    }

    @Test fun compareScanTimeAndExactCuts(): Unit = runBlocking {
        val source = video("Batch_Match.mp4")
        val bridge = CanonicalScannerBridge(ctx)
        var reference: List<Long>? = null
        val identity = checkNotNull(VerifiedExportReuse.localSource(ctx, source))
        val cache = VerifiedScanReuse()
        var reusePolicy: VerifiedScanReuse.Policy? = null
        // Alternate mode order to include both cold and warmed recognition.
        for (mode in listOf("FAST","FAST_REUSE","FAST_REUSE","FAST","FAST_TURBO_45")) {
            bridge.verifiedScan = if (mode == "FAST_REUSE" && reusePolicy == null) {
                val duration = android.media.MediaMetadataRetriever().let { r ->
                    try {
                        r.setDataSource(ctx, source)
                        checkNotNull(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                    } finally { r.release() }
                }
                val policy = VerifiedScanReuse.Policy(defaultScanArea, duration, 0, BuildConfig.VERSION_CODE)
                reusePolicy = policy
                checkNotNull(cache.prepare(identity, policy))
            } else null
            val scan = bridge.scan(source, defaultScanArea, if (mode == "FAST_TURBO_45") 45_000L else 30_000L,mode,{ _,_,_ -> })
            bridge.verifiedScan?.commit()
            bridge.verifiedScan?.let { Log.i("BatchScanQA", "Real scan cache eligibility=${it.recorded}") }
            val report = JSONObject(File(scan.reportPath).readText())
            val marks = scan.transitionSummaries.map { it.actualFramePtsMs }
            assertEquals(listOf(1,2),scan.transitionSummaries.map { it.toNumber })
            if (reference == null) reference = marks else assertEquals(reference,marks)
            val metrics = report.getJSONObject("metrics")
            val diagnostics = metrics.optJSONObject("diagnostics") ?: JSONObject()
            val diagnosticKeys = listOf(
                "frameFetchWorkMs", "ocrWorkMs", "mediaCodecFrames", "retrieverFrames",
                "codecForwardReuses", "codecSeekFlushes", "preOcrGateSkips", "refinementForwardFills"
            )
            val diagnosticsText = diagnosticKeys.joinToString(" ") { key ->
                "$key=${diagnostics.optLong(key, 0L)}"
            }
            Log.i("BatchScanQA", "$mode ms=${metrics.getLong("wallClockMs")} ocr=${metrics.getInt("ocrInferenceCount")} reused=${metrics.getInt("reusedRoiCount")} pts=$marks $diagnosticsText")
        }
        // A slow checksum or an ambiguous reading can legitimately veto a cache entry.
        // If the fixture qualified, the subsequent bridge must reproduce both marks without OCR.
        val retry = checkNotNull(cache.prepare(identity, checkNotNull(reusePolicy)))
        bridge.verifiedScan = retry
        val replay = bridge.scan(source, defaultScanArea, 30_000L, "FAST_REUSE", { _, _, _ -> })
        assertEquals(reference, replay.transitionSummaries.map { it.actualFramePtsMs })
        val metrics = JSONObject(File(replay.reportPath).readText()).getJSONObject("metrics")
        if (retry.used) {
            assertEquals(0, metrics.getInt("ocrInferenceCount"))
            assertEquals(0, metrics.getInt("decodedFrameCount"))
        }
        Log.i("BatchScanQA", "Real scan reuse=${retry.used} lookupMs=${retry.lookupMs} pts=$reference")
    }

    @Test fun onePickedVideoKeepsItsScanAreaAfterReopeningAndCancellingAnEdit() {
        val prefs = ctx.getSharedPreferences("roi_prefs",android.content.Context.MODE_PRIVATE)
        val areas = SavedScanArea(prefs)
        val original = areas.load(null)
        fun pick(name: String) {
            val intent = Intent().apply { clipData = ClipData.newRawUri("Video",video(name)) }
            Intents.intending(hasAction(Intent.ACTION_OPEN_DOCUMENT)).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK,intent))
            onView(withId(R.id.selectButton)).perform(click())
        }
        fun containsScanArea(root: View): Boolean {
            if (root is ScanAreaView) return true
            if (root !is android.view.ViewGroup) return false
            for (index in 0 until root.childCount) {
                if (containsScanArea(root.getChildAt(index))) return true
            }
            return false
        }
        fun windowSample(scenario: ActivityScenario<MainActivity>): String {
            val sample = StringBuilder()
            scenario.onActivity { activity ->
                sample.append("state=").append(activity.lifecycle.currentState)
                sample.append(" hasFocus=").append(activity.hasWindowFocus())
                sample.append(" currentFocus=").append(activity.currentFocus?.javaClass?.simpleName ?: "none")
                sample.append(" selected=").append(activity.findViewById<TextView>(R.id.selectedVideo).text)
                sample.append(" processEnabled=").append(activity.findViewById<View>(R.id.processButton).isEnabled)
                val windows = WindowInspectorCompat.getGlobalWindowViews()
                sample.append(" windows=").append(windows.size)
                windows.forEachIndexed { index, root ->
                    val positive = root.findViewById<View>(android.R.id.button1)
                    sample.append(" [").append(index)
                    sample.append(" attached=").append(root.isAttachedToWindow)
                    sample.append(" shown=").append(root.isShown)
                    sample.append(" focus=").append(root.hasWindowFocus())
                    sample.append(" scan=").append(containsScanArea(root))
                    sample.append(" positiveEnabled=").append(positive?.isEnabled)
                    sample.append("]")
                }
            }
            return sample.toString()
        }
        fun pickedReady(scenario: ActivityScenario<MainActivity>, stem: String): Boolean {
            var ready = false
            scenario.onActivity { activity ->
                val text = activity.findViewById<TextView>(R.id.selectedVideo).text?.toString().orEmpty()
                ready = text.contains(stem) && activity.findViewById<View>(R.id.processButton).isEnabled
            }
            return ready
        }
        fun editorReady(scenario: ActivityScenario<MainActivity>): Boolean {
            var ready = false
            scenario.onActivity {
                ready = WindowInspectorCompat.getGlobalWindowViews().any { root ->
                    val positive = root.findViewById<View>(android.R.id.button1)
                    root.isAttachedToWindow && root.isShown && root.hasWindowFocus() &&
                        containsScanArea(root) && positive?.isEnabled == true
                }
            }
            return ready
        }
        fun awaitReady(scenario: ActivityScenario<MainActivity>, limitMs: Long, failure: String, ready: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + limitMs
            while (SystemClock.elapsedRealtime() < deadline) {
                if (ready()) return
                SystemClock.sleep(100)
            }
            error("$failure ${windowSample(scenario)}")
        }
        fun awaitPicked(scenario: ActivityScenario<MainActivity>, name: String) {
            awaitReady(scenario, 10_000, "Picker result was not ready.") {
                pickedReady(scenario, name.substringBefore('.'))
            }
        }
        fun openEditor(scenario: ActivityScenario<MainActivity>) {
            onView(withId(R.id.menuButton)).perform(click())
            onView(withText("Change scan area")).perform(click())
            awaitReady(scenario, 30_000, "Scan area dialog did not settle.") { editorReady(scenario) }
        }
        val areaView = onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(ScanAreaView::class.java)).inRoot(isDialog())
        val point = { fx: Float, fy: Float -> androidx.test.espresso.action.CoordinatesProvider { v ->
            val xy = IntArray(2)
            v.getLocationOnScreen(xy)
            floatArrayOf(xy[0] + fx*v.width,xy[1] + fy*v.height)
        } }
        fun draw(start: Float, end: Float) {
            areaView.perform(androidx.test.espresso.action.GeneralSwipeAction(androidx.test.espresso.action.Swipe.SLOW,
                point(start,.35f),point(end,.61f),androidx.test.espresso.action.Press.FINGER))
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                pick("Batch_Match.mp4")
                awaitPicked(scenario, "Batch_Match.mp4")
                onView(withId(R.id.processButton)).check { v,_ -> assertTrue(v.isEnabled) }
                openEditor(scenario)
                draw(.30f,.58f)
                onView(withText("Use this area")).inRoot(isDialog()).perform(click())
                val changed = areas.load(null)
                assertNotEquals(original,changed)
                scenario.recreate()
                pick("Batch_Empty.mp4")
                awaitPicked(scenario, "Batch_Empty.mp4")
                openEditor(scenario)
                areaView.check { v,_ -> assertEquals(changed,(v as ScanAreaView).area) }
                draw(.65f,.86f)
                onView(withText("Cancel")).inRoot(isDialog()).perform(click())
                assertEquals(changed,areas.load(null))
            }
        } finally { areas.save(original) }
    }

    @Test fun failedAndEmptyVideosDoNotBlockExportAfterRecreation() {
        val empty = video("Batch_Empty.mp4")
        val match = video("Batch_Match.mp4")
        val missing = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,"99999999")
        val clip = ClipData.newRawUri("Missing video",missing).apply {
            addItem(ClipData.Item(empty)); addItem(ClipData.Item(match))
        }
        val intent = Intent().apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intents.intending(hasAction(Intent.ACTION_OPEN_DOCUMENT)).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK,intent))
        val queue = BatchQueue(ctx)
        val previous = queue.focused()?.id
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.selectButton)).perform(click())
            onView(withId(R.id.processButton)).perform(scrollTo(),click())
            val deadline = SystemClock.elapsedRealtime()+900_000
            while ((queue.focused()?.id == previous || queue.focused() == null) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(200)
            val plan = requireNotNull(queue.focused())
            assertEquals(listOf(missing.toString(),empty.toString(),match.toString()),plan.items.map { it.uri })
            scenario.recreate()
            val inst = InstrumentationRegistry.getInstrumentation()
            inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            var sawPip = false
            val percentages = mutableListOf<Int>()
            while (plan.items.any { queue.result(it.id) == null } && SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity {
                    if (it.isInPictureInPictureMode) {
                        sawPip = true
                        percentages += it.findViewById<TextView>(R.id.pipPercent).text.toString().removeSuffix("%").toInt()
                    }
                }
                SystemClock.sleep(600)
            }
            assertEquals(listOf(BatchOutcome.FAILED,BatchOutcome.NO_MATCHES,BatchOutcome.SAVED),
                plan.items.map { queue.result(it.id)?.outcome })
            assertEquals(NoResultReason.UNREADABLE_COUNTER.message, queue.result(plan.items[1].id)?.detail)
            assertTrue(requireNotNull(queue.result(plan.items[1].id)).checkScanArea)
            val reports = File(ctx.filesDir, "benchmarks")
            val missingReport = reports.listFiles().orEmpty().single { it.name.endsWith("-${plan.items.first().id}.json") }
            val reason = JSONObject(missingReport.readText())
            assertEquals("source_open", reason.getString("terminalStage"))
            assertTrue(reason.getInt("sourceOpenAttempts") in 1..2)
            assertFalse(reason.toString().contains(missing.toString()))
            assertTrue(File(plan.items.last().path).length() > 0)
            val history = LocalPerformanceHistory(ctx).snapshot()
            val runIds = plan.items.map { it.id.toString() }.toSet()
            val storedForBatch = history.filter { it.executionId in runIds }
            assertEquals("Only the verified successful child can become a timing sample",
                listOf(plan.items.last().id.toString()), storedForBatch.map { it.executionId })
            val sample = storedForBatch.single()
            assertTrue("The sample must represent a real scan plus export",
                sample.scanMs > 0 && sample.exportMs > 0 && sample.totalMs == sample.scanMs + sample.exportMs)
            assertTrue("The sample must retain its batch context", sample.batch)
            assertTrue("PiP did not open",sawPip)
            assertTrue("No live in-flight PiP readings: $percentages",percentages.distinct().size > 1 && percentages.any { it in 1..99 })
            assertTrue("Percentage regressed: $percentages",percentages.zipWithNext().all { it.first <= it.second })
            Log.i("BatchScanQA","mixed batch complete, PiP=${percentages.distinct()}, outputBytes=${File(plan.items.last().path).length()}")
        }
    }
}
