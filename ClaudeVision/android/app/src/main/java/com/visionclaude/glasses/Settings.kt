package com.visionclaude.glasses

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What the user types in Settings. */
data class AppSettings(
    /** Your Mac's home-network IP, shown on the dashboard at http://localhost:18790. */
    val host: String = "",
    /** Optional: the Mac's Tailscale name (my-mac.tail1234.ts.net), tried when [host] can't be reached. */
    val awayHost: String = "",
    val port: Int = 18790,
    /** Channel token from the dashboard. Stored encrypted (see [SettingsStore]). */
    val token: String = "",
    /** Record through the glasses' microphones (Bluetooth) instead of the phone's. */
    val useGlassesMic: Boolean = true,
    /** Where "look" photos come from: true = the phone's back camera, false = the glasses. */
    val usePhoneCamera: Boolean = false,
) {
    val cleanHost: String get() = clean(host)
    val cleanAwayHost: String get() = clean(awayHost)
    val safePort: Int get() = if (port in 1..65535) port else 18790
    val trimmedToken: String get() = token.trim()
    val hasUsableHost: Boolean get() = isUsable(cleanHost) || isUsable(cleanAwayHost)

    companion object {
        /** Strips spaces, a scheme, a path and ":port", so a pasted "http://192.168.1.20:18790/" works. */
        fun clean(raw: String): String {
            var h = raw.trim()
            h.indexOf("://").takeIf { it >= 0 }?.let { h = h.substring(it + 3) }
            h.indexOf('/').takeIf { it >= 0 }?.let { h = h.substring(0, it) }
            if (h.count { it == ':' } == 1) h = h.substringBefore(':')
            return h
        }

        /** Blank or the phone itself can never reach the Mac. */
        fun isUsable(cleaned: String): Boolean =
            cleaned.lowercase() !in setOf("", "localhost", "127.0.0.1", "::1", "0.0.0.0")
    }
}

/**
 * Settings live in SharedPreferences; the channel token is encrypted with a key that
 * stays in the Android Keystore, so the plain token is never written to disk.
 */
object SettingsStore {
    private const val PREFS = "visionclaude"
    private const val KEY_ALIAS = "visionclaude.token"

    fun load(context: Context): AppSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AppSettings(
            host = p.getString("host", "") ?: "",
            awayHost = p.getString("awayHost", "") ?: "",
            port = p.getInt("port", 18790),
            token = p.getString("token", null)?.let { decrypt(it) } ?: "",
            useGlassesMic = p.getBoolean("useGlassesMic", true),
            usePhoneCamera = p.getBoolean("usePhoneCamera", false),
        )
    }

    /** Saves the settings. Returns false if the token couldn't be encrypted (and so wasn't stored). */
    fun save(context: Context, s: AppSettings): Boolean {
        // A Keystore failure must not crash Save; the token is then just not stored.
        val encrypted = if (s.trimmedToken.isEmpty()) null else runCatching { encrypt(s.trimmedToken) }.getOrNull()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("host", s.host.trim())
            .putString("awayHost", s.awayHost.trim())
            .putInt("port", s.safePort)
            .putString("token", encrypted)
            .putBoolean("useGlassesMic", s.useGlassesMic)
            .putBoolean("usePhoneCamera", s.usePhoneCamera)
            .apply()
        return s.trimmedToken.isEmpty() || encrypted != null
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        val body = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + body, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String? = runCatching {
        val all = Base64.decode(stored, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, 12))
        String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
    }.getOrNull()
}
