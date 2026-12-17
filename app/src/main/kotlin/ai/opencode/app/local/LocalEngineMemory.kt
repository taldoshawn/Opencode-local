package ai.opencode.app.local

internal object LocalEngineMemory {
    const val FORCE_RAM_SIZE_BYTES = 128L * 1024 * 1024

    fun environment(lowMemory: Boolean): Map<String, String> =
        if (lowMemory) mapOf("BUN_JSC_forceRAMSize" to FORCE_RAM_SIZE_BYTES.toString()) else emptyMap()
}
