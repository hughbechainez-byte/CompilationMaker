package com.example.compilationmaker

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CleanupActivity : AppCompatActivity() {
    private val index by lazy { DeviceCleanupIndex(this) }
    private lateinit var status: TextView
    private lateinit var details: LinearLayout
    private lateinit var scanButton: Button
    private lateinit var deleteButton: Button
    private lateinit var duplicateButton: Button
    private lateinit var clearButton: Button
    private var snapshot: DeviceCleanupSnapshot? = null
    private var busy = false
    private val deletionLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == Activity.RESULT_OK) status.text = "Android approved deletion. Rescanning…"
        else status.text = "Deletion cancelled. Originals kept."
        reload()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,32,24,24) }
        scroll.addView(root)
        fun text(value: String,size: Float = 14f) = TextView(this).apply { text=value; textSize=size; setPadding(0,8,0,8) }
        fun button(value: String,action: () -> Unit) = Button(this).apply {
            text=value; isAllCaps=false; setOnClickListener { action() }
        }
        root.addView(text("Compiled video & storage cleanup",22f))
        status = text("Scanning…")
        root.addView(status)
        scanButton = button("Scan Movies & Downloads") { reload() }
        deleteButton = button("Delete all verified compiled originals") { confirmOriginals() }
        duplicateButton = button("Clear saved duplicates in app") { confirmStorage(false) }
        clearButton = button("Clear all app-held compilations") { confirmStorage(true) }
        root.addView(scanButton);root.addView(deleteButton);root.addView(duplicateButton);root.addView(clearButton)
        root.addView(text("Public Movies exports are never removed by app-storage cleanup. Unmatched Downloads videos are kept."))
        details = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        root.addView(details)
        setContentView(scroll)
        reload()
    }

    private fun size(bytes: Long) = android.text.format.Formatter.formatFileSize(this,bytes)
    private fun updateButtons() {
        scanButton.isEnabled = !busy
        deleteButton.isEnabled = !busy && Build.VERSION.SDK_INT >= 30 && snapshot?.pairs?.isNotEmpty() == true
        duplicateButton.isEnabled = !busy && snapshot?.held?.any { it.publicCopy != null } == true
        clearButton.isEnabled = !busy && snapshot?.held?.isNotEmpty() == true
    }
    private fun reload() {
        if (busy) return
        busy=true;updateButtons();status.text="Scanning and verifying saved copies…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    check(index.idle()) { "Finish all compilations before cleanup" }
                    index.scan()
                }
                snapshot=result
                val duplicates=result.held.filter { it.publicCopy != null }
                status.text = "Saved compilations: ${result.exports.size}\nDownloads videos: ${result.downloads.size}\nVerified compiled originals: ${result.pairs.size}\nApp-held videos: ${result.held.size} · ${size(result.held.sumOf { it.file.length() })}\nSaved duplicates: ${duplicates.size} · ${size(duplicates.sumOf { it.file.length() })}"
                details.removeAllViews()
                fun line(value: String) { details.addView(TextView(this@CleanupActivity).apply { text=value;setPadding(0,10,0,10) }) }
                line("Verified original → saved compilation")
                result.pairs.forEach { line("${it.original.name} → ${it.export.name}") }
                if (result.pairs.isEmpty()) line("No verified pairs. Older exports without a reliable source link are not eligible.")
                line("App-held compilations")
                result.held.forEach { line("${it.file.name} · ${size(it.file.length())} · ${if(it.publicCopy != null) "Saved copy verified" else "No verified public copy"}") }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { snapshot=null;status.text="Cleanup scan unavailable: ${e.message}" }
            finally { busy=false;updateButtons() }
        }
    }
    private fun confirmOriginals() {
        val shown = snapshot?.pairs.orEmpty()
        if (shown.isEmpty() || busy || Build.VERSION.SDK_INT < 30) return
        AlertDialog.Builder(this).setTitle("Delete ${shown.size} compiled originals?")
            .setMessage("Permanently delete only the listed Downloads originals with a verified compilation in Movies. The saved compilations and unmatched downloads are kept. Android will ask you to confirm.")
            .setPositiveButton("Continue") { _,_ ->
                busy=true;updateButtons()
                lifecycleScope.launch {
                    try {
                        val eligible=withContext(Dispatchers.IO) {
                            check(index.idle()) { "A compilation is active" }
                            val current=index.scan().pairs
                            val requested=shown.map { it.original.uri to it.export.uri }.toSet()
                            current.filter { (it.original.uri to it.export.uri) in requested }.map { it.original.uri }
                        }
                        if (eligible.isEmpty()) { status.text="No verified originals remain";return@launch }
                        deletionLauncher.launch(IntentSenderRequest.Builder(
                            MediaStore.createDeleteRequest(contentResolver,eligible.distinct()).intentSender).build())
                    } catch(e:CancellationException) { throw e }
                    catch(e:Exception) { status.text="Deletion not authorized: ${e.message}" }
                    finally { busy=false;updateButtons() }
                }
            }.setNegativeButton("Keep originals",null).show()
    }
    private fun confirmStorage(all: Boolean) {
        val rows=snapshot?.held.orEmpty().filter { all || it.publicCopy != null }
        if(rows.isEmpty() || busy) return
        AlertDialog.Builder(this).setTitle(if(all) "Clear all app-held videos?" else "Clear saved duplicates?")
            .setMessage(if(all) "This removes ${rows.size} app-held compilations (${size(rows.sumOf { it.file.length() })}), including unsaved previews. Unsaved compilations may be lost permanently. Public Movies files and original Downloads are kept."
                else "Remove only app-held copies with an identical verified public export. Reclaim up to ${size(rows.sumOf { it.file.length() })}.")
            .setPositiveButton(if(all) "Clear all" else "Clear duplicates") { _,_ ->
                busy=true;updateButtons()
                lifecycleScope.launch {
                    try {
                        val (count,bytes)=withContext(Dispatchers.IO) { index.clearHeld(all) }
                        android.widget.Toast.makeText(this@CleanupActivity,"Removed $count videos · freed ${size(bytes)}",android.widget.Toast.LENGTH_LONG).show()
                    } catch(e:CancellationException) { throw e }
                    catch(e:Exception) { status.text="Cleanup failed: ${e.message}" }
                    finally { busy=false;reload() }
                }
            }.setNegativeButton("Cancel",null).show()
    }
}
