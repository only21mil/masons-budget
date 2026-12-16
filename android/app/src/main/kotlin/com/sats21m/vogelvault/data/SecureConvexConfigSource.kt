package com.sats21m.vogelvault.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.sats21m.vogelvault.domain.FamilyMember
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Atomic persistence boundary used by one-time bootstrap enrollment. */
internal interface ConvexBootstrapCredentialStore {
    /**
     * Atomically replaces read configuration and, when supplied, the paired-device credential.
     *
     * A null [deviceCredential] is a read-only enrollment: an existing valid device credential
     * is preserved. The returned value is a durable readback, not the caller's input.
     */
    fun commitBootstrap(
        readConfig: ConvexConfig,
        deviceCredential: ConvexDeviceCredential? = null,
    ): StoredConvexBootstrap
}

/** Durable bootstrap state with a deliberately redacted string representation. */
internal class StoredConvexBootstrap(
    val readConfig: ConvexConfig,
    val deviceCredential: ConvexDeviceCredential?,
) {
    override fun toString(): String =
        "StoredConvexBootstrap(read=${readConfig.readiness}, " +
            "deviceCredential=${if (deviceCredential == null) "absent" else "present"})"
}

/**
 * Durable Convex configuration encrypted with an AndroidKeyStore AES/GCM key.
 *
 * Secrets live in private SharedPreferences only as authenticated ciphertext and
 * never enter Room. Each field uses a fresh 96-bit IV and its preference key as
 * additional authenticated data, so ciphertext cannot be swapped between fields.
 * Any missing/corrupt/invalidated value fails closed to disabled configuration.
 */
