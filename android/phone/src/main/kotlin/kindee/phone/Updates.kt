package kindee.phone

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class Release(val code: Long, val name: String, val url: String)

/**
 * New versions come from this repository's GitHub releases (.github/workflows/release.yml), tagged
 * phone-v{versionCode}. Android itself refuses an update that is not signed with the installed app's key.
 */
class Updates(private val context: Context) {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val installed get() = context.packageManager.getPackageInfo(context.packageName, 0)
    val version: String get() = installed.versionName.orEmpty()

    /** Found by the last look, if still newer than this app. */
    fun known(): Release? = parse(prefs.getString("latest", null))?.takeIf { it.code > PackageInfoCompat.getLongVersionCode(installed) }

    /** Null without a newer one. `every` keeps the hourly work from asking GitHub each time. */
    suspend fun look(every: Long = 0, now: Long = System.currentTimeMillis(), fetch: suspend () -> String? = ::latest): Release? {
        if (now - prefs.getLong("at", 0) in 0 until every) return known()
        val text = runCatching { fetch() }.getOrNull() ?: return known()
        prefs.edit { putString("latest", text); putLong("at", now) }
        return known()
    }

    /** True once per version. */
    fun isNews(r: Release) = (prefs.getLong("told", 0) < r.code).also { if (it) prefs.edit { putLong("told", r.code) } }

    private suspend fun latest(): String? = withContext(Dispatchers.IO) {
        open("https://api.github.com/repos/nattapatkatun-cmd/Kindee/releases/latest").run {
            try { if (responseCode == 200) inputStream.bufferedReader().readText() else null } finally { disconnect() }
        }
    }

    /** Downloads and hands over to Android, which asks the user; the app is closed when it is done. */
    suspend fun install(r: Release) = withContext(Dispatchers.IO) {
        val apk = File(context.cacheDir, "update.apk")
        val c = open(r.url)
        try {
            check(c.responseCode == 200) { "ดาวน์โหลดไม่ได้ (${c.responseCode})" }
            c.inputStream.use { from -> apk.outputStream().use { from.copyTo(it) } }
        } finally { c.disconnect() }
        val found = context.packageManager.getPackageArchiveInfo(apk.path, 0)
        check(found != null && found.packageName == context.packageName && PackageInfoCompat.getLongVersionCode(found) == r.code) { "ไฟล์ไม่ถูกต้อง" }

        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)   // granted from the second update on
        }
        installer.openSession(installer.createSession(params)).use { session ->
            session.openWrite("app", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
            // Mutable: Android adds the result to it.
            val done = PendingIntent.getBroadcast(context, 0, Intent(context, InstallReceiver::class.java), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(done.intentSender)
        }
        apk.delete()
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "Kindee")
    }

    companion object {
        fun parse(text: String?): Release? = runCatching {
            val o = JSONObject(text!!)
            val code = Regex("phone-v(\\d+)").matchEntire(o.getString("tag_name"))!!.groupValues[1].toLong()
            val files = o.getJSONArray("assets")
            val apk = (0 until files.length()).map(files::getJSONObject).first { it.getString("name").endsWith(".apk") }
            Release(code, o.getString("name"), apk.getString("browser_download_url"))
        }.getOrNull()
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            // Allowed because the user has just pressed the button on this app's screen.
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> (context.applicationContext as? PhoneApp)?.updateError?.value =
                "อัปเดตไม่สำเร็จ: " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        }
    }
}
