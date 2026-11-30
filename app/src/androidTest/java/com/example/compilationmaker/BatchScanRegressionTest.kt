package com.example.compilationmaker

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.rule.IntentsRule
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Fixtures: first 130s of Release fixture A (stream copy) and 65s of blank H.264 video. */
@RunWith(AndroidJUnit4::class)
class BatchScanRegressionTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS)
    @get:Rule val intents = IntentsRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun video(name: String): Uri {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val id = ctx.contentResolver.query(collection,arrayOf("_id"),"_display_name=?", arrayOf(name),null)!!.use {
            check(it.moveToFirst()) { "Missing fixture $name" }
            it.getLong(0)
        }
        return Uri.withAppendedPath(collection,id.toString())
    }

    @Test fun compareScanTimeAndExactCuts() = runBlocking {
        val source = video("Batch_Match.mp4")
        val bridge = CanonicalScannerBridge(ctx)
        var reference: List<Long>? = null
        // Alternate mode order to include both cold and warmed recognition.
        for (mode in listOf("FAST","FAST_REUSE","FAST_REUSE","FAST")) {
            val scan = bridge.scan(source, defaultScanArea, 30_000L,mode,{ _,_,_ -> })
            val report = JSONObject(File(scan.reportPath).readText())
            val marks = scan.transitionSummaries.map { it.actualFramePtsMs }
            assertEquals(listOf(1,2),scan.transitionSummaries.map { it.toNumber })
            if (reference == null) reference = marks else assertEquals(reference,marks)
            val metrics = report.getJSONObject("metrics")
            Log.i("BatchScanQA", "$mode ms=${metrics.getLong("wallClockMs")} ocr=${metrics.getInt("ocrInferenceCount")} reused=${metrics.getInt("reusedRoiCount")} pts=$marks")
            if (mode == "FAST_REUSE") assertTrue(metrics.getInt("reusedRoiCount") > 0)
        }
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
            onView(withId(R.id.processButton)).perform(click())
            val deadline = SystemClock.elapsedRealtime()+900_000
            while ((queue.focused()?.id == previous || queue.focused() == null) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(200)
            val plan = requireNotNull(queue.focused())
            assertEquals(listOf(missing.toString(),empty.toString(),match.toString()),plan.items.map { it.uri })
            scenario.recreate()
            val inst = InstrumentationRegistry.getInstrumentation()
            inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            var sawPip = false
            val percentages = mutableListOf<Int>()
            while (queue.result(plan.items.last().id) == null && SystemClock.elapsedRealtime() < deadline) {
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
            assertTrue(File(plan.items.last().path).length() > 0)
            assertTrue("PiP did not open",sawPip)
            assertTrue("No live in-flight PiP readings: $percentages",percentages.distinct().size > 1 && percentages.any { it in 1..99 })
            assertTrue("Percentage regressed: $percentages",percentages.zipWithNext().all { it.first <= it.second })
            Log.i("BatchScanQA","mixed batch complete, PiP=${percentages.distinct()}, outputBytes=${File(plan.items.last().path).length()}")
        }
    }
}