internal class SecureConvexConfigSource internal constructor(
    private val preferences: SharedPreferences,
    private val cipher: ConfigCipher,
) : ConvexConfigSource,
    ConvexBootstrapCredentialStore {
    constructor(context: Context) : this(
        preferences =
            context.applicationContext.getSharedPreferences(
                PREFERENCES_NAME,
                Context.MODE_PRIVATE,
            ),
        cipher = AndroidKeyStoreConfigCipher(KEY_ALIAS),
    )

    private val lock = Any()

    override fun current(): ConvexConfig =
        synchronized(lock) {
            readConfigLocked()
        }

    /** Encrypt and atomically persist a complete configuration replacement. */
    fun update(next: ConvexConfig) =
        synchronized(lock) {
            val preservedDeviceCredential = next.deviceCredential ?: readDeviceCredentialLocked()
            val editor = preferences.edit()
            putOrRemove(editor, KEY_DEPLOYMENT_URL, next.deploymentUrl)
            putOrRemove(editor, KEY_READ_TOKEN, next.readTokenOrNull())
            putOrRemove(editor, KEY_REMOTE_READ_ENABLED, next.remoteReadEnabled.toString())
            writeDeviceCredential(editor, preservedDeviceCredential)
            if (!editor.commit()) throw IOException("encrypted Convex configuration was not persisted")
        }

    override fun commitBootstrap(
        readConfig: ConvexConfig,
        deviceCredential: ConvexDeviceCredential?,
    ): StoredConvexBootstrap =
        synchronized(lock) {
            val preservedDeviceCredential = deviceCredential ?: readDeviceCredentialLocked()
            val editor = preferences.edit()
            putOrRemove(editor, KEY_DEPLOYMENT_URL, readConfig.deploymentUrl)
            // Wave 0 device enrollments are all-or-nothing. A legacy token is
            // scrubbed in this same commit once the server returned a bound device.
            putOrRemove(
                editor,
                KEY_READ_TOKEN,
                if (deviceCredential != null || readConfig.deviceCredential != null) {
                    null
                } else {
                    readConfig.readTokenOrNull()
                },
            )
            putOrRemove(editor, KEY_REMOTE_READ_ENABLED, readConfig.remoteReadEnabled.toString())
            if (deviceCredential != null) {
                val profile = requireNotNull(deviceCredential.profile) {
                    "device credential must include its server-bound profile"
                }
                putOrRemove(editor, KEY_DEVICE_ID, deviceCredential.deviceId)
                putOrRemove(editor, KEY_DEVICE_TOKEN, deviceCredential.deviceToken)
                putOrRemove(editor, KEY_DEVICE_PROFILE, profile.key)
                putOrRemove(editor, KEY_DEVICE_CAPABILITIES, deviceCredential.capabilities.sorted().joinToString(","))
            } else if (preservedDeviceCredential == null) {
                // Do not carry a partial or unauthenticated old pair into a new enrollment.
                editor.remove(KEY_DEVICE_ID)
                editor.remove(KEY_DEVICE_TOKEN)
                editor.remove(KEY_DEVICE_PROFILE)
                editor.remove(KEY_DEVICE_CAPABILITIES)
            }
            if (!editor.commit()) throw IOException("encrypted Convex bootstrap was not persisted")

            val durable = readBootstrapLocked()
            if (
                (!durable.readConfig.hasSameCredentialAs(readConfig) &&
                    !(deviceCredential != null && durable.readConfig.deviceCredential == deviceCredential &&
                        durable.readConfig.readTokenOrNull() == null &&
                        durable.readConfig.deploymentUrl == readConfig.deploymentUrl &&
                        durable.readConfig.remoteReadEnabled == readConfig.remoteReadEnabled) &&
                    !(deviceCredential == null && durable.readConfig.deviceCredential == preservedDeviceCredential &&
                        durable.readConfig.deploymentUrl == readConfig.deploymentUrl &&
                        durable.readConfig.readTokenOrNull() == readConfig.readTokenOrNull() &&
                        durable.readConfig.remoteReadEnabled == readConfig.remoteReadEnabled)) ||
                durable.deviceCredential != preservedDeviceCredential
            ) {
                throw IOException("encrypted Convex bootstrap failed durable readback")
            }
            durable
        }

    internal fun currentBootstrap(): StoredConvexBootstrap =
        synchronized(lock) {
            readBootstrapLocked()
        }

    internal fun hasDeviceCredential(): Boolean =
        synchronized(lock) {
            readDeviceCredentialLocked() != null
        }

    /** Atomically store the backend-bound credential required by safe row mutations. */
    internal fun updateDeviceCredential(credential: ConvexDeviceCredential) =
        synchronized(lock) {
            val profile = requireNotNull(credential.profile) {
                "device credential must include its server-bound profile"
            }
            val editor = preferences.edit()
            putOrRemove(editor, KEY_DEVICE_ID, credential.deviceId)
            putOrRemove(editor, KEY_DEVICE_TOKEN, credential.deviceToken)
            putOrRemove(editor, KEY_DEVICE_PROFILE, profile.key)
            putOrRemove(editor, KEY_DEVICE_CAPABILITIES, credential.capabilities.sorted().joinToString(","))
            if (!editor.commit()) throw IOException("encrypted Convex device credential was not persisted")
        }

    internal fun clearDeviceCredential() =
        synchronized(lock) {
            val editor = preferences.edit()
            editor.remove(KEY_DEVICE_ID)
            editor.remove(KEY_DEVICE_TOKEN)
            editor.remove(KEY_DEVICE_PROFILE)
            editor.remove(KEY_DEVICE_CAPABILITIES)
            if (!editor.commit()) throw IOException("encrypted Convex device credential was not cleared")
        }

    fun clear() =
        synchronized(lock) {
            clearReadConfigurationLocked()
        }

    /** Removes only the legacy read token after a successful device-auth probe. */
    internal fun removeReadToken() = synchronized(lock) {
        val editor = preferences.edit().remove(KEY_READ_TOKEN)
        if (!editor.commit()) throw IOException("encrypted read token could not be scrubbed")
    }

    /**
     * Clears only the complete credential that produced a rejected request.
     *
     * A user can replace the token while an older request is in flight. Exact
     * comparison keeps that newer credential from being erased by the late
     * unauthorized response.
     */
    fun clearIfCurrent(expected: ConvexConfig): Boolean =
        synchronized(lock) {
            if (!expected.allowsRemoteRead || !current().hasSameCredentialAs(expected)) {
                return@synchronized false
            }
            clearReadConfigurationLocked()
            true
        }

    private fun read(key: String): String? = preferences.getString(key, null)?.let { cipher.decrypt(key, it) }

    private fun readConfigLocked(): ConvexConfig {
        if (!preferences.contains(KEY_REMOTE_READ_ENABLED)) return ConvexConfig()

        return runCatching {
            ConvexConfig(
                deploymentUrl = read(KEY_DEPLOYMENT_URL),
                readToken = read(KEY_READ_TOKEN),
                deviceCredential = readDeviceCredentialLocked(),
                remoteReadEnabled =
                    read(KEY_REMOTE_READ_ENABLED)?.toBooleanStrictOrNull()
                        ?: throw GeneralSecurityException("invalid encrypted boolean"),
            )
        }.getOrElse {
            // Keystore invalidation, tampering and partial writes all have the same
            // safe answer: remote reads remain off and no secret is exposed.
            ConvexConfig()
        }
    }

    private fun readBootstrapLocked(): StoredConvexBootstrap =
        StoredConvexBootstrap(
            readConfig = readConfigLocked(),
            deviceCredential = readDeviceCredentialLocked(),
        )

    internal fun currentDeviceCredential(): ConvexDeviceCredential? =
        synchronized(lock) {
            readDeviceCredentialLocked()
        }

    /** Durable, encrypted cache-generation epoch shared across process restarts. */
    internal fun currentCredentialEpoch(): Long = synchronized(lock) {
        runCatching { currentCredentialEpochLocked() }.getOrDefault(0L)
    }

    internal fun advanceCredentialEpoch(): Long = synchronized(lock) {
        val next = Math.addExact(currentCredentialEpochLocked(), 1L)
        persistCredentialEpochLocked(next)
        next
    }

    internal fun persistCredentialEpoch(next: Long) = synchronized(lock) {
        require(next >= 0L) { "credential epoch must be non-negative" }
        persistCredentialEpochLocked(next)
    }

    private fun persistCredentialEpochLocked(next: Long) {
        val editor = preferences.edit()
        putOrRemove(editor, KEY_CREDENTIAL_EPOCH, next.toString())
        if (!editor.commit()) throw IOException("credential epoch could not be persisted")
    }

    private fun readDeviceCredentialLocked(): ConvexDeviceCredential? =
        runCatching {
            val deviceId = read(KEY_DEVICE_ID)?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
            val deviceToken = read(KEY_DEVICE_TOKEN)?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
            val profile = FamilyMember.fromKeyOrNull(read(KEY_DEVICE_PROFILE)) ?: return@runCatching null
            val capabilities = read(KEY_DEVICE_CAPABILITIES)?.let { value ->
                if (value.isEmpty()) emptySet() else value.split(",").toSet()
            } ?: DeviceCapabilities.legacy
            ConvexDeviceCredential(deviceId, deviceToken, profile, capabilities)
        }.getOrNull()

    private fun currentCredentialEpochLocked(): Long =
        read(KEY_CREDENTIAL_EPOCH)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

    private fun clearReadConfigurationLocked() {
        val editor = preferences.edit()
        editor.remove(KEY_DEPLOYMENT_URL)
        editor.remove(KEY_READ_TOKEN)
        editor.remove(KEY_REMOTE_READ_ENABLED)
        editor.remove(KEY_DEVICE_ID)
        editor.remove(KEY_DEVICE_TOKEN)
        editor.remove(KEY_DEVICE_PROFILE)
        editor.remove(KEY_DEVICE_CAPABILITIES)
        if (!editor.commit()) {
            throw IOException("encrypted Convex configuration was not cleared")
        }
    }

    private fun ConvexConfig.hasSameCredentialAs(other: ConvexConfig): Boolean =
        deploymentUrl == other.deploymentUrl &&
            readTokenOrNull() == other.readTokenOrNull() &&
            deviceCredential == other.deviceCredential &&
            remoteReadEnabled == other.remoteReadEnabled

    private fun putOrRemove(
        editor: SharedPreferences.Editor,
        key: String,
        value: String?,
    ) {
        if (value == null) {
            editor.remove(key)
        } else {
            editor.putString(key, cipher.encrypt(key, value))
        }
    }

    private fun writeDeviceCredential(
        editor: SharedPreferences.Editor,
        credential: ConvexDeviceCredential?,
    ) {
        if (credential == null) {
            editor.remove(KEY_DEVICE_ID)
            editor.remove(KEY_DEVICE_TOKEN)
            editor.remove(KEY_DEVICE_PROFILE)
            editor.remove(KEY_DEVICE_CAPABILITIES)
            return
        }
        val profile = requireNotNull(credential.profile) {
            "device credential must include its server-bound profile"
        }
        putOrRemove(editor, KEY_DEVICE_ID, credential.deviceId)
        putOrRemove(editor, KEY_DEVICE_TOKEN, credential.deviceToken)
        putOrRemove(editor, KEY_DEVICE_PROFILE, profile.key)
        putOrRemove(editor, KEY_DEVICE_CAPABILITIES, credential.capabilities.sorted().joinToString(","))
    }

    private companion object {
        const val PREFERENCES_NAME = "convex_config_encrypted"
        const val KEY_ALIAS = "com.sats21m.vogelvault.convex-config.v1"
        const val KEY_DEPLOYMENT_URL = "deployment_url"
        const val KEY_READ_TOKEN = "read_token"
        const val KEY_REMOTE_READ_ENABLED = "remote_read_enabled"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_TOKEN = "device_token"
        const val KEY_DEVICE_PROFILE = "device_profile"
        const val KEY_DEVICE_CAPABILITIES = "device_capabilities"
        const val KEY_CREDENTIAL_EPOCH = "credential_epoch"
    }
}

