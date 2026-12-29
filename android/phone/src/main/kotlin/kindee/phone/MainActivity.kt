package kindee.phone

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kindee.shared.googleIdToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

private const val WEB_APP = "https://nattapatkatun-cmd.github.io/Kindee/"

class MainActivity : ComponentActivity() {
    private val app get() = application as PhoneApp
    private var state by mutableStateOf(ScreenState())
    private var asked = false
    private val ask = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PhoneScreen(
                state,
                onSignIn = ::signIn,
                onSignOut = { FirebaseAuth.getInstance().signOut(); app.sync.forget(); refresh() },
                onAllow = ::allow,
                onSync = ::refresh,
                onScale = { app.sync.scale = it; refresh() },
                onOpen = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(WEB_APP))) },
                scaleName = ::appName,
            )
        }
    }

    // Also on the way back from Health Connect's settings.
    override fun onStart() {
        super.onStart()
        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            val available = HealthReader.available(this@MainActivity)
            val signedIn = app.configured && FirebaseAuth.getInstance().currentUser != null
            val granted = if (available) runCatching { app.reader.granted() }.getOrDefault(emptySet()) else emptySet()
            val wanted = if (available) app.reader.wanted() else emptySet()
            val ready = signedIn && granted.any { it != BACKGROUND }
            state = ScreenState(app.configured, available, signedIn, granted, wanted, app.sync.report(), busy = ready)
            if (ready) {
                SyncWorker.schedule(this@MainActivity)
                app.runSync()
                state = state.copy(report = app.sync.report(), busy = false)
            }
        }
    }

    /** After two refusals the system shows nothing, so the second time goes to the settings. */
    private fun allow() {
        if (asked) startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) else ask.launch(state.wanted)
        asked = true
    }

    private fun signIn() {
        lifecycleScope.launch {
            try {
                val token = googleIdToken(this@MainActivity)
                FirebaseAuth.getInstance().signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GetCredentialCancellationException) {
                // The user backed out.
            } catch (e: Exception) {
                state = state.copy(report = state.report.copy(error = "เข้าสู่ระบบไม่สำเร็จ: ${e.message}"))
            }
        }
    }

    private fun appName(id: String): String =
        runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(id, 0)).toString() }.getOrDefault(id)
}
