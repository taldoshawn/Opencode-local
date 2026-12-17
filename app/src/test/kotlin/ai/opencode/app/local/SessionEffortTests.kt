package ai.opencode.app.local

import ai.opencode.server.model.HarnessEffort
import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SessionEffortTests {
    @Test fun sessionOverridesDoNotChangeTheDefaultOrOtherSessions() {
        val context = RuntimeEnvironment.getApplication()
        val settings = LocalDeviceSettings(context)
        settings.writeHarnessEffort(HarnessEffort.Standard)
        settings.writeSessionEffort("ses_first", HarnessEffort.Light)
        settings.writeSessionEffort("ses_second", HarnessEffort.Thorough)
        val restored = LocalDeviceSettings(context)
        assertEquals(HarnessEffort.Standard, restored.readHarnessEffort())
        assertEquals(HarnessEffort.Light, restored.readSessionEfforts()["ses_first"])
        assertEquals(HarnessEffort.Thorough, restored.readSessionEfforts()["ses_second"])
        restored.writeSessionEffort("ses_first", HarnessEffort.Standard)
        assertEquals(HarnessEffort.Thorough, restored.readSessionEfforts()["ses_second"])
        assertThrows(IllegalArgumentException::class.java) { restored.writeSessionEffort("../other", HarnessEffort.Light) }
    }
}
