package com.carlink.diagnostics

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class UsbLogExportTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun completedCopyIsPublishedWithFinalNameAndContents() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = temporary.newFile().apply { writeText("Carlink support snapshot") }
        val folder = temporary.newFolder()

        UsbLogExport.copyPendingLog(context, DocumentFile.fromFile(folder), snapshot, "carlink-logs-test.txt")

        assertEquals(listOf("carlink-logs-test.txt"), folder.list()?.toList())
        assertEquals(snapshot.readText(), File(folder, "carlink-logs-test.txt").readText())
    }

    @Test
    fun retryReusesAndTruncatesTheInterruptedCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = temporary.newFile().apply { writeText("New snapshot") }
        val folder = temporary.newFolder()
        val name = "carlink-logs-test.txt"
        File(folder, "$name.partial").writeText("Longer contents from the interrupted copy")

        UsbLogExport.copyPendingLog(context, DocumentFile.fromFile(folder), snapshot, name)

        assertEquals(listOf(name), folder.list()?.toList())
        assertEquals("New snapshot", File(folder, name).readText())
    }

    @Test
    fun emptySnapshotDoesNotCreateAnExport() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = temporary.newFile()
        val folder = temporary.newFolder()

        assertThrows(IOException::class.java) {
            UsbLogExport.copyPendingLog(context, DocumentFile.fromFile(folder), snapshot, "carlink-logs-test.txt")
        }

        assertEquals(emptyList<String>(), folder.list()?.toList())
    }

    @Test
    fun failedPublishRemovesTemporaryCopyAndKeepsLocalSnapshot() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = temporary.newFile().apply { writeText("Carlink support snapshot") }
        val folder = temporary.newFolder()
        val name = "carlink-logs-test.txt"
        val existing = File(folder, name).resolve("keep.txt")
        existing.parentFile!!.mkdir()
        existing.writeText("Existing contents")

        assertThrows(IOException::class.java) {
            UsbLogExport.copyPendingLog(context, DocumentFile.fromFile(folder), snapshot, name)
        }

        assertEquals(listOf(name), folder.list()?.toList())
        assertEquals("Carlink support snapshot", snapshot.readText())
    }

    @Test
    fun folderProviderFailureIsShownInsteadOfEscapingTheUiCallback() = runBlocking {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getContentResolver(): ContentResolver = throw IllegalStateException("Provider disconnected")
        }

        UsbLogExport.selectFolder(context, Uri.parse("content://test.documents/tree/usb"))

        assertEquals(
            "Android could not save access. Select a writable folder.",
            UsbLogExport.settings.value.status,
        )
    }
}
