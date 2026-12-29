package kindee.phone

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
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
}
