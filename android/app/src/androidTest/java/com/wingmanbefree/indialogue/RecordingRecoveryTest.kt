package com.wingmanbefree.indialogue

import android.content.Intent
import android.content.IntentFilter
import android.app.Instrumentation
import android.app.Activity
import android.net.Uri
import android.media.MediaExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic recordings only, on an isolated emulator; never clears an existing library. */
@RunWith(AndroidJUnit4::class)
class RecordingRecoveryTest {
    @Test fun failedSegmentedRecordingKeepsLocalAudioAccessible() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertTrue(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk") || android.os.Build.MODEL.contains("ATD"))
        val app = instrumentation.targetContext.applicationContext as DialogueApp
        val device = UiDevice.getInstance(instrumentation)
        val r = Recording(title = "Synthetic failed segmented recording", state = "saved", durationMs = 1800000, audioOnly = true)
        val npub = Bech32.encode("npub", ByteArray(32).also { it[31] = 3 })
        var job: Transfer? = null
        var exported: File? = null
        val document = Uri.parse("content://com.wingmanbefree.indialogue.test.export/audio")
        val resolver = instrumentation.targetContext.contentResolver
        resolver.delete(document, null, null)
        val result = Intent().setData(document)
        fun pickerFilter() = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("audio/mp4") }
        val picker = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
        fun click(label: String) {
            instrumentation.waitForIdleSync()
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            repeat(5) {
                if (!device.hasObject(By.text(label))) {
                    device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 3, 20)
                    device.waitForIdle()
                    if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
                }
            }
            val node = device.wait(Until.findObject(By.text(label)), 5000)
            assertNotNull("Missing recovery action: $label", node)
            assertTrue("Disabled recovery action: $label", node.isEnabled)
            node.click()
            instrumentation.waitForIdleSync()
            Thread.sleep(300)
        }
        try {
            val dir = app.library.directory(r.id).apply { mkdirs() }
            repeat(120) { index ->
                val name = "segment-$index.m4a"
                instrumentation.context.assets.open("synthetic-speech.m4a").use { input -> File(dir, name).outputStream().use { input.copyTo(it) } }
                r.segments += name
            }
            app.library.save(r)
            // Startup recovery reads the existing manifest without a migration or new recording.
            val recovered = Library(app.library.root).all(true).first { it.id == r.id }
            assertEquals(r.segments, recovered.segments)
            assertEquals(1800000L, recovered.durationMs)
            val destination = Destination("https://example.com", npub, uuid(), "Fixture", npub, uuid(), "Channel", "Transcribe")
            job = app.transfers.snapshot(recovered, destination, { AudioExport.combine(r.segments.map { File(dir, it) }, it) }, emptyList())
            job.state = "failed"
            job.notice = "Synthetic HTTP 403 upload failure"
            app.transfers.persist()
            instrumentation.runOnMainSync { app.refresh() }
            exported = app.export(r.id)
            fun sampleCount(file: File): Int {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    extractor.selectTrack(0)
                    var count = 0
                    while (extractor.sampleSize >= 0) { count++; extractor.advance() }
                    return count
                } finally { extractor.release() }
            }
            assertEquals("Every sample from all120segments survives export", sampleCount(File(dir, r.segments.first())) * 120, sampleCount(exported))
            val ex = MediaExtractor()
            try {
                ex.setDataSource(exported.absolutePath)
                assertTrue("Merged recording is playable audio", ex.trackCount > 0)
            } finally { ex.release() }
            assertTrue(r.segments.all { File(dir, it).length() > 0 })
            device.executeShellCommand("am start -W -n com.wingmanbefree.indialogue/.MainActivity")
            assertNotNull("Capture activity resumed", device.wait(Until.findObject(By.text("New recording")), 10000))
            click("Recordings")
            click(r.title)
            click("Export audio file")
            val deadline = System.currentTimeMillis() + 15000
            while (picker.hits == 0 && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertTrue("Native Android file-save action launched", instrumentation.checkMonitorHit(picker, 1))
            val savedDeadline = System.currentTimeMillis() + 15000
            while (app.sharingId != null && System.currentTimeMillis() < savedDeadline) Thread.sleep(100)
            assertNull("Save completes and releases export protection: ${app.notice.value}", app.sharingId)
            val savedSource = File(app.cacheDir, "exports").listFiles()!!.filter { it.name.startsWith(r.id) && it.extension == "m4a" }.maxBy { it.lastModified() }
            val savedDigest = resolver.openInputStream(document)!!.use { sha(it.readBytes()) }
            assertEquals("Selected document contains the complete merged audio", digest(savedSource), savedDigest)
            instrumentation.removeMonitor(picker)
            val cancelledPicker = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
            try {
                click("Export audio file")
                val cancelDeadline = System.currentTimeMillis() + 15000
                while ((cancelledPicker.hits == 0 || app.sharingId != null) && System.currentTimeMillis() < cancelDeadline) Thread.sleep(100)
                assertTrue(instrumentation.checkMonitorHit(cancelledPicker, 1))
                assertNull("Cancelled picker releases retention protection", app.sharingId)
            } finally { instrumentation.removeMonitor(cancelledPicker) }
            // Probe the pending-path restoration helper; this does not recreate the Activity.
            instrumentation.runOnMainSync {
                app.restoreAudioExport(savedSource.absolutePath)
                assertEquals(r.id, app.sharingId)
                app.finishAudioExport()
                assertNull(app.sharingId)
            }
            click("Play full audio")
            assertNotNull(device.wait(Until.findObject(By.text("Stop playback")), 5000))
            click("Stop playback")
            click("Transcribe offline / Retry")
            val speechDeadline = System.currentTimeMillis() + 10000
            while (app.library.get(r.id).speech in setOf("queued", "running") && System.currentTimeMillis() < speechDeadline) Thread.sleep(100)
            assertEquals("Missing offline model reports a retryable local failure", "failed", app.library.get(r.id).speech)
            assertEquals("failed", job.state)
            device.pressBack()
            Thread.sleep(300)
            click("NStack uploads")
            click("Open recording")
            val originalJobId = job.id
            val originalDestination = job.destination
            click("Retry same upload")
            assertEquals("paused_locked", job.state)
            assertEquals(originalJobId, job.id)
            assertEquals(originalDestination, job.destination)
            assertEquals(r.segments, app.library.get(r.id).segments)
        } finally {
            instrumentation.removeMonitor(picker)
            instrumentation.runOnMainSync { app.stopPlayback(); app.onBackground() }
            exported?.delete()
            resolver.delete(document, null, null)
            job?.let { app.transfers.jobs.remove(it); app.transfers.persist(); app.transfers.directory(it.id).deleteRecursively() }
            app.library.directory(r.id).deleteRecursively()
            instrumentation.runOnMainSync { app.refresh() }
        }
    }
}
