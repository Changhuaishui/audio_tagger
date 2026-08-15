package com.example.tagger.privatefiles

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AdbIdentity(
    val privateKey: java.security.PrivateKey,
    val certificate: X509Certificate
)

/**
 * ADB 私钥以 AES-GCM 密文保存；AES 密钥不可导出并由 Android Keystore 托管。
 * 公钥证书不属于秘密，但一并做格式校验，损坏时只重建本应用身份。
 */
class EncryptedAdbIdentityStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secureRandom = SecureRandom()

    @Volatile
    private var cached: AdbIdentity? = null

    fun hasStoredIdentity(): Boolean =
        preferences.contains(KEY_PRIVATE_CIPHERTEXT) &&
            preferences.contains(KEY_PRIVATE_IV) &&
            preferences.contains(KEY_CERTIFICATE)

    @Synchronized
    fun loadOrCreate(): AdbIdentity {
        cached?.let { return it }
        val identity = runCatching { load() }.getOrNull() ?: createAndStore()
        cached = identity
        return identity
    }

    private fun load(): AdbIdentity? {
        val encrypted = preferences.getString(KEY_PRIVATE_CIPHERTEXT, null) ?: return null
        val iv = preferences.getString(KEY_PRIVATE_IV, null) ?: return null
        val certificateBytes = preferences.getString(KEY_CERTIFICATE, null) ?: return null

        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateEncryptionKey(),
            GCMParameterSpec(GCM_TAG_BITS, Base64.decode(iv, Base64.NO_WRAP))
        )
        val privateBytes = cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP))
        val privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(privateBytes))
        privateBytes.fill(0)
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(Base64.decode(certificateBytes, Base64.NO_WRAP).inputStream())
            as X509Certificate
        certificate.checkValidity()
        return AdbIdentity(privateKey, certificate)
    }

    private fun createAndStore(): AdbIdentity {
        val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
        keyPairGenerator.initialize(2048, secureRandom)
        val keyPair = keyPairGenerator.generateKeyPair()
        val certificate = createCertificate(keyPair)

        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateEncryptionKey())
        val encodedPrivateKey = requireNotNull(keyPair.private.encoded) { "无法编码 ADB 私钥" }
        val encrypted = cipher.doFinal(encodedPrivateKey)
        encodedPrivateKey.fill(0)

        check(
            preferences.edit()
                .putString(KEY_PRIVATE_CIPHERTEXT, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(KEY_PRIVATE_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString(KEY_CERTIFICATE, Base64.encodeToString(certificate.encoded, Base64.NO_WRAP))
                .commit()
        ) { "无法保存本机 ADB 身份" }
        return AdbIdentity(keyPair.private, certificate)
    }

    private fun createCertificate(keyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val subject = X500Name("CN=AudioTagger Local ADB")
        val provider = BouncyCastleProvider()
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger(128, secureRandom).abs().max(BigInteger.ONE),
            Date(now - ONE_DAY_MS),
            Date(now + TWENTY_YEARS_MS),
            subject,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(provider)
            .build(keyPair.private)
        return JcaX509CertificateConverter()
            .setProvider(provider)
            .getCertificate(builder.build(signer))
            .also {
                it.checkValidity()
                it.verify(keyPair.public)
            }
    }

    private fun getOrCreateEncryptionKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }
    }

    private companion object {
        const val PREFS_NAME = "local_adb_identity"
        const val KEY_PRIVATE_CIPHERTEXT = "private_ciphertext_v1"
        const val KEY_PRIVATE_IV = "private_iv_v1"
        const val KEY_CERTIFICATE = "certificate_v1"
        const val KEYSTORE_ALIAS = "audiotagger_local_adb_identity_wrap_v1"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val AES_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val ONE_DAY_MS = 24L * 60L * 60L * 1000L
        const val TWENTY_YEARS_MS = 20L * 365L * ONE_DAY_MS
    }
}
