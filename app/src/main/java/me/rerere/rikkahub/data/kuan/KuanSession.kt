package me.rerere.rikkahub.data.kuan

import android.content.Context
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.AppScope

internal data class KuanProfile(val id: Long, val email: String, val admin: Boolean, val balance: String?) {
    val scope: String get() = ownerScope(id)
}

internal data class KuanSessionState(
    val loading: Boolean = true,
    val profile: KuanProfile? = null,
    val epoch: Long = 0,
    val ownerBound: Boolean = false,
    val recovering: Boolean = false,
)
internal data class KuanAuthPolicy(
    val registration: Boolean,
    val verifyEmail: Boolean,
    val invitation: Boolean,
    val promo: Boolean,
    val externalChallenge: Boolean,
    val agreement: Boolean,
)

@Serializable
private class StoredLogin(
    val ownerId: Long,
    val access: String? = null,
    val refresh: String? = null,
    val expiresAt: Long = 0L,
)

private class SessionVault(context: Context) {
    private val blob = AtomicFile(File(context.noBackupFilesDir, "kuan-session.v1"))
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "kuan.api.session.v1"
    private fun key(): SecretKey = (store.getKey(alias, null) as? SecretKey)
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }

    fun read(): StoredLogin? {
        val bytes = try { blob.readFully() } catch (_: FileNotFoundException) { return null }
        require(bytes.size in 29..65536)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return KuanJson.decodeFromString<StoredLogin>(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
    }

    fun write(login: StoredLogin) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        require(cipher.iv.size == 12)
        val bytes = cipher.iv + cipher.doFinal(KuanJson.encodeToString(login).encodeToByteArray())
        val out = blob.startWrite()
        try {
            out.write(bytes)
            blob.finishWrite(out)
        } catch (error: Exception) {
            blob.failWrite(out)
            throw error
        }
    }
}

internal class KuanSession(context: Context, appScope: AppScope, private val api: KuanApi) {
    private val vault by lazy { SessionVault(context.applicationContext) }
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(KuanSessionState())
    val state = mutableState.asStateFlow()
    private var login: StoredLogin? = null
    private var pendingTotp: String? = null
    private var vaultUnavailable = false
    private var retryBackoffUntil = 0L

    init {
        appScope.launch(Dispatchers.IO) {
            mutex.withLock {
                try {
                    login = vault.read()
                } catch (_: Exception) {
                    vaultUnavailable = true
                }
                mutableState.value = KuanSessionState(
                    loading = false,
                    ownerBound = login != null || vaultUnavailable,
                    recovering = login?.access != null || login?.refresh != null,
                )
            }
            recoverIfNeeded()
        }
    }

