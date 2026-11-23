package com.yogi.store

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var col: LinearLayout
    private var apps: List<StoreApp> = emptyList()
    private var loading = false
    private var error = ""
    /** repo → its status button, so progress updates don't rebuild the list */
    private val buttons = HashMap<String, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        window.statusBarColor = C.BG
        window.navigationBarColor = C.BG
        val sv = ScrollView(this)
        sv.setBackgroundColor(C.BG)
        col = vbox()
        col.setPadding(0, dp(28), 0, dp(24))
        sv.addView(col)
        setContentView(sv)
        apps = Gh.cached() ?: emptyList()
        Installer.listener = { refreshButtons() }
        UpdateCheck.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 && !Store.bool("asked_notif", false) &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Store.setBool("asked_notif", true)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        draw()
        load(false)
    }

    override fun onResume() {
        super.onResume()
        // apps may have been installed or removed meanwhile
        for (a in apps) if (Store.str("pending_" + a.repo).isNotEmpty() && Gh.installedCode(this, Gh.pkg(a)) >= 0 &&
            !Installer.busy.containsKey(a.repo)) Gh.remember(this, a.repo, Store.str("pending_" + a.repo))
        if (::col.isInitialized) draw()
    }

    override fun onDestroy() {
        Installer.listener = null
        super.onDestroy()
    }

    private fun load(force: Boolean) {
        if (loading) return
        loading = true
        error = ""
        draw()
        Thread {
            val list = try { Gh.catalog(this, force) } catch (e: Gh.RateLimit) {
                error = "GitHub's hourly limit was reached. Showing the last list; try again later."
                null
            } catch (e: Exception) {
                error = "Couldn't reach GitHub. Check the internet and pull to refresh."
                null
            }
            h.post {
                loading = false
                if (list != null) apps = list
                draw()
            }
        }.start()
    }

    // ===================================================================== screen

    private fun draw() {
        col.removeAllViews()
        buttons.clear()
        val head = hbox()
        head.setPadding(dp(20), dp(4), dp(12), dp(4))
        val tv = vbox()
        tv.addView(label("Yogi Store", 30f, C.TEXT, true))
        tv.addView(label(if (loading) "Checking for updates…" else "${apps.size} apps by ${Gh.user}", 13f, C.SUB))
        head.addView(tv.lin(0, WRAP, 1f))
        head.addView(label("⟳", 26f, C.BLUE, true).apply { setPadding(dp(12), dp(4), dp(12), dp(4)); setOnClickListener { load(true) } })
        head.addView(label("⚙", 24f, C.SUB).apply { setPadding(dp(10), dp(4), dp(10), dp(4)); setOnClickListener { settings() } })
        col.addView(head)

        if (error.isNotEmpty()) col.addView(card(0xFF3A1E24.toInt()).apply { addView(label(error, 14f, C.TEXT)) })
        if (!Installer.canInstall(this)) {
            val c = card(0xFF1D2C47.toInt())
            c.addView(label("One-time step", 13f, C.GOLD, true))
            c.addView(label("Allow Yogi Store to install apps, so it can install and update your Yogi apps.", 14f, C.TEXT).lin(t = dp(4), b = dp(10)))
            c.addView(button("Allow") { Installer.askPermission(this) })
            col.addView(c)
        }

        val updates = apps.filter { Gh.state(this, it) == Gh.State.UPDATE }
        if (updates.isNotEmpty()) {
            val c = card(0xFF16263A.toInt())
            val r = hbox()
            r.addView(label("⬆️  ${updates.size} update" + (if (updates.size > 1) "s" else "") + " ready", 16f, C.TEXT, true).lin(0, WRAP, 1f))
            r.addView(button("Update all") { updateAll(updates) })
            c.addView(r)
            col.addView(c)
        }
        if (apps.isEmpty() && !loading && error.isEmpty()) col.addView(label("No apps found yet.", 15f, C.SUB).apply { setPadding(dp(22), dp(20), dp(22), 0) })

        val sorted = apps.sortedWith(compareBy<StoreApp> { when (Gh.state(this, it)) { Gh.State.UPDATE -> 0; Gh.State.INSTALL -> 2; else -> 1 } })
        var lastGroup = -1
        for (a in sorted) {
            val st = Gh.state(this, a)
            val g = if (st == Gh.State.INSTALL) 1 else 0
            if (g != lastGroup) {
                lastGroup = g
                col.addView(label(if (g == 0) "ON THIS PHONE" else "MORE APPS", 12f, C.SUB, true).apply { setPadding(dp(22), dp(14), dp(22), dp(2)) })
            }
            col.addView(appCard(a, st))
        }
        col.addView(label("New apps appear here by themselves as soon as their first build is on GitHub.", 12f, C.SUB).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(18), dp(24), 0)
        })
    }

    private fun appCard(a: StoreApp, st: Gh.State): View {
        val c = card()
        val r = hbox()
        val icon = ImageView(this)
        icon.background = rounded(C.CARD2, dpf(16f))
        icon.clipToOutline = true
        icon.scaleType = ImageView.ScaleType.CENTER_CROP
        r.addView(icon, LinearLayout.LayoutParams(dp(56), dp(56)))
        val f = Gh.iconFile(this, a)
        if (f.exists()) icon.setImageBitmap(BitmapFactory.decodeFile(f.path))
        Thread {
            val got = Gh.fetchIcon(this, a)
            if (got != null) {
                val b = BitmapFactory.decodeFile(got.path)
                h.post { icon.setImageBitmap(b) }
            }
        }.start()
        val mid = vbox()
        mid.addView(label(a.name, 17f, C.TEXT, true))
        val pkg = Gh.pkg(a)
        val have = Gh.installedName(this, pkg)
        val sub = when (st) {
            Gh.State.UPDATE -> "${a.tag} available" + (if (have.isNotEmpty()) " · you have $have" else "")
            Gh.State.OPEN -> "${a.tag} · up to date"
            Gh.State.INSTALL -> "${a.tag} · ${size(a.size)}"
        }
        mid.addView(label(sub, 12f, if (st == Gh.State.UPDATE) C.GOLD else C.SUB))
        if (a.about.isNotEmpty()) mid.addView(label(a.about, 12f, C.SUB).apply { maxLines = 2 })
        r.addView(mid.lin(0, WRAP, 1f, l = dp(14), r = dp(10)))
        val b = label("", 14f, Color.BLACK, true)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(16), dp(9), dp(16), dp(9))
        styleButton(b, a, st)
        buttons[a.repo] = b
        r.addView(b)
        c.addView(r)
        c.setOnClickListener { details(a) }
        return c
    }

    private fun styleButton(b: TextView, a: StoreApp, st: Gh.State) {
        val busy = Installer.busy[a.repo]
        when {
            busy != null -> { b.text = busy; b.background = rounded(C.CARD2, dpf(16f)); b.setTextColor(C.TEXT); b.setOnClickListener(null) }
            st == Gh.State.OPEN -> { b.text = "Open"; b.background = ripple(C.CARD2, 16f); b.setTextColor(C.BLUE); b.setOnClickListener { Installer.open(this, Gh.pkg(a)) } }
            st == Gh.State.UPDATE -> { b.text = "Update"; b.background = ripple(C.GOLD, 16f); b.setTextColor(Color.BLACK); b.setOnClickListener { get(a) } }
            else -> { b.text = "Install"; b.background = ripple(C.BLUE, 16f); b.setTextColor(Color.BLACK); b.setOnClickListener { get(a) } }
        }
    }

    private fun refreshButtons() {
        var finished = false
        for (a in apps) {
            val b = buttons[a.repo] ?: continue
            val wasBusy = b.text.endsWith("%") || b.text.endsWith("…")
            styleButton(b, a, Gh.state(this, a))
            if (wasBusy && !Installer.busy.containsKey(a.repo)) finished = true
        }
        if (finished) draw()
    }

    private fun get(a: StoreApp) {
        if (!Installer.canInstall(this)) {
            toast("First allow Yogi Store to install apps")
            Installer.askPermission(this)
            return
        }
        Installer.install(this, a) { msg -> toast(msg) }
    }

    private fun updateAll(list: List<StoreApp>) {
        // each app downloads and installs on its own
        if (!Installer.canInstall(this)) { Installer.askPermission(this); return }
        for (a in list) Installer.install(this, a) { msg -> toast(a.name + ": " + msg) }
    }

    private fun details(a: StoreApp) {
        val box = vbox()
        box.setPadding(dp(20), dp(8), dp(20), 0)
        val pkg = Gh.pkg(a)
        box.addView(label("Latest: ${a.tag} · ${size(a.size)}" + (if (a.published.length >= 10) " · " + a.published.take(10) else ""), 13f, C.SUB))
        val have = Gh.installedName(this, pkg)
        if (have.isNotEmpty()) box.addView(label("On this phone: $have", 13f, C.SUB))
        if (a.notes.isNotBlank()) box.addView(label(a.notes.take(1500), 13f, C.TEXT).lin(t = dp(10)))
        val sv = ScrollView(this)
        sv.addView(box)
        val d = AlertDialog.Builder(this).setTitle(a.name).setView(sv)
            .setPositiveButton("Close", null)
            .setNeutralButton("GitHub") { _, _ ->
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${Gh.user}/${a.repo}"))) } catch (_: Exception) {}
            }
        if (Gh.installedCode(this, pkg) >= 0 && pkg != packageName) d.setNegativeButton("Uninstall") { _, _ -> Installer.uninstall(this, pkg) }
        d.show()
    }

    private fun settings() {
        val box = vbox()
        box.setPadding(dp(20), dp(8), dp(20), 0)
        box.addView(label("GitHub account", 13f, C.SUB, true))
        val user = EditText(this).apply { setText(Gh.user); inputType = InputType.TYPE_CLASS_TEXT }
        box.addView(user)
        box.addView(label("Token (optional) — only to include private repos like Yogi TV. Stored on this phone only.", 12f, C.SUB).lin(t = dp(8)))
        val tok = EditText(this).apply {
            setText(Gh.token)
            hint = "github_pat_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(tok)
        box.addView(label("Daily update check", 13f, C.SUB, true).lin(t = dp(10)))
        val row = hbox()
        fun draw() {
            row.removeAllViews()
            row.addView(chip("On", UpdateCheck.on) { Store.setBool("daily", true); draw() })
            row.addView(chip("Off", !UpdateCheck.on) { Store.setBool("daily", false); draw() })
        }
        draw()
        box.addView(row)
        AlertDialog.Builder(this).setTitle("Settings").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val changed = user.text.toString().trim() != Gh.user || tok.text.toString().trim() != Gh.token
                Store.setStr("gh_user", user.text.toString().trim())
                Store.setStr("gh_token", tok.text.toString().trim())
                UpdateCheck.schedule(this)
                if (changed) load(true)
            }
            .setNegativeButton("Cancel", null).show()
    }
}
