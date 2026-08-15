package com.example.tagger.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.tagger.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

/** 管理 Shizuku Binder、权限和 UserService 生命周期的进程级客户端。 */
object ShizukuFileClient {
    private const val TAG = "ShizukuFileClient"
    private const val REQUEST_CODE = 7311
    private const val CONNECT_TIMEOUT_MILLIS = 15_000L
    private const val SERVICE_PROTOCOL_VERSION = 1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var service: IPrivateFileService? = null

    private var connectionWaiter: CompletableDeferred<IPrivateFileService>? = null
    private lateinit var appContext: Context

    private val _state = MutableStateFlow<ShizukuAccessState>(ShizukuAccessState.Checking)
    val state: StateFlow<ShizukuAccessState> = _state.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        scope.launch { refreshAndProbe(verifyWrite = false) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        disconnect(ShizukuAccessState.NotRunning)
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, result ->
        if (requestCode != REQUEST_CODE) return@OnRequestPermissionResultListener
        if (result == PackageManager.PERMISSION_GRANTED) {
            scope.launch { connectAndProbe(verifyWrite = true) }
        } else {
            _state.value = ShizukuAccessState.PermissionDenied
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                failConnection(IllegalStateException("Shizuku 返回了无效的 UserService Binder"))
                return
            }
            val connectedService = IPrivateFileService.Stub.asInterface(binder)
            service = connectedService
            synchronized(lock) {
                connectionWaiter?.complete(connectedService)
                connectionWaiter = null
            }
            Log.i(TAG, "UserService 已连接：${name.className}")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            Log.w(TAG, "UserService 意外断开：${name.className}")
            disconnect(ShizukuAccessState.Unavailable("Shizuku 文件服务已断开，请重试"))
        }
    }

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            appContext = context.applicationContext
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
            initialized = true
        }
        scope.launch { refreshAndProbe(verifyWrite = false) }
    }

    /** 用户主动点击后调用；授权成功会执行一个创建后立即删除的临时写入探针。 */
    fun requestAccessAndProbe() {
        check(initialized) { "ShizukuFileClient 尚未初始化" }
        if (!Shizuku.pingBinder()) {
            _state.value = ShizukuAccessState.NotRunning
            return
        }
        if (Shizuku.isPreV11()) {
            _state.value = ShizukuAccessState.Unavailable("Shizuku 版本过旧，请升级后重试")
            return
        }

        try {
            when {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> {
                    scope.launch { connectAndProbe(verifyWrite = true) }
                }

                Shizuku.shouldShowRequestPermissionRationale() -> {
                    _state.value = ShizukuAccessState.PermissionDenied
                }

                else -> {
                    _state.value = ShizukuAccessState.PermissionRequired
                    Shizuku.requestPermission(REQUEST_CODE)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "请求 Shizuku 权限失败", e)
            _state.value = ShizukuAccessState.Unavailable(e.message ?: "请求 Shizuku 权限失败")
        }
    }

    suspend fun refreshAndProbe(verifyWrite: Boolean): ShizukuAccessState {
        check(initialized) { "ShizukuFileClient 尚未初始化" }
        _state.value = ShizukuAccessState.Checking
        if (!Shizuku.pingBinder()) {
            _state.value = ShizukuAccessState.NotRunning
            return _state.value
        }
        if (Shizuku.isPreV11()) {
            _state.value = ShizukuAccessState.Unavailable("Shizuku 版本过旧，请升级后重试")
            return _state.value
        }

        val permissionState = try {
            Shizuku.checkSelfPermission()
        } catch (e: Exception) {
            _state.value = ShizukuAccessState.Unavailable(e.message ?: "无法检查 Shizuku 权限")
            return _state.value
        }
        if (permissionState != PackageManager.PERMISSION_GRANTED) {
            _state.value = if (runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)) {
                ShizukuAccessState.PermissionDenied
            } else {
                ShizukuAccessState.PermissionRequired
            }
            return _state.value
        }
        return connectAndProbe(verifyWrite)
    }

    suspend fun stat(relativePath: String): RemoteFileEntry = withContext(Dispatchers.IO) {
        requireService().stat(relativePath)
    }

    suspend fun listChildren(
        relativePath: String,
        offset: Int,
        limit: Int
    ): List<RemoteFileEntry> = withContext(Dispatchers.IO) {
        requireService().listChildren(relativePath, offset, limit)
    }

    suspend fun openFile(relativePath: String, mode: Int): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        requireService().openFile(relativePath, mode)
    }

    suspend fun renameFile(relativePath: String, newName: String): String = withContext(Dispatchers.IO) {
        requireService().renameFile(relativePath, newName)
    }

    fun statBlocking(relativePath: String): RemoteFileEntry = runBlocking(Dispatchers.IO) {
        withTimeout(CONNECT_TIMEOUT_MILLIS) { stat(relativePath) }
    }

    fun openFileBlocking(relativePath: String, mode: Int): ParcelFileDescriptor = runBlocking(Dispatchers.IO) {
        withTimeout(CONNECT_TIMEOUT_MILLIS) { openFile(relativePath, mode) }
    }

    fun renameFileBlocking(relativePath: String, newName: String): String = runBlocking(Dispatchers.IO) {
        withTimeout(CONNECT_TIMEOUT_MILLIS) { renameFile(relativePath, newName) }
    }

    private suspend fun connectAndProbe(verifyWrite: Boolean): ShizukuAccessState {
        _state.value = ShizukuAccessState.Connecting
        return try {
            val remote = requireService()
            val probe = withContext(Dispatchers.IO) { remote.probe(verifyWrite) }
            val mapped = when (probe.code) {
                RemoteProbeResult.CODE_READY -> ShizukuAccessState.Ready(
                    uid = probe.uid,
                    canWrite = probe.canWrite,
                    entryCount = probe.entryCount,
                    detail = probe.message
                )

                RemoteProbeResult.CODE_MISSING -> ShizukuAccessState.TargetMissing
                RemoteProbeResult.CODE_DENIED -> ShizukuAccessState.Unavailable(probe.message)
                else -> ShizukuAccessState.Unavailable(probe.message)
            }
            _state.value = mapped
            mapped
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku 目录能力探针失败", e)
            val unavailable = ShizukuAccessState.Unavailable(e.message ?: "Shizuku 目录能力探针失败")
            _state.value = unavailable
            unavailable
        }
    }

    private suspend fun requireService(): IPrivateFileService {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }

        val (waiter, shouldBind) = synchronized(lock) {
            service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
            connectionWaiter?.let { it to false } ?: CompletableDeferred<IPrivateFileService>().let {
                connectionWaiter = it
                it to true
            }
        }

        if (shouldBind) {
            try {
                Shizuku.bindUserService(createServiceArgs(), userServiceConnection)
            } catch (e: Exception) {
                failConnection(e)
            }
        }
        return try {
            withTimeout(CONNECT_TIMEOUT_MILLIS) { waiter.await() }
        } catch (e: Exception) {
            synchronized(lock) {
                if (connectionWaiter === waiter) connectionWaiter = null
            }
            throw e
        }
    }

    private fun createServiceArgs(): Shizuku.UserServiceArgs {
        return Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, ShizukuFileService::class.java.name)
        )
            .daemon(false)
            .tag("audio_tagger_private_files")
            .processNameSuffix("private_files")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE * 100 + SERVICE_PROTOCOL_VERSION)
    }

    private fun failConnection(error: Throwable) {
        Log.e(TAG, "连接 UserService 失败", error)
        synchronized(lock) {
            connectionWaiter?.completeExceptionally(error)
            connectionWaiter = null
        }
        service = null
    }

    private fun disconnect(newState: ShizukuAccessState) {
        service = null
        synchronized(lock) {
            connectionWaiter?.completeExceptionally(IllegalStateException("Shizuku 服务已断开"))
            connectionWaiter = null
        }
        _state.value = newState
    }
}
