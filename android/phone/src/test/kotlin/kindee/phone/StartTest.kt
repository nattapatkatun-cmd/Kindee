package kindee.phone

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.google.androidbrowserhelper.trusted.ManageDataLauncherActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The real application and first screen, as on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 36])
class StartTest {
    @Test fun theSyncScreenOpens() {
        ActivityScenario.launch(MainActivity::class.java).use { assertEquals(Lifecycle.State.RESUMED, it.state) }
        assertEquals(true, KindeeActivity.setupSeen(ApplicationProvider.getApplicationContext()))
    }

    // The browser helper enables or disables this one on every launch, and Android throws when a
    // component is not in the manifest. Robolectric does not, so opening Kindee here proves nothing.
    @Test fun whatTheBrowserHelperTouchesIsDeclared() {
        val app = ApplicationProvider.getApplicationContext<PhoneApp>()
        app.packageManager.getActivityInfo(ComponentName(app, ManageDataLauncherActivity::class.java), PackageManager.MATCH_DISABLED_COMPONENTS)
    }
}
