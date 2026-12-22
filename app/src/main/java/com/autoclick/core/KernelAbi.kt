package com.autoclick.core

/**
 * struct input_event is 24 bytes on a 64-bit kernel and 16 on a 32-bit one, whatever the
 * bitness of this app's process. Asked once through root and cached.
 */
object KernelAbi {
    @Volatile private var cached: Boolean? = null

    /** Blocking; call off the main thread when possible. */
    fun is64Bit(fallback: Boolean): Boolean {
        cached?.let { return it }
        return try {
            val p = ProcessBuilder("su", "-c", "uname -m").redirectErrorStream(true).start()
            val arch = p.inputStream.bufferedReader().readText().trim()
            if (p.waitFor() != 0 || arch.isEmpty()) fallback
            else arch.contains("64").also { cached = it }
        } catch (e: Exception) {
            fallback
        }
    }
}
