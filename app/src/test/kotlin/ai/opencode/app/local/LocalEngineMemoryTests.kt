package ai.opencode.app.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalEngineMemoryTests {
    @Test fun lowMemorySetsTheMeasuredJscRamHint() {
        val environment = LocalEngineMemory.environment(lowMemory = true)
        assertEquals(setOf("BUN_JSC_forceRAMSize"), environment.keys)
        assertEquals("134217728", environment["BUN_JSC_forceRAMSize"])
        assertEquals(128L * 1024 * 1024, environment.getValue("BUN_JSC_forceRAMSize").toLong())
    }

    @Test fun disabledLowMemoryLeavesTheEngineEnvironmentUnchanged() {
        assertTrue(LocalEngineMemory.environment(lowMemory = false).isEmpty())
    }
}
