package kindee.phone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.edit
import androidx.core.net.toUri
import com.google.androidbrowserhelper.trusted.LauncherActivity
import java.util.UUID

/**
 * The launcher icon: Kindee itself, full screen in the browser, with the same storage and sign-in as
 * the website. No address bar as long as the site's /.well-known/assetlinks.json names this app's
 * signing key (android/README.md). The first time, the sync screen comes first.
 */
class KindeeActivity : LauncherActivity() {
    private val setup by lazy { !setupSeen(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (setup && !isFinishing) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
    }

    override fun shouldLaunchImmediately() = !setup

    override fun launchTwa() {
        SyncWorker.now(this)
        WidgetWorker.afterKindee(this)
        super.launchTwa()
    }

    companion object {
        /**
         * Kindee at one of its pages (DEEP_LINKS in index.html). In the hash, not the query: the query
         * belongs to Polar's sign-in, and the offline copy of the site is stored without one.
         */
        fun at(context: Context, page: String): Intent = Intent(context, KindeeActivity::class.java)
            .setData("https://nattapatkatun-cmd.github.io/Kindee/#go=$page".toUri())
            // Never equal to an earlier one: Android would only bring the open Kindee to the front, on whatever page it is.
            .setIdentifier(UUID.randomUUID().toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        private fun prefs(context: Context) = context.getSharedPreferences("app", MODE_PRIVATE)
        fun setupSeen(context: Context) = prefs(context).getBoolean("setup", false)
        fun markSetupSeen(context: Context) = prefs(context).edit { putBoolean("setup", true) }
    }
}
