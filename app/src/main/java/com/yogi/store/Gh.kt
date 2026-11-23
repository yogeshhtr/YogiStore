package com.yogi.store

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** One app in the store: a GitHub repo whose latest release has an APK. */
class StoreApp(
    val repo: String,
    val name: String,
    val about: String,
    val branch: String,
    val tag: String,
    val notes: String,
    val apkName: String,
    val apkUrl: String,
    /** API URL of the asset (works for private repos with a token) */
    val assetApi: String,
    val size: Long,
    val published: String
) {
    /** "v12" → 12, "yogi-v4" → 4 */
    val tagNum: Long get() = Regex("(\\d+)\\D*$").find(tag)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

    fun json(): JSONObject = JSONObject().put("repo", repo).put("name", name).put("about", about).put("branch", branch).put("tag", tag)
        .put("notes", notes).put("apk", apkName).put("url", apkUrl).put("api", assetApi).put("size", size).put("pub", published)

    companion object {
        fun from(o: JSONObject) = StoreApp(o.optString("repo"), o.optString("name"), o.optString("about"), o.optString("branch", "main"),
            o.optString("tag"), o.optString("notes"), o.optString("apk"), o.optString("url"), o.optString("api"), o.optLong("size"),
            o.optString("pub"))

        /** "YogiPatro" → "Yogi Patro", "Pink-Trivia-for-FUN-" → "Pink Trivia for FUN" */
        fun pretty(repo: String): String = repo.replace(Regex("[-_]+"), " ").trim()
            .replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")
    }
}

/** Reads the catalog from GitHub (public API; an optional token adds private repos). */
object Gh {
    val user: String get() = Store.str("gh_user", "yogeshhtr").ifBlank { "yogeshhtr" }
    val token: String get() = Store.str("gh_token", "").trim()

    fun get(url: String, accept: String = "application/vnd.github+json"): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("User-Agent", "YogiStore")
        if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
        try {
            val code = c.responseCode
            if (code == 403 || code == 429) throw RateLimit()
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    class RateLimit : Exception("GitHub limit reached")

    /** All repos with an APK release. Caches the result; [force] ignores the cache. */
    fun catalog(ctx: Context, force: Boolean): List<StoreApp> {
        val age = System.currentTimeMillis() - Store.str("cat_time", "0").toLong()
        if (!force && age < 15 * 60_000) cached()?.let { return it }
        val repos = JSONArray(get(if (token.isNotEmpty()) "https://api.github.com/user/repos?per_page=100&affiliation=owner"
        else "https://api.github.com/users/$user/repos?per_page=100&sort=updated"))
        val out = ArrayList<StoreApp>()
        for (i in 0 until repos.length()) {
            val r = repos.getJSONObject(i)
            if (r.optBoolean("archived")) continue
            val name = r.optString("name")
            val rel = try { JSONObject(get("https://api.github.com/repos/${r.optJSONObject("owner")?.optString("login") ?: user}/$name/releases/latest")) }
            catch (e: RateLimit) { throw e } catch (_: Exception) { continue }
            val assets = rel.optJSONArray("assets") ?: continue
            var apk: JSONObject? = null
            for (j in 0 until assets.length()) if (assets.getJSONObject(j).optString("name").endsWith(".apk", true)) { apk = assets.getJSONObject(j); break }
            if (apk == null) continue
            out.add(StoreApp(name, StoreApp.pretty(name), r.optString("description").takeIf { it != "null" } ?: "",
                r.optString("default_branch", "main"), rel.optString("tag_name"), rel.optString("body").takeIf { it != "null" } ?: "",
                apk.optString("name"), apk.optString("browser_download_url"), apk.optString("url"), apk.optLong("size"),
                rel.optString("published_at")))
        }
        // apps first that were updated most recently
        out.sortByDescending { it.published }
        val a = JSONArray()
        for (x in out) a.put(x.json())
        Store.setStr("catalog", a.toString())
        Store.setStr("cat_time", System.currentTimeMillis().toString())
        // learn package names and descriptions in the background-friendly way: raw files are not rate limited
        for (x in out) if (Store.str("pkg_" + x.repo).isEmpty()) learnPackage(x)
        return out
    }

    fun cached(): List<StoreApp>? {
        val s = Store.str("catalog")
        if (s.isEmpty()) return null
        return try { JSONArray(s).let { a -> (0 until a.length()).map { StoreApp.from(a.getJSONObject(it)) } } } catch (_: Exception) { null }
    }

    private fun raw(app: StoreApp, path: String): String =
        "https://raw.githubusercontent.com/${owner()}/${app.repo}/${app.branch}/$path"

    private fun owner() = user

    /** Reads applicationId from the app's build.gradle. */
    private fun learnPackage(app: StoreApp) {
        for (p in listOf("app/build.gradle", "app/build.gradle.kts", "build.gradle")) {
            val txt = try { get(raw(app, p), "*/*") } catch (_: Exception) { continue }
            val m = Regex("applicationId\\s*=?\\s*[\"']([\\w.]+)[\"']").find(txt) ?: continue
            Store.setStr("pkg_" + app.repo, m.groupValues[1])
            return
        }
    }

    fun pkg(app: StoreApp): String = Store.str("pkg_" + app.repo)

    // ------------------------------------------------------------------ icons

    fun iconFile(ctx: Context, app: StoreApp): File = File(File(ctx.filesDir, "icons").also { it.mkdirs() }, app.repo + ".png")

    /** Downloads the app's icon once (icon_preview.png, else its launcher icon). */
    fun fetchIcon(ctx: Context, app: StoreApp): File? {
        val f = iconFile(ctx, app)
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < 7 * 86400_000L) return f
        for (p in listOf("icon_preview.png", "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png", "app/src/main/res/mipmap-xxhdpi/ic_launcher.png")) {
            try {
                val c = URL(raw(app, p)).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 20000
                if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
                if (c.responseCode == 200) {
                    c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                    c.disconnect()
                    return f
                }
                c.disconnect()
            } catch (_: Exception) {
            }
        }
        return if (f.exists()) f else null
    }

    // ------------------------------------------------------------------ state on this phone

    enum class State { INSTALL, UPDATE, OPEN }

    /** installed versionCode, or -1 */
    fun installedCode(ctx: Context, pkg: String): Long {
        if (pkg.isEmpty()) return -1
        return try {
            val pi = ctx.packageManager.getPackageInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: PackageManager.NameNotFoundException) { -1 }
    }

    fun installedName(ctx: Context, pkg: String): String = try { ctx.packageManager.getPackageInfo(pkg, 0).versionName ?: "" } catch (_: Exception) { "" }

    fun state(ctx: Context, app: StoreApp): State {
        val code = installedCode(ctx, pkg(app))
        if (code < 0) return State.INSTALL
        // what Yogi Store installed last time, if the phone still has that build
        val tag = Store.str("tag_" + app.repo)
        val atCode = Store.str("code_" + app.repo).toLongOrNull()
        if (tag.isNotEmpty() && atCode == code) return if (tag == app.tag) State.OPEN else State.UPDATE
        return if (app.tagNum > code) State.UPDATE else State.OPEN
    }

    /** Remember which release is on the phone (after an install finished). */
    fun remember(ctx: Context, repo: String, tag: String) {
        val code = installedCode(ctx, Store.str("pkg_$repo"))
        if (code >= 0) {
            Store.setStr("tag_$repo", tag)
            Store.setStr("code_$repo", code.toString())
        }
    }
}
