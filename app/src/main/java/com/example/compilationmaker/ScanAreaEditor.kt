package com.example.compilationmaker

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min

internal val defaultScanArea = ScanWindow(0f, .8f, .1f, .2f)
private const val STORAGE_KEY = "shared_scan_area"

internal fun ScanWindow.toAreaJson() = JSONObject()
    .put("xPercent", xPercent).put("yPercent", yPercent)
    .put("widthPercent", widthPercent).put("heightPercent", heightPercent).toString()

internal fun parseSavedArea(raw: String?): ScanWindow? = runCatching {
    val j = JSONObject(raw ?: return null)
    val x = j.getDouble("xPercent").toFloat()
    val y = j.getDouble("yPercent").toFloat()
    val w = j.getDouble("widthPercent").toFloat()
    val h = j.getDouble("heightPercent").toFloat()
    require(x in 0f..0.99f && y in 0f..0.99f && w > 0 && h > 0 && w.isFinite() && h.isFinite())
    ScanWindow(x, y, w.coerceIn(.01f, (1f-x).coerceAtLeast(.01f)), h.coerceIn(.01f, (1f-y).coerceAtLeast(.01f)))
}.getOrNull()

internal class SavedScanArea(private val prefs: SharedPreferences) {
    fun load(oldJobArea: String?): ScanWindow {
        parseSavedArea(prefs.getString(STORAGE_KEY, null))?.let { return it }
        val previous = prefs.all.entries.asSequence().filter { it.key.startsWith("roi:") }
            .mapNotNull { (_, raw) ->
                val json = raw as? String ?: return@mapNotNull null
                parseSavedArea(json)?.let { JSONObject(json).optLong("updatedAtMs") to it }
            }.maxByOrNull { it.first }?.second
        val area = previous ?: parseSavedArea(oldJobArea) ?: defaultScanArea
        save(area)
        return area
    }

    fun save(area: ScanWindow) { prefs.edit().putString(STORAGE_KEY, area.toAreaJson()).apply() }
}

/** All coordinates are fractions of the visible, upright video, excluding letterboxing. */
internal class ScanAreaView(context: Context, var area: ScanWindow) : View(context) {
    private var image: Bitmap? = null
    private val fitted = RectF()
    private val box = RectF()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val grip = 18 * resources.displayMetrics.density
    private var startX = 0f
    private var startY = 0f
    private var startArea = area
    private var horizontal = 0
    private var vertical = 0
    private var drawing = false

