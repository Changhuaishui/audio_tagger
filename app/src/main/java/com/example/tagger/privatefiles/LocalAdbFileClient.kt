package com.example.tagger.privatefiles

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream

/** 连接、配对与只读文件接口的应用级门面。 */
class LocalAdbFileClient(context: Context) {
    private val appContext = context.applicationContext
    private val connection = LocalAdbConnectionManager(appContext)
    private val discovery = LocalAdbDiscovery(appContext)
    private val sync = AdbSyncClient(connection)

    val isConnected: Boolean get() = connection.isConnected
    val hasStoredIdentity: Boolean get() = connection.hasStoredIdentity()

    suspend fun discoverPairingService(): LocalAdbEndpoint = discovery.findPairingService()

    suspend fun pairAndConnect(
        endpoint: LocalAdbEndpoint,
        pairingCode: String,
        connectionPort: Int? = null
    ) {
        require(pairingCode.matches(Regex("\\d{6}"))) { "配对码必须是 6 位数字" }
        withContext(Dispatchers.IO) {
            connection.pair(endpoint.host, endpoint.port, pairingCode)
        }
        if (connectionPort != null) {
            connectExisting(connectionPort)
        } else {
            connectExisting()
        }
    }

    suspend fun pairAndConnect(port: Int, pairingCode: String) {
        require(port in 1..65535) { "配对端口无效" }
        pairAndConnect(LocalAdbEndpoint(LocalAdbConnectionManager.LOOPBACK_HOST, port), pairingCode)
    }

    suspend fun connectExisting() {
        if (connection.isConnected) return
        val endpoint = discovery.findConnectionService()
        connect(endpoint)
    }

    /** mDNS 不可用时，使用无线调试主页显示的连接端口直连本机。 */
    suspend fun connectExisting(port: Int) {
        require(port in 1..65535) { "连接端口无效" }
        if (connection.isConnected) return
        connect(LocalAdbEndpoint(LocalAdbConnectionManager.LOOPBACK_HOST, port))
    }

    private suspend fun connect(endpoint: LocalAdbEndpoint) {
        withContext(Dispatchers.IO) {
            val connected = connection.connect(endpoint.host, endpoint.port)
            check(connected || connection.isConnected) { "无线 ADB 连接失败" }
        }
    }

    suspend fun listChildren(path: String): List<PrivateRemoteEntry> = withContext(Dispatchers.IO) {
        check(connection.isConnected) { "无线 ADB 尚未连接" }
        sync.list(path)
    }

    suspend fun readPrefix(path: String, maxBytes: Int = 4 * 1024): ByteArray =
        withContext(Dispatchers.IO) {
            check(connection.isConnected) { "无线 ADB 尚未连接" }
            sync.readPrefix(path, maxBytes)
        }

    suspend fun stat(path: String): PrivateRemoteStat = withContext(Dispatchers.IO) {
        check(connection.isConnected) { "无线 ADB 尚未连接" }
        sync.stat(path)
    }

    suspend fun deleteVerifiedSource(entry: PrivateRemoteEntry) = withContext(Dispatchers.IO) {
        check(connection.isConnected) { "无线 ADB 尚未连接" }
        RestrictedAdbSourceDeleter(connection, sync).deleteUnchangedRegularFile(entry)
    }

    suspend fun copyFile(
        path: String,
        destination: OutputStream,
        onBytesCopied: (Long) -> Unit = {}
    ): AdbTransferDigest = withContext(Dispatchers.IO) {
        check(connection.isConnected) { "无线 ADB 尚未连接" }
        sync.copyFile(path, destination, onBytesCopied)
    }

    fun disconnect() {
        runCatching { connection.disconnect() }
    }
}
