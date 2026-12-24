package com.carlink.logging

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class FileLogManagerTest {
    @Test
    fun deletingLastLogAfterDisablingRecordingLeavesNoReplacement() {
        val manager = FileLogManager(ApplicationProvider.getApplicationContext<Application>())
        try {
            manager.enable()
            val log = manager.getLogFiles().single()
            manager.disable()

            assertTrue(manager.deleteLogFile(log))
            assertTrue(manager.getLogFiles().isEmpty())
        } finally {
            manager.release()
        }
    }
}