    fun replaceFrame(next: Bitmap?) {
        image?.recycle()
        image = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val frame = image ?: return
        val scale = min(width.toFloat() / frame.width, height.toFloat() / frame.height)
        val w = frame.width * scale
        val h = frame.height * scale
        fitted.set((width-w)/2, (height-h)/2, (width+w)/2, (height+h)/2)
        pen.style = Paint.Style.FILL
        pen.color = Color.WHITE
        canvas.drawBitmap(frame, null, fitted, pen)
        box.set(fitted.left + area.xPercent*w, fitted.top + area.yPercent*h,
            fitted.left + (area.xPercent+area.widthPercent)*w, fitted.top + (area.yPercent+area.heightPercent)*h)
        pen.color = Color.rgb(64, 229, 194)
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 2.5f * resources.displayMetrics.density
        canvas.drawRect(box, pen)
        pen.style = Paint.Style.FILL
        for (x in listOf(box.left, box.right)) for (y in listOf(box.top, box.bottom))
            canvas.drawCircle(x, y, grip/4, pen)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (image == null || fitted.isEmpty) return false
        val x = ((event.x - fitted.left)/fitted.width()).coerceIn(0f,1f)
        val y = ((event.y - fitted.top)/fitted.height()).coerceIn(0f,1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!fitted.contains(event.x,event.y)) return false
                parent.requestDisallowInterceptTouchEvent(true)
                startX = x
                startY = y
                startArea = area
                val left = abs(event.x-box.left) <= abs(event.x-box.right)
                val top = abs(event.y-box.top) <= abs(event.y-box.bottom)
                val corner = abs(event.x - (if (left) box.left else box.right)) <= grip &&
                    abs(event.y - (if (top) box.top else box.bottom)) <= grip
                horizontal = if (!corner) 0 else if (left) -1 else 1
                vertical = if (!corner) 0 else if (top) -1 else 1
                drawing = !corner && !box.contains(event.x,event.y)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val l = startArea.xPercent
                val t = startArea.yPercent
                val r = (l + startArea.widthPercent).coerceAtMost(1f)
                val b = (t + startArea.heightPercent).coerceAtMost(1f)
                if (drawing) {
                    val left = minOf(x,startX).coerceAtMost(.99f)
                    val top = minOf(y,startY).coerceAtMost(.99f)
                    area = ScanWindow(left, top, maxOf(x,startX)-left, maxOf(y,startY)-top)
                    area = area.copy(widthPercent=area.widthPercent.coerceAtLeast(.01f), heightPercent=area.heightPercent.coerceAtLeast(.01f))
                } else if (horizontal == 0) {
                    area = startArea.copy(xPercent=(l+x-startX).coerceIn(0f,1f-startArea.widthPercent),
                        yPercent=(t+y-startY).coerceIn(0f,1f-startArea.heightPercent))
                } else {
                    val left = if (horizontal < 0) x.coerceIn(0f,(r-.01f).coerceAtLeast(0f)) else l
                    val right = if (horizontal > 0) x.coerceIn((l+.01f).coerceAtMost(1f),1f) else r
                    val top = if (vertical < 0) y.coerceIn(0f,(b-.01f).coerceAtLeast(0f)) else t
                    val bottom = if (vertical > 0) y.coerceIn((t+.01f).coerceAtMost(1f),1f) else b
                    area = ScanWindow(left,top,right-left,bottom-top)
                }
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    parent.requestDisallowInterceptTouchEvent(false)
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> { area=startArea; invalidate(); parent.requestDisallowInterceptTouchEvent(false) }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

internal fun AppCompatActivity.showScanAreaEditor(source: Uri, initial: ScanWindow, onSave: (ScanWindow) -> Unit) {
    val density = resources.displayMetrics.density
    val editor = ScanAreaView(this, initial).apply {
        contentDescription = "Scan area. Drag a new box or move and resize the existing box."
    }
    val hint = TextView(this).apply { text = "Loading frame…" }
    val seek = SeekBar(this).apply { max = 1000; contentDescription = "Choose preview frame"; isEnabled = false }
    val panel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (16*density).toInt()
        setPadding(pad,pad,pad,0)
        addView(editor,-1,(220*density).toInt())
        addView(seek)
        addView(hint)
    }
    val dialog = AlertDialog.Builder(this).setTitle("Change scan area").setView(panel)
        .setNegativeButton("Cancel",null).setPositiveButton("Use this area") { _,_ -> onSave(editor.area) }.create()
    var generation = 0
    fun load(position: Int) {
        val version = ++generation
        lifecycleScope.launch {
            val frame = try {
                withContext(Dispatchers.IO) {
                    val reader = MediaMetadataRetriever()
                    try {
                        reader.setDataSource(this@showScanAreaEditor,source)
                        val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        val timeUs = position.toLong() * (duration - 1).coerceAtLeast(0)
                        if (Build.VERSION.SDK_INT >= 27)
                            reader.getScaledFrameAtTime(timeUs,MediaMetadataRetriever.OPTION_CLOSEST,960,960)
                        else reader.getFrameAtTime(timeUs,MediaMetadataRetriever.OPTION_CLOSEST)
                    } finally { reader.release() }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (version != generation || !dialog.isShowing) { frame?.recycle(); return@launch }
            if (frame != null) {
                editor.replaceFrame(frame)
                hint.text = "Drag a box around the number. Drag inside to move it or drag a corner to resize."
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            } else hint.text = "Couldn’t read this frame. Try another position or video."
            seek.isEnabled = true
        }
    }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = Unit
        override fun onStartTrackingTouch(bar: SeekBar) = Unit
        override fun onStopTrackingTouch(bar: SeekBar) { load(bar.progress) }
    })
    dialog.setOnDismissListener { generation++; editor.replaceFrame(null) }
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
    load(0)
}
