package id.framepulse.nativeopt.system

import android.content.Context
import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

@Keep
class ShellUserService : IShellService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun execCommand(command: String): String {
        val trimmed = command.trim()
        if (!isCommandAllowed(trimmed)) {
            return "EXIT:-1\nPerintah ditolak oleh allowlist keamanan: $trimmed"
        }

        return try {
            val process = ProcessBuilder("sh", "-c", trimmed)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var lines = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (lines < MAX_OUTPUT_LINES) {
                    output.append(line).append('\n')
                }
                lines++
            }
            val finished = process.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return "EXIT:-2\nTimeout setelah 8 detik.\n$output"
            }
            val code = process.exitValue()
            if (lines >= MAX_OUTPUT_LINES) {
                output.append("... (output dipotong setelah $MAX_OUTPUT_LINES baris)\n")
            }
            "EXIT:$code\n$output"
        } catch (t: Throwable) {
            "EXIT:-3\nError: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    companion object {
        private const val MAX_OUTPUT_LINES = 250

        internal fun isCommandAllowed(cmd: String): Boolean {
            if (cmd.isEmpty() || cmd.contains(';') || cmd.contains('|') ||
                cmd.contains('&') || cmd.contains('`') || cmd.contains("$(")
            ) {
                return false
            }
            return cmd == "id" ||
                cmd == "am kill-all" ||
                cmd == "cmd game mode" ||
                cmd.startsWith("cmd game ") ||
                cmd.startsWith("cmd power set-fixed-performance-mode-enabled ") ||
                cmd.startsWith("dumpsys gfxinfo ") ||
                cmd.startsWith("dumpsys meminfo ") ||
                cmd.startsWith("am send-trim-memory ") ||
                cmd.startsWith("getprop ")
        }
    }
}
