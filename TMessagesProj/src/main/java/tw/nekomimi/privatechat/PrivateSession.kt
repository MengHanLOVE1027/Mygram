package tw.nekomimi.privatechat

import android.content.Context
import com.google.gson.Gson
import tw.nekomimi.privatechat.net.PrivateAuthResult
import tw.nekomimi.privatechat.net.PrivateUser

/** Local private-mode session storage. Never touches Telegram's UserConfig. */
object PrivateSession {
    private const val PREFS = "private_chat_session"
    private const val KEY_BASE_URL = "baseUrl"
    private const val KEY_TOKEN = "token"
    private const val KEY_USER = "user"

    /** Private mode is the default for this fork. */
    @JvmStatic
    fun isPrivateMode(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun baseUrl(context: Context): String {
        val selected = MygramServers.currentUrl(context)
        if (token(context) == null) return selected
        return selected.ifBlank {
            val stored = prefs(context).getString(KEY_BASE_URL, null)?.takeIf { it.isNotBlank() } ?: return ""
            val normalized = normalizeBaseUrl(stored)
            if (normalized != stored) {
                prefs(context).edit().putString(KEY_BASE_URL, normalized).apply()
                MygramServers.saveAccount(context, normalized, user(context)?.id ?: 0L, user(context)?.displayName ?: "", user(context)?.username ?: "")
            }
            normalized
        }
    }

    fun token(context: Context): String? =
        prefs(context).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun user(context: Context): PrivateUser? {
        val raw = prefs(context).getString(KEY_USER, null) ?: return null
        return runCatching { Gson().fromJson(raw, PrivateUser::class.java) }.getOrNull()
    }

    fun isLoggedIn(context: Context): Boolean = token(context) != null && user(context) != null

    fun saveAuth(context: Context, baseUrl: String, result: PrivateAuthResult) {
        val normalized = normalizeBaseUrl(baseUrl)
        prefs(context).edit()
            .putString(KEY_BASE_URL, normalized)
            .putString(KEY_TOKEN, result.token)
            .putString(KEY_USER, Gson().toJson(result.user))
            .apply()
        MygramServers.saveAccount(context, normalized, result.user.id, result.user.displayName, result.user.username)
    }

    fun saveBaseUrl(context: Context, baseUrl: String) {
        prefs(context).edit().putString(KEY_BASE_URL, normalizeBaseUrl(baseUrl)).apply()
    }

    fun saveUser(context: Context, user: PrivateUser) {
        prefs(context).edit().putString(KEY_USER, Gson().toJson(user)).apply()
        val current = MygramServers.currentUrl(context)
        if (current.isNotBlank()) MygramServers.saveAccount(context, current, user.id, user.displayName, user.username)
    }

    fun clearAuth(context: Context) {
        prefs(context).edit().remove(KEY_TOKEN).remove(KEY_USER).apply()
    }

    fun normalizeBaseUrl(raw: String): String {
        var url = raw.trim()
        if (url.regionMatches(0, "http://", 0, 7, ignoreCase = true)) {
            url = "https://" + url.substring(7)
        } else if (!url.regionMatches(0, "https://", 0, 8, ignoreCase = true)) {
            url = "https://$url"
        }
        return url.trimEnd('/')
    }
}