package com.example.tagger.privatefiles

import android.content.Context
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

data class LocalAdbEndpoint(val host: String, val port: Int)

class LocalAdbDiscovery(context: Context) {
    private val appContext = context.applicationContext

    suspend fun findPairingService(timeoutMs: Long = 15_000): LocalAdbEndpoint =
        discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, timeoutMs)

    suspend fun findConnectionService(timeoutMs: Long = 15_000): LocalAdbEndpoint =
        discover(AdbMdns.SERVICE_TYPE_TLS_CONNECT, timeoutMs)

    private suspend fun discover(serviceType: String, timeoutMs: Long): LocalAdbEndpoint =
        withTimeout(timeoutMs) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine { continuation ->
                    lateinit var discovery: AdbMdns
                    discovery = AdbMdns(appContext, serviceType) { address, port ->
                        if (address != null && port in 1..65535 && continuation.isActive) {
                            discovery.stop()
                            continuation.resume(LocalAdbEndpoint(address.hostAddress ?: "127.0.0.1", port))
                        }
                    }
                    continuation.invokeOnCancellation { discovery.stop() }
                    discovery.start()
                }
            }
        }
}
