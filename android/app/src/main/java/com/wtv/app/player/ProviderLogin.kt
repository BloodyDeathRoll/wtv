package com.wtv.app.player

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.URLEncoder
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Xtream provider login, typed in Settings and kept on this device only,
 * encrypted with a key that never leaves the Android keystore (open point O5).
 */
data class ProviderLogin(val server: String, val user: String, val password: String) {
    val isComplete: Boolean get() = server.isNotBlank() && user.isNotBlank() && password.isNotBlank()

    companion object {
        private const val PREFS = "provider"
        private const val KEY = "login"
        private const val ALIAS = "wtv-provider-login"

        fun load(context: Context): ProviderLogin? {
            val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
            return unseal(stored)?.let(::fromJson)
        }

        /**
         * False if the keystore failed (it does on some TV boxes); nothing is stored then.
         * A key that exists but no longer works (invalidated) is replaced once: what it
         * protected is unreadable anyway.
         */
        fun save(context: Context, login: ProviderLogin): Boolean {
            val sealed = seal(login.json()) ?: return false
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, sealed).commit()
        }

        /** The login as sealed text, as [seal] takes it. */
        fun ProviderLogin.json(): String =
            JSONObject().put("server", server.trim()).put("user", user.trim()).put("password", password).toString()

        fun fromJson(text: String): ProviderLogin? = runCatching { JSONObject(text) }.getOrNull()
            ?.let { ProviderLogin(it.optString("server"), it.optString("user"), it.optString("password")) }

        /**
         * `plain` encrypted with the keystore key; null if the keystore failed. A playlist's login (G1-8) is sealed
         * the same way as this one, so the key is replaced only when it no longer works at all (invalidated): replacing
         * it makes every login sealed with it unreadable. Any other failure is tried once more.
         */
        fun seal(plain: String): String? = runCatching { encrypt(plain) }.recoverCatching { e ->
            if (e is KeyPermanentlyInvalidatedException || e is UnrecoverableKeyException) {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
            }
            encrypt(plain)
        }.getOrNull()

        /** What [seal] sealed; null when it cannot be read (the key was replaced). */
        fun unseal(stored: String): String? = runCatching { decrypt(stored) }.getOrNull()

        private fun key(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            return generator.generateKey()
        }

        private fun encrypt(plain: String): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            val sealed = cipher.doFinal(plain.toByteArray())
            return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
        }

        private fun decrypt(stored: String): String {
            val (iv, sealed) = stored.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
            return String(cipher.doFinal(sealed))
        }
    }
}

/** What to play: a movie copy, an episode, or (P5) a channel. */
enum class StreamKind(val path: String) { Movie("movie"), Episode("series"), Live("live") }

/**
 * The provider's stream URL: `<server>/<movie|series|live>/<user>/<password>/<id>.<ext>`.
 * A server without a scheme is https; user and password are path-encoded.
 */
fun streamUrl(login: ProviderLogin, kind: StreamKind, extId: Long, containerExt: String?): String {
    val server = serverBase(login)
    val ext = containerExt?.takeIf { it.isNotBlank() } ?: if (kind == StreamKind.Live) "ts" else "mp4"
    fun seg(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    // The password is sent exactly as saved; the user name is trimmed, as on save.
    return "$server/${kind.path}/${seg(login.user.trim())}/${seg(login.password)}/$extId.$ext"
}

/** The server as saved, without a trailing slash; https when it names no scheme. */
internal fun serverBase(login: ProviderLogin): String =
    login.server.trim().trimEnd('/').let { if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(it)) it else "https://$it" }

/**
 * A catch-up address for a past programme: `<server>/timeshift/<user>/<password>/<minutes>/<YYYY-MM-DD:HH-MM>/<id>.ts`.
 * The start is the provider's own text (its server's time), so no time zone is guessed. Null without it.
 */
fun timeshiftUrl(login: ProviderLogin, streamId: Long, programme: Programme): String? {
    val (day, hour, minute) = providerStartParts(programme.providerStart) ?: return null
    val minutes = ((programme.end - programme.start + 59) / 60).coerceAtLeast(1)
    fun seg(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    return "${serverBase(login)}/timeshift/${seg(login.user.trim())}/${seg(login.password)}/$minutes/$day:$hour-$minute/$streamId.ts"
}

/**
 * The address of a live channel's archive, for [LIVE_SHIFT_MINUTES] from the minute of `startSecs` (Unix seconds).
 * While that window is on air the provider goes on sending as it grows. `clockOffset`: [providerClockOffset].
 */
fun liveShiftUrl(login: ProviderLogin, streamId: Long, startSecs: Long, clockOffset: Long): String {
    val at = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd:HH-mm").withZone(java.time.ZoneOffset.UTC)
        .format(java.time.Instant.ofEpochSecond(startSecs + clockOffset))
    fun seg(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    return "${serverBase(login)}/timeshift/${seg(login.user.trim())}/${seg(login.password)}/$LIVE_SHIFT_MINUTES/$at/$streamId.ts"
}

const val LIVE_SHIFT_MINUTES = 120

