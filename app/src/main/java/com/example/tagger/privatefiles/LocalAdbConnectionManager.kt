package com.example.tagger.privatefiles

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

/** libadb 的最小封装；上层只获得 sync: 文件接口，不暴露 shell:。 */
class LocalAdbConnectionManager(context: Context) : AbsAdbConnectionManager() {
    private val identityStore = EncryptedAdbIdentityStore(context)

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(15, TimeUnit.SECONDS)
        setThrowOnUnauthorised(true)
        setHostAddress(LOOPBACK_HOST)
    }

    override fun getPrivateKey(): PrivateKey = identityStore.loadOrCreate().privateKey

    override fun getCertificate(): Certificate = identityStore.loadOrCreate().certificate

    override fun getDeviceName(): String = "AudioTagger@${Build.MODEL}"

    fun hasStoredIdentity(): Boolean = identityStore.hasStoredIdentity()

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
    }
}
