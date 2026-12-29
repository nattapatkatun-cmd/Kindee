package kindee.phone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.edit
import com.google.androidbrowserhelper.trusted.LauncherActivity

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
        super.launchTwa()
    }

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("app", MODE_PRIVATE)
        fun setupSeen(context: Context) = prefs(context).getBoolean("setup", false)
        fun markSetupSeen(context: Context) = prefs(context).edit { putBoolean("setup", true) }
    }
}
