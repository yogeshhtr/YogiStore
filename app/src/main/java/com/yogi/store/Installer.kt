package com.yogi.store

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads an APK and hands it to Android's installer. */
object Installer {
    private val main = Handler(Looper.getMainLooper())

    /** repo → progress text while busy */
    val busy = HashMap<String, String>()
    var listener: (() -> Unit)? = null
    private fun changed() = main.post { listener?.invoke() }

    fun canInstall(ctx: Context): Boolean = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun askPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) try {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    fun install(ctx: Context, app: StoreApp, onError: (String) -> Unit) {
        if (busy.containsKey(app.repo)) return
        busy[app.repo] = "Starting…"
        changed()
        Thread {
            try {
                val apk = download(ctx, app)
                // learn the package name from the file itself (covers apps whose build.gradle we couldn't read)
                ctx.packageManager.getPackageArchiveInfo(apk.path, 0)?.packageName?.let { Store.setStr("pkg_" + app.repo, it) }
                busy[app.repo] = "Installing…"
                changed()
                Store.setStr("pending_" + app.repo, app.tag)
                session(ctx, app, apk)
            } catch (e: Exception) {
                busy.remove(app.repo)
                changed()
                main.post { onError(e.message ?: "Download failed") }
            }
        }.start()
    }

    private fun download(ctx: Context, app: StoreApp): File {
        val dir = File(ctx.cacheDir, "apk").also { it.mkdirs() }
        val f = File(dir, app.repo + ".apk")
        val useApi = Gh.token.isNotEmpty() && app.assetApi.isNotEmpty()
        var url = if (useApi) app.assetApi else app.apkUrl
        var c = URL(url).openConnection() as HttpURLConnection
        var hops = 0
        while (true) {
            if (hops > 0) c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "YogiStore")
            if (useApi && hops == 0) {
                c.setRequestProperty("Accept", "application/octet-stream")
                c.setRequestProperty("Authorization", "Bearer " + Gh.token)
            }
            val code = c.responseCode
            if (code in 300..399 && hops < 5) {
                url = c.getHeaderField("Location") ?: break
                c.disconnect()
                hops++
                continue
            }
            if (code !in 200..299) throw java.io.IOException("Download failed (HTTP $code)")
            break
        }
        val total = c.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it > 0 } ?: app.size
        c.inputStream.use { inp ->
            f.outputStream().buffered(1 shl 16).use { out ->
                val buf = ByteArray(1 shl 16)
                var done = 0L
                var last = 0L
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (done - last > 256 * 1024) {
                        last = done
                        busy[app.repo] = if (total > 0) "${done * 100 / total}%" else size(done)
                        changed()
                    }
                }
            }
        }
        c.disconnect()
        return f
    }

    private fun session(ctx: Context, app: StoreApp, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setSize(apk.length())
        val pkg = Store.str("pkg_" + app.repo)
        if (pkg.isNotEmpty()) params.setAppPackageName(pkg)
        // Android 12+: updates of apps Yogi Store installed go through without the extra tap
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { inp ->
                s.openWrite("app.apk", 0, apk.length()).use { out ->
                    inp.copyTo(out, 1 shl 16)
                    s.fsync(out)
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val cb = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java).putExtra("repo", app.repo), flags)
            s.commit(cb.intentSender)
        }
    }

    fun done(ctx: Context, repo: String, ok: Boolean, msg: String) {
        busy.remove(repo)
        if (ok) {
            val tag = Store.str("pending_$repo")
            if (tag.isNotEmpty()) Gh.remember(ctx, repo, tag)
            File(File(ctx.cacheDir, "apk"), "$repo.apk").delete()
        }
        changed()
        if (!ok && msg.isNotEmpty()) main.post { ctx.toast(msg) }
    }

    fun open(ctx: Context, pkg: String) {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) ctx.toast("This app has no screen to open") else ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun uninstall(ctx: Context, pkg: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }
}

/** Android tells us how an install went (or that it needs the user to tap Install). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        Store.init(ctx)
        val repo = i.getStringExtra("repo") ?: return
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) try { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            }
            PackageInstaller.STATUS_SUCCESS -> Installer.done(ctx, repo, true, "")
            PackageInstaller.STATUS_FAILURE_ABORTED -> Installer.done(ctx, repo, false, "")
            else -> Installer.done(ctx, repo, false, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.let { "Install failed: $it" }
                ?: "Install failed")
        }
    }
}