    suspend fun recoverIfNeeded() {
        state.first { !it.loading }
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!state.value.recovering) return@withLock
                try {
                    verifyAndPublishLocked()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Keep the saved login until the server confirms it was revoked.
                }
            }
        }
    }

    suspend fun policy(): KuanAuthPolicy {
        val data = api.json("$KUAN_API/settings/public").asObject()
        return KuanAuthPolicy(
            registration = data.flag("registration_enabled"),
            verifyEmail = data.flag("email_verify_enabled"),
            invitation = data.flag("invitation_code_enabled"),
            promo = data.flag("promo_code_enabled"),
            externalChallenge = data.flag("turnstile_enabled") || data.flag("tencent_captcha_enabled"),
            agreement = data.flag("login_agreement_enabled"),
        )
    }

    suspend fun sendVerification(email: String) {
        api.json("$KUAN_API/auth/send-verify-code", "POST", body = buildJsonObject { put("email", email) })
    }

    suspend fun signIn(email: String, password: String): Boolean = authenticate(
        "/auth/login",
        buildJsonObject {
            put("email", email)
            put("password", password)
        },
    )

    suspend fun register(email: String, password: String, emailCode: String, invitation: String, promo: String): Boolean =
        authenticate("/auth/register", buildJsonObject {
            put("email", email)
            put("password", password)
            if (emailCode.isNotBlank()) put("verify_code", emailCode)
            if (invitation.isNotBlank()) put("invitation_code", invitation)
            if (promo.isNotBlank()) put("promo_code", promo)
        })

    suspend fun finishTotp(code: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val temp = pendingTotp ?: throw KuanProtocolError("Sign in again to restart verification")
            val data = api.json("$KUAN_API/auth/login/2fa", "POST", body = buildJsonObject {
                put("temp_token", temp)
                put("totp_code", code)
            }).asObject()
            completeLocked(data)
        }
    }

    private suspend fun authenticate(path: String, body: JsonObject): Boolean = withContext(Dispatchers.IO) {
        state.first { !it.loading }
        mutex.withLock {
            check(!vaultUnavailable) { "This device could not open its saved account" }
            pendingTotp = null
            val data = api.json("$KUAN_API$path", "POST", body = body).asObject()
            if (data.flag("requires_2fa")) {
                pendingTotp = data.string("temp_token") ?: throw KuanProtocolError("Missing verification token")
                true
            } else {
                completeLocked(data)
                false
            }
        }
    }

    private suspend fun completeLocked(data: JsonObject) {
        val token = data.string("access_token")?.takeIf(String::isNotBlank)
            ?: throw KuanProtocolError("Sign-in did not return a session")
        val profile = fetchProfile(token)
        if (login?.ownerId?.let { it != profile.id } == true) {
            throw KuanProtocolError("This local profile is bound to another Kuan API account")
        }
        saveLocked(fromResponse(profile.id, data))
        pendingTotp = null
        mutableState.value = KuanSessionState(false, profile, mutableState.value.epoch + 1, ownerBound = true)
    }

    private fun fromResponse(ownerId: Long, data: JsonObject): StoredLogin {
        val token = data.string("access_token")?.takeIf(String::isNotBlank)
            ?: throw KuanProtocolError("Missing access token")
        val duration = data.long("expires_in")?.coerceIn(0, 30 * 24 * 3600L) ?: 0L
        return StoredLogin(
            ownerId, token, data.string("refresh_token")?.takeIf(String::isNotBlank),
            if (duration == 0L) 0L else System.currentTimeMillis() + duration * 1000L,
        )
    }

    private fun saveLocked(value: StoredLogin) {
        vault.write(value)
        login = value
        retryBackoffUntil = 0L
    }

    private suspend fun refreshLocked(): String {
        val previous = login ?: throw signInRequired()
        if (SystemClock.elapsedRealtime() < retryBackoffUntil) throw recoveryUnavailable()
        val refresh = previous.refresh ?: throw expireLocked(previous)
        // Rotation invalidates the old refresh token on the server. Persist its
        // replacement even if the view or request that triggered it is cancelled.
        return withContext(NonCancellable) {
            try {
                val data = api.json("$KUAN_API/auth/refresh", "POST", body = buildJsonObject {
                    put("refresh_token", refresh)
                }, callTimeoutSeconds = 20).asObject()
                val next = fromResponse(previous.ownerId, data)
                if (next.refresh == null) throw KuanProtocolError("Missing rotated refresh token")
                saveLocked(next)
                checkNotNull(next.access)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (error is KuanHttpError && (error.sessionRevoked || error.status == 401 &&
                        error.code in setOf("REFRESH_TOKEN_INVALID", "REFRESH_TOKEN_EXPIRED", "REFRESH_TOKEN_REUSED"))) {
                    throw expireLocked(previous)
                }
                mutableState.value = mutableState.value.copy(recovering = true)
                if (error is KuanHttpError && error.status == 401) throw recoveryUnavailable()
                throw error
            }
        }
    }

    private fun expireLocked(previous: StoredLogin): KuanHttpError {
        saveLocked(StoredLogin(previous.ownerId))
        mutableState.value = KuanSessionState(false, epoch = mutableState.value.epoch + 1, ownerBound = true)
        return KuanHttpError(401, "SESSION_EXPIRED")
    }

    private suspend fun accessLocked(): String {
        val snapshot = login ?: throw signInRequired()
        if (snapshot.expiresAt > 0 && snapshot.refresh != null && snapshot.expiresAt < System.currentTimeMillis() + 30000) {
            return refreshLocked()
        }
        return snapshot.access ?: if (snapshot.refresh != null) refreshLocked() else throw signInRequired()
    }

    private fun rejectIfRevokedLocked(access: String, error: KuanHttpError) {
        val current = login
        if (current?.access == access && error.sessionRevoked) throw expireLocked(current)
    }

    private fun rejectRetriedLocked(access: String, error: KuanHttpError): Nothing {
        rejectIfRevokedLocked(access, error)
        if (error.status != 401) throw error
        if (login?.access == access) {
            retryBackoffUntil = SystemClock.elapsedRealtime() + 10_000
            mutableState.value = mutableState.value.copy(recovering = true)
        }
        throw recoveryUnavailable()
    }

    private suspend fun fetchProfile(token: String): KuanProfile {
        val profile = api.json("$KUAN_API/auth/me", bearer = token).asObject()
        val id = profile.long("id")?.takeIf { it > 0 } ?: throw KuanProtocolError("Account identity is missing")
        val email = profile.string("email").orEmpty()
        return KuanProfile(id, email, profile.string("role") == "admin", profile.string("balance"))
    }

    private suspend fun verifyAndPublishLocked(): KuanProfile {
        val access = accessLocked()
        val profile = try {
            fetchProfile(access)
        } catch (error: KuanHttpError) {
            rejectIfRevokedLocked(access, error)
            if (error.status != 401) throw error
            val renewed = refreshLocked()
            try {
                fetchProfile(renewed)
            } catch (retryError: KuanHttpError) {
                rejectRetriedLocked(renewed, retryError)
            }
        }
        if (profile.id != login?.ownerId) throw KuanProtocolError("Account identity changed")
        mutableState.value = mutableState.value.copy(profile = profile, recovering = false)
        return profile
    }

    suspend fun profile(): KuanProfile = withContext(Dispatchers.IO) {
        state.first { !it.loading }
        mutex.withLock { verifyAndPublishLocked() }
    }

    private suspend fun requireProfileLocked(scope: String): KuanProfile {
        // Check the local owner before sending credentials, even when starting offline.
        val owner = login?.ownerId ?: throw signInRequired()
        if (scope != ownerScope(owner)) throw signInRequired()
        return state.value.profile ?: verifyAndPublishLocked()
    }

    suspend fun requireProfile(scope: String): KuanProfile = withContext(Dispatchers.IO) {
        state.first { !it.loading }
        mutex.withLock { requireProfileLocked(scope) }
    }

    suspend fun ownsLocalData(scope: String): Boolean {
        state.first { !it.loading }
        return mutex.withLock { login?.ownerId?.let(::ownerScope) == scope }
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        state.first { !it.loading }
        val old = mutex.withLock {
            val refresh = login?.refresh
            login?.let { saveLocked(StoredLogin(it.ownerId)) }
            pendingTotp = null
            mutableState.value = mutableState.value.copy(profile = null, epoch = mutableState.value.epoch + 1, recovering = false)
            refresh
        }
        if (old != null) {
            try {
                api.json("$KUAN_API/auth/logout", "POST", body = buildJsonObject { put("refresh_token", old) })
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Local session data has already been revoked. The web session may expire separately.
            }
        }
    }

    suspend fun <T> authorized(scope: String, replaySafe: Boolean = false, block: suspend (String) -> T): T {
        state.first { !it.loading }
        val (epoch, access) = withContext(Dispatchers.IO) {
            mutex.withLock {
                requireProfileLocked(scope)
                mutableState.value.epoch to accessLocked()
            }
        }
        val result = try {
            block(access)
        } catch (error: KuanHttpError) {
            if (error.status != 401 && !error.sessionRevoked) throw error
            val refreshed = withContext(Dispatchers.IO) {
                mutex.withLock {
                    if (!isCurrent(scope, epoch)) throw signInRequired()
                    rejectIfRevokedLocked(access, error)
                    if (!replaySafe || error.status != 401) throw error
                    login?.access?.takeIf { it != access } ?: refreshLocked()
                }
            }
            try {
                block(refreshed)
            } catch (retryError: KuanHttpError) {
                withContext(Dispatchers.IO) {
                    mutex.withLock {
                        if (!isCurrent(scope, epoch)) throw signInRequired()
                        rejectRetriedLocked(refreshed, retryError)
                    }
                }
            }
        }
        if (state.value.recovering) {
            mutex.withLock {
                if (isCurrent(scope, epoch)) mutableState.value = mutableState.value.copy(recovering = false)
            }
        }
        if (!isCurrent(scope, epoch)) throw signInRequired()
        return result
    }

    fun isCurrent(scope: String, epoch: Long): Boolean =
        mutableState.value.let { it.profile?.scope == scope && it.epoch == epoch }

    suspend fun json(
        scope: String,
        path: String,
        method: String = "GET",
        body: JsonObject? = null,
        headers: Map<String, String> = emptyMap(),
        limit: Long = 4L * 1024 * 1024,
        replaySafe: Boolean = method == "GET",
        callTimeoutSeconds: Long? = null,
        freshConnection: Boolean = false,
    ): JsonElement = authorized(scope, replaySafe = replaySafe) {
        api.json(
            path, method, it, body, headers = headers, limit = limit,
            callTimeoutSeconds = callTimeoutSeconds, freshConnection = freshConnection,
        )
    }
}

private fun ownerScope(id: Long) = UUID.nameUUIDFromBytes("$KUAN_ORIGIN\n$id".encodeToByteArray()).toString()
private fun signInRequired() = KuanHttpError(401, "SIGN_IN_REQUIRED")
private fun recoveryUnavailable() = KuanHttpError(503, "SESSION_RECOVERY_UNAVAILABLE")

private val KuanHttpError.sessionRevoked: Boolean
    get() = status in setOf(401, 403) && code in setOf(
        "TOKEN_REVOKED", "SESSION_BINDING_MISMATCH", "USER_INACTIVE", "USER_NOT_ACTIVE", "USER_NOT_FOUND",
    )
