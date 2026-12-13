package com.nyb0406.spicepatch

import java.io.InputStream
import kotlin.concurrent.thread
import kotlin.system.exitProcess

class ShizukuShellService : IShizukuShellService.Stub() {
    override fun runCommand(command: String?): Int {
        if (command.isNullOrBlank()) return -1
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val outDrainer = drainStreamAsync(process.inputStream)
            val errDrainer = drainStreamAsync(process.errorStream)
            val exitCode = process.waitFor()
            outDrainer.join(2_000L)
            errDrainer.join(2_000L)
            exitCode
        } catch (_: Throwable) {
            -1
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun drainStreamAsync(stream: InputStream): Thread {
        return thread(start = true, isDaemon = true) {
            runCatching {
                val buf = ByteArray(4096)
                while (stream.read(buf) != -1) {
                    // Drain pipe to prevent subprocess blocking
                }
            }
        }
    }
}
