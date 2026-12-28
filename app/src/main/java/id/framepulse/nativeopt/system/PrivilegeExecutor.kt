package id.framepulse.nativeopt.system

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import id.framepulse.nativeopt.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

enum class PrivilegeMode(val label: String) {
    SHIZUKU("Shizuku (ADB)"),
    ROOT("Root (su)"),
    LOCAL("Lokal Native")
}

data class CommandResult(
    val command: String,
    val exitCode: Int,
    val output: String,
    val executedVia: PrivilegeMode
) {
    val isSuccess: Boolean get() = exitCode == 0
}

class PrivilegeExecutor(private val context: Context) {

    private var shellService: IShellService? = null
    private var bound = false
    private var rootChecked = false
    private var rootAvailable = false
    private var onStateChanged: (() -> Unit)? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, ShellUserService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("shell")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                shellService = IShellService.Stub.asInterface(service)
                bound = true
                Log.i(TAG, "Shizuku UserService connected (uid=${runCatching { shellService?.uid }.getOrNull()})")
                onStateChanged?.invoke()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            bound = false
            Log.w(TAG, "Shizuku UserService disconnected")
            onStateChanged?.invoke()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        if (hasShizukuPermission()) {
            bindShizukuService()
        }
        onStateChanged?.invoke()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        bound = false
        onStateChanged?.invoke()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQ_SHIZUKU_PERMISSION && grantResult == PackageManager.PERMISSION_GRANTED) {
                bindShizukuService()
            }
            onStateChanged?.invoke()
        }

    fun register(listener: () -> Unit) {
        onStateChanged = listener
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun unregister() {
        onStateChanged = null
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun isShizukuInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun isShizukuRunning(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuRunning()) return false
        return try {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission() {
        if (!isShizukuRunning()) return
        runCatching {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(REQ_SHIZUKU_PERMISSION)
            } else {
                bindShizukuService()
            }
        }
    }

    fun bindShizukuService() {
        if (!hasShizukuPermission() || bound) return
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure {
            Log.e(TAG, "bindUserService failed", it)
        }
    }

    fun unbindShizukuService() {
        if (bound) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
            shellService = null
            bound = false
        }
    }

    fun isShizukuServiceReady(): Boolean {
        return shellService != null && runCatching { shellService?.asBinder()?.pingBinder() == true }.getOrDefault(false)
    }

    fun checkRootBinaryExists(): Boolean {
        val paths = arrayOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/data/local/su"
        )
        return paths.any { File(it).exists() }
    }

    suspend fun probeRoot(): Boolean = withContext(Dispatchers.IO) {
        if (!rootChecked) {
            rootChecked = true
            rootAvailable = if (checkRootBinaryExists()) {
                val res = execViaRoot("id")
                res.isSuccess && res.output.contains("uid=0")
            } else {
                false
            }
        }
        rootAvailable
    }

    fun getCurrentMode(): PrivilegeMode {
        if (isShizukuServiceReady()) return PrivilegeMode.SHIZUKU
        if (rootAvailable) return PrivilegeMode.ROOT
        return PrivilegeMode.LOCAL
    }

    suspend fun execute(command: String): CommandResult = withContext(Dispatchers.IO) {
        val trimmed = command.trim()
        if (!ShellUserService.isCommandAllowed(trimmed)) {
            return@withContext CommandResult(
                command = trimmed,
                exitCode = -1,
                output = "Ditolak oleh allowlist keamanan perintah.",
                executedVia = PrivilegeMode.LOCAL
            )
        }

        // Priority 1: Shizuku UserService (no root needed)
        val service = shellService
        if (service != null && runCatching { service.asBinder().pingBinder() }.getOrDefault(false)) {
            return@withContext try {
                val raw = service.execCommand(trimmed)
                parseRawResult(trimmed, raw, PrivilegeMode.SHIZUKU)
            } catch (t: Throwable) {
                CommandResult(trimmed, -1, "Shizuku IPC error: ${t.message}", PrivilegeMode.SHIZUKU)
            }
        }

        // Priority 2: Root su if available
        if (rootAvailable) {
            return@withContext execViaRoot(trimmed)
        }

        CommandResult(
            command = trimmed,
            exitCode = 126,
            output = "Mode Lokal aktif: perintah sistem memerlukan Shizuku (tanpa root) atau Root.",
            executedVia = PrivilegeMode.LOCAL
        )
    }

    private fun execViaRoot(command: String): CommandResult {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var lines = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (lines < 250) out.append(line).append('\n')
                lines++
            }
            val ok = process.waitFor(8, TimeUnit.SECONDS)
            if (!ok) {
                process.destroyForcibly()
                return CommandResult(command, -2, "Timeout setelah 8 detik.\n$out", PrivilegeMode.ROOT)
            }
            CommandResult(command, process.exitValue(), out.toString().trim(), PrivilegeMode.ROOT)
        } catch (t: Throwable) {
            CommandResult(command, -3, "su gagal: ${t.message ?: t.javaClass.simpleName}", PrivilegeMode.ROOT)
        }
    }

    private fun parseRawResult(cmd: String, raw: String, mode: PrivilegeMode): CommandResult {
        val newlineIdx = raw.indexOf('\n')
        val firstLine = if (newlineIdx >= 0) raw.substring(0, newlineIdx) else raw
        val body = if (newlineIdx >= 0) raw.substring(newlineIdx + 1).trim() else ""
        val code = if (firstLine.startsWith("EXIT:")) {
            firstLine.removePrefix("EXIT:").trim().toIntOrNull() ?: -1
        } else {
            -1
        }
        return CommandResult(cmd, code, body, mode)
    }

    companion object {
        private const val TAG = "PrivilegeExecutor"
        const val REQ_SHIZUKU_PERMISSION = 4201
    }
}
