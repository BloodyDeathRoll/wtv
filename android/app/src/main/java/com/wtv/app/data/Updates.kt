package com.wtv.app.data

import com.wtv.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray

/** The newest released version of an app, from the server's `app_versions`. */
data class Release(val version: String, val code: Int, val url: String)

/** This app's newest release, or null when the server lists none. Throws [ApiException] when it cannot be asked. */
suspend fun latestRelease(http: OkHttpClient): Release? = withContext(Dispatchers.IO) {
    val app = if (BuildConfig.PUBLIC) "player" else "wtv"
    val request = Request.Builder()
        .url("${BuildConfig.SUPABASE_URL}/rest/v1/app_versions?app=eq.$app&select=version,code,url")
        .header("apikey", BuildConfig.SUPABASE_KEY)
        .build()
    val text = try {
        http.newCall(request).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else throw ApiException("HTTP ${it.code}") }
    } catch (e: java.io.IOException) {
        throw ApiException("No connection")
    }
    JSONArray(text).optJSONObject(0)?.let { Release(it.getString("version"), it.getInt("code"), it.getString("url")) }
}
