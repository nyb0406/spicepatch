package com.nyb0406.spicepatch

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_NEEDED,
    READY
}

object ShizukuBridge {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    private const val REQUEST_CODE_SHIZUKU = 1001
    private const val BIND_TIMEOUT_MS = 3_000L
    private const val SPOTIFY_PACKAGE = ExtensionManager.SPOTIFY_PACKAGE

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val initialized = AtomicBoolean(false)
    private val bindMutex = Mutex()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedShellService: IShizukuShellService? = null

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<IShizukuShellService?>? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = service?.let { IShizukuShellService.Stub.asInterface(it) }
            cachedShellService = stub
            pendingBindDeferred?.complete(stub)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cachedShellService = null
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appContext?.let(::refreshStatus)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        cachedShellService = null
        pendingBindDeferred?.complete(null)
        appContext?.let(::refreshStatus)
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                appContext?.let(::refreshStatus)
            }
        }

    fun init(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        if (initialized.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }
        }
        refreshStatus(applicationContext)
    }

    fun refreshStatus(context: Context): ShizukuStatus {
        val ctx = context.applicationContext
        appContext = ctx
        val installed = isShizukuInstalled(ctx)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val next = when {
            !binderAlive -> {
                cachedShellService = null
                if (installed) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
            }

            runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false) -> ShizukuStatus.READY

            else -> ShizukuStatus.PERMISSION_NEEDED
        }
        _status.value = next
        return next
    }

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder()) {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            }
        }
    }

    fun openShizukuApp(context: Context): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    fun openShizukuDownloadPage(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, SHIZUKU_DOWNLOAD_URL.toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    suspend fun skipSpotifyAdBreak(context: Context): Result<String> = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        init(ctx)
        val currentStatus = refreshStatus(ctx)
        if (currentStatus != ShizukuStatus.READY) {
            return@withContext Result.failure(
                IllegalStateException("Shizuku ready nahi hai ($currentStatus).")
            )
        }

        val shellService = getOrBindShellService(ctx)
            ?: return@withContext Result.failure(
                IllegalStateException("Shizuku UserService bind timeout (3s).")
            )

        return@withContext runCatching {
            val stopCode = shellService.runCommand("am force-stop $SPOTIFY_PACKAGE")
            if (stopCode != 0) {
                throw IllegalStateException("am force-stop failed (exit $stopCode)")
            }
            delay(500L)

            var launchCode = shellService.runCommand(
                "am start -n $SPOTIFY_PACKAGE/.MainActivity"
            )
            if (launchCode != 0) {
                launchCode = shellService.runCommand(
                    "monkey -p $SPOTIFY_PACKAGE -c android.intent.category.LAUNCHER 1"
                )
            }
            if (launchCode != 0) {
                throw IllegalStateException("Spotify relaunch failed (exit $launchCode)")
            }

            delay(1_400L)
            val playCode = shellService.runCommand("input keyevent 126")
            if (playCode != 0) {
                "Spotify restarted; media play returned exit $playCode"
            } else {
                "Ad break skipped & playback resumed (~2s)"
            }
        }.onFailure {
            cachedShellService = null
        }
    }

    private suspend fun getOrBindShellService(context: Context): IShizukuShellService? {
        cachedShellService?.let { existing ->
            if (runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
                return existing
            }
            cachedShellService = null
        }

        return bindMutex.withLock {
            cachedShellService?.let { existing ->
                if (runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
                    return@withLock existing
                }
                cachedShellService = null
            }

            val deferred = CompletableDeferred<IShizukuShellService?>()
            pendingBindDeferred = deferred
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, ShizukuShellService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("shell")
                .version(1)

            val bindInitiated = runCatching {
                Shizuku.bindUserService(args, serviceConnection)
                true
            }.getOrDefault(false)

            if (!bindInitiated) {
                pendingBindDeferred = null
                return@withLock null
            }

            val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                deferred.await()
            }
            pendingBindDeferred = null
            bound
        }
    }

    private fun isShizukuInstalled(context: Context): Boolean {
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(SHIZUKU_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)
    }
}
