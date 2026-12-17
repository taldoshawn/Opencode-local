package ai.opencode.app.local

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalTaskHistoryTests {
    @Test fun persistedRunningTaskReturnsInterruptedAndPrivateFieldsStayOut() {
        val running = LocalTaskHistory.Entry("github_action_wait", at = 1, start = 2)
        val cancelled = LocalTaskHistory.Entry("adb_shell", at = 3, start = 4,
            duration = 5, completed = false, cancelled = true)
        val unexpected = LocalTaskHistory.Entry("https://private.example/secret")
        val stored = LocalTaskHistory.encode(listOf(running, cancelled, unexpected))
        assertFalse(stored.contains("private.example"))
        val restored = LocalTaskHistory.decode(stored)
        assertEquals(running.id, restored[0].id)
        assertTrue(restored[0].interrupted)
        assertFalse(restored[0].cancelled)
        assertNull(restored[0].duration)
        assertTrue(restored[1].cancelled)
        assertFalse(restored[1].interrupted)
        assertEquals(5L, restored[1].duration)
        assertEquals("operation", restored[2].name)
    }

    @Test fun snapshotsAreBoundedAndMalformedRecordsAreIgnored() {
        val entries = List(50) { LocalTaskHistory.Entry("workflow", completed = true) }
        val stored = LocalTaskHistory.encode(entries)
        assertEquals(entries.take(48).map { it.id }, LocalTaskHistory.decode(stored).map { it.id })
        assertTrue(LocalTaskHistory.decode("broken data").isEmpty())
        assertTrue(LocalTaskHistory.decode("[{\"id\":\"not a UUID\"}]").isEmpty())
    }

    @Test fun recoveryLoadsThePrivateSnapshotAndLaterResultsReplaceTheirRunningRows() {
        val context = RuntimeEnvironment.getApplication()
        val previous = LocalTaskHistory.Entry("apkLint")
        val preferences = context.getSharedPreferences("standalone-task-history-v1", Context.MODE_PRIVATE)
        preferences.edit().putString("entries", LocalTaskHistory.encode(listOf(previous))).commit()
        LocalTaskHistory.recover(context)
        assertTrue(LocalTaskHistory.tasks.value.single { it.id == previous.id }.interrupted)

        val current = LocalTaskHistory.start("workflow")
        LocalTaskHistory.end(current, true)
        val persisted = LocalTaskHistory.decode(preferences.getString("entries", "").orEmpty())
        assertEquals(true, persisted.single { it.id == current.id }.completed)
        assertTrue(persisted.single { it.id == previous.id }.interrupted)
    }
}
