package com.minis.app.root

import java.io.File
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/**
 * Single controlled Root (`su -c`) executor with concurrent pipe draining
 * and hard timeout termination.
 */
object RootShell {

    private val suCandidates = arrayOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/data/local/bin/su",
    )

    @Volatile
    private var cachedRootGranted: Boolean? = null

    fun findSu(): String = suCandidates.firstOrNull { File(it).exists() } ?: "su"

    fun isRootGranted(forceRefresh: Boolean = false): Boolean {
        if (!forceRefresh) cachedRootGranted?.let { return it }
        val res = runSu("id", timeoutMs = 4_000L)
        val ok = res != null && res.exitCode == 0 && res.stdout.contains("uid=0")
        cachedRootGranted = ok
        return ok
    }

    fun runSu(command: String, timeoutMs: Long = 30_000L, maxChars: Int = 32_768): ShellResult? {
        return runProcess(listOf(findSu(), "-c", command), timeoutMs, maxChars)
    }

    fun runSh(command: String, timeoutMs: Long = 30_000L, maxChars: Int = 32_768): ShellResult? {
        return runProcess(listOf("/system/bin/sh", "-c", command), timeoutMs, maxChars)
    }

    private fun runProcess(argv: List<String>, timeoutMs: Long, maxChars: Int): ShellResult? {
        return try {
            val proc = ProcessBuilder(argv).start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()

            val tOut = Thread { drain(proc.inputStream, outBuf, maxChars) }.apply { start() }
            val tErr = Thread { drain(proc.errorStream, errBuf, maxChars) }.apply { start() }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                tOut.join(500)
                tErr.join(500)
                return ShellResult(-1, outBuf.toString(), "Command timed out after ${timeoutMs}ms\n$errBuf".trim())
            }
            tOut.join(1000)
            tErr.join(1000)
            ShellResult(proc.exitValue(), outBuf.toString(), errBuf.toString())
        } catch (t: Throwable) {
            null
        }
    }

    private fun drain(stream: java.io.InputStream, sb: StringBuilder, maxChars: Int) {
        runCatching {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n == -1) break
                    synchronized(sb) {
                        val rem = maxChars - sb.length
                        if (rem > 0) sb.appendRange(buf, 0, minOf(n, rem))
                    }
                }
            }
        }
    }
}