internal class SecureConvexDeviceCredentialSource(
    private val stored: SecureConvexConfigSource,
) : ConvexDeviceCredentialSource {
    override fun currentDeviceCredential(): ConvexDeviceCredential? = stored.currentDeviceCredential()
}

internal interface ConfigCipher {
    fun encrypt(
        field: String,
        plaintext: String,
    ): String

    fun decrypt(
        field: String,
        encoded: String,
    ): String
}

internal class AndroidKeyStoreConfigCipher internal constructor(
    private val alias: String,
    private val testKey: SecretKey? = null,
) : ConfigCipher {
    override fun encrypt(
        field: String,
        plaintext: String,
    ): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(field.toByteArray(StandardCharsets.UTF_8))
        val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val iv = cipher.iv
        require(iv.size == IV_BYTES) { "AndroidKeyStore returned an unexpected GCM IV" }

        val payload =
            ByteBuffer
                .allocate(1 + IV_BYTES + encrypted.size)
                .put(FORMAT_VERSION)
                .put(iv)
                .put(encrypted)
                .array()
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    override fun decrypt(
        field: String,
        encoded: String,
    ): String {
        val payload =
            try {
                Base64.decode(encoded, Base64.NO_WRAP)
            } catch (error: IllegalArgumentException) {
                throw GeneralSecurityException("invalid encrypted config encoding", error)
            }
        if (payload.size < 1 + IV_BYTES + GCM_TAG_BYTES) {
            throw GeneralSecurityException("encrypted config payload is truncated")
        }
        val buffer = ByteBuffer.wrap(payload)
        if (buffer.get() != FORMAT_VERSION) {
            throw GeneralSecurityException("unsupported encrypted config format")
        }
        val iv = ByteArray(IV_BYTES).also { buffer.get(it) }
        val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(field.toByteArray(StandardCharsets.UTF_8))
        return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    }

    private fun key(): SecretKey {
        testKey?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec
                .Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val FORMAT_VERSION: Byte = 1
    }
}
