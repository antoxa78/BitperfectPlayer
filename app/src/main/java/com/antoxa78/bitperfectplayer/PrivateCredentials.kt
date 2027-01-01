package com.antoxa78.bitperfectplayer

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The settings form needs to redisplay passwords. Only ciphertext leaves the process. */
internal object PrivateCredentials {
    private val key: SecretKey by lazy {
        val alias = "player-network-credentials"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        if (value.isEmpty()) return ""
        val data = Base64.decode(value, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        return String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }

    fun sharePassword(profile: JSONObject): String =
        if (profile.has("encryptedPass")) decrypt(profile.getString("encryptedPass")) else profile.optString("pass")

    fun mpdPassword(prefs: SharedPreferences): String =
        prefs.getString("mpd_password_encrypted", null)?.let(::decrypt) ?: prefs.getString("mpd_password", "").orEmpty()

    fun hasMpdPassword(prefs: SharedPreferences): Boolean =
        (prefs.getString("mpd_password_encrypted", null) ?: prefs.getString("mpd_password", "")).orEmpty().isNotEmpty()

    fun putPath(entry: JSONObject, field: String, path: String) {
        val public = SmbUris.publicPath(path)
        entry.put(field, public)
        if (public != path) entry.put("${field}Login", encrypt(path))
    }

    fun path(entry: JSONObject, field: String, fallback: String = ""): String =
        if (entry.has("${field}Login")) decrypt(entry.getString("${field}Login")) else entry.optString(field, fallback)

    fun migrate(ctx: Context) {
        val profiles = ctx.getSharedPreferences("SmbShares", Context.MODE_PRIVATE)
        val shares = JSONArray(profiles.getString("shares", "[]"))
        var changed = false
        for (i in 0 until shares.length()) {
            val entry = shares.optJSONObject(i) ?: continue
            if (entry.has("pass")) {
                entry.put("encryptedPass", encrypt(entry.getString("pass")))
                entry.remove("pass")
                changed = true
            }
        }
        if (changed) profiles.edit().putString("shares", shares.toString()).commit()
        val prefs = ctx.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("network_credentials_migrated", false)) return
        val edit = prefs.edit()
        prefs.getString("mpd_password", null)?.let {
            edit.putString("mpd_password_encrypted", encrypt(it)).remove("mpd_password")
        }
        prefs.getString("last_played_uri", null)?.let { edit.putString("last_played_uri", SmbUris.publicPath(it)) }
        for (name in listOf("last_played_queue", "recent_list", "music_folders")) {
            val array = prefs.getString(name, null)?.let(::JSONArray) ?: continue
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i) ?: if (array.opt(i) is String) {
                    JSONObject().put("mediaId", array.getString(i)).put("uri", array.getString(i)).also { array.put(i, it) }
                } else continue
                for (field in listOf("uri", "mediaId")) if (entry.has(field)) putPath(entry, field, entry.getString(field))
            }
            edit.putString(name, array.toString())
        }
        edit.putBoolean("network_credentials_migrated", true).commit()
    }
}
