package com.example.meshchat

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the app from the newest GitHub Release of the same repo that built it.
 * (The repo name is baked into the app by the GitHub build. The repo must be public.)
 */
object Updater {
    @Volatile var latestBuild = 0
        private set
    @Volatile var apkUrl: String? = null
        private set
    @Volatile var status = ""
        private set
    @Volatile var busy = false
        private set

    @Suppress("DEPRECATION")
    fun currentBuild(ctx: Context): Int =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode } catch (e: Exception) { 0 }

    private fun repo(ctx: Context): String? = try {
        val ai = ctx.packageManager.getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA)
        ai.metaData?.getString("repo")?.takeIf { it.contains("/") }
    } catch (e: Exception) { null }

    fun available(ctx: Context) = apkUrl != null && latestBuild > currentBuild(ctx)

    fun check(ctx: Context, done: () -> Unit) {
        val app = ctx.applicationContext
        val repo = repo(app)
        if (repo == null) { status = "Updates only work in builds made by GitHub Actions."; done(); return }
        if (busy) return
        busy = true; status = "Checking…"; done()
        Thread {
            try {
                val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.connectTimeout = 10_000; c.readTimeout = 15_000
                if (c.responseCode != 200) throw Exception("HTTP ${c.responseCode}")
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val n = j.getString("tag_name").substringAfterLast('-').toIntOrNull() ?: 0
                val assets = j.getJSONArray("assets")
                var url: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.getString("name").endsWith(".apk")) url = a.getString("browser_download_url")
                }
                latestBuild = n; apkUrl = url
                status = if (available(app)) "Build $n is ready to install" else "You're up to date"
            } catch (e: Exception) {
                status = "Couldn't check. No internet, or the GitHub repo is private."
            }
            busy = false
            done()
        }.start()
    }

    fun install(ctx: Context, done: () -> Unit) {
        val app = ctx.applicationContext
        val url = apkUrl ?: return
        if (!app.packageManager.canRequestPackageInstalls()) {
            status = "Allow installs from MeshChat, come back, then tap Install again."
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            done(); return
        }
        if (busy) return
        busy = true; status = "Downloading…"; done()
        Thread {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                if (c.responseCode != 200) throw Exception("HTTP ${c.responseCode}")
                val installer = app.packageManager.packageInstaller
                val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
                installer.openSession(id).use { s ->
                    s.openWrite("meshchat.apk", 0, c.contentLengthLong).use { out ->
                        c.inputStream.use { it.copyTo(out) }
                        s.fsync(out)
                    }
                    val pi = PendingIntent.getBroadcast(
                        app, id, Intent(app, InstallReceiver::class.java),
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    status = "Downloaded. Tap Install on the screen that appears."
                    s.commit(pi.intentSender)
                }
            } catch (e: Exception) {
                status = "Download failed: ${e.message}"
            }
            busy = false
            done()
        }.start()
    }
}

/** Receives Android's answer from the installer and shows its "Install?" screen. */
class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) { confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(confirm) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> Toast.makeText(c, "Update failed: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown"), Toast.LENGTH_LONG).show()
        }
    }
}
