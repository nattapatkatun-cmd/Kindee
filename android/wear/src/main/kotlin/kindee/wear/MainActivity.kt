package kindee.wear

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.lifecycle.lifecycleScope
import kindee.shared.googleIdToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handle(intent)
        setContent {
            KindeeWearApp(
                model = model,
                onSignIn = ::signIn,
                // Both optional: refused, there is no shortcut on the watch face or no pulse shown.
                onWorkoutStart = { askPermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS, HEART_RATE_PERMISSION)) },
                toast = ::toast,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        if (intent.action == ACTION_FINISH && model.workout.value != null) model.showFinish.value = true
        intent.getStringExtra(EXTRA_OPEN)?.let { model.open.value = it }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        Notifications.cancelRestOver(this)
        Notifications.cancelReminder(this)
        model.repo.listen()   // a new day may have begun since the app was last open
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    private fun signIn() {
        lifecycleScope.launch {
            try {
                model.repo.signIn(googleIdToken(this@MainActivity))
            } catch (e: CancellationException) {
                throw e
            } catch (e: GetCredentialCancellationException) {
                // The user backed out.
            } catch (e: Exception) {
                toast("เข้าสู่ระบบไม่สำเร็จ: ${e.message}")
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_OPEN = "open"
        const val OPEN_WATER = "water"
        const val OPEN_PROGRAM = "program"
        const val ACTION_FINISH = "kindee.wear.FINISH"
        @Volatile var visible = false
            private set
    }
}
