package kindee.phone

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kindee.core.Rule
import kindee.shared.googleIdToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class MainActivity : ComponentActivity() {
    private val app get() = application as PhoneApp
    private var state by mutableStateOf(ScreenState())
    private var asked = false
    private val ask = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        KindeeActivity.markSetupSeen(this)
        setContent {
            val failed by app.updateError.collectAsStateWithLifecycle()
            PhoneScreen(
                state.copy(updateError = failed),
                onSignIn = ::signIn,
                onSignOut = { FirebaseAuth.getInstance().signOut(); app.sync.forget(); app.alerts.forget(); app.drinks.forget(); app.today.forget(); WidgetWorker.redraw(this); refresh() },
                onAllow = ::allow,
                onSync = ::refresh,
                onScale = { app.sync.scale = it; refresh() },
                onOpen = { startActivity(Intent(this, KindeeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                scaleName = ::appName,
                onNotify = ::allowNotifications,
                onRule = ::turn,
                onTime = ::pickTime,
                onUpdate = ::update,
                onTest = app.alerts::showTest,
            )
        }
    }

    // Also on the way back from Health Connect's settings.
    override fun onStart() {
        super.onStart()
        refresh()
    }

    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok && askedNotify) openNotificationSettings()
        askedNotify = true
        refresh()
    }
    private var askedNotify = false
    private var updating = false

    private fun allowNotifications() = askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    private fun openNotificationSettings() =
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))

    private fun turn(rule: Rule, on: Boolean) {
        app.alerts.turn(rule, on)
        state = state.copy(reminders = app.alerts.settings())
        if (rule == Rule.STEPS && on && STEPS !in state.granted && state.available) ask.launch(setOf(STEPS))
    }

    private fun pickTime(rule: Rule) {
        val now = app.alerts.settings().first { it.rule == rule }.minute ?: return
        TimePickerDialog(this, { _, h, m ->
            app.alerts.move(rule, h * 60 + m)
            state = state.copy(reminders = app.alerts.settings())
        }, now / 60, now % 60, true).show()
    }

    private fun update() {
        val release = state.update ?: return
        if (!packageManager.canRequestPackageInstalls()) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()))
            return
        }
        if (updating) return
        updating = true
        app.updateError.value = null
        state = state.copy(updating = true)
        lifecycleScope.launch {
            try {
                app.updates.install(release)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.updateError.value = "อัปเดตไม่สำเร็จ: ${e.message}"
            } finally {
                updating = false
                state = state.copy(updating = false)
            }
        }
    }

    private fun refresh() {
        lifecycleScope.launch {
            val available = HealthReader.available(this@MainActivity)
            val signedIn = app.configured && FirebaseAuth.getInstance().currentUser != null
            val granted = if (available) runCatching { app.reader.granted() }.getOrDefault(emptySet()) else emptySet()
            val wanted = if (available) app.reader.wanted() else emptySet()
            val ready = signedIn && granted.any { it in HEART || it == WEIGHT }
            state = ScreenState(app.configured, available, signedIn, granted, wanted, app.sync.report(), busy = ready,
                canNotify = app.alerts.allowed(), reminders = app.alerts.settings(), version = app.updates.version, update = app.updates.known(), updating = updating,
                extras = if (available) app.reader.extras() else emptySet())
            launch { app.updates.look().let { state = state.copy(update = it) } }
            if (signedIn) {
                SyncWorker.schedule(this@MainActivity)
                app.alerts.arm()
                WidgetWorker.read(this@MainActivity)
            }
            if (ready) {
                app.runSync()
                state = state.copy(report = app.sync.report(), busy = false)
            }
        }
    }

    /** After two refusals the system shows nothing, so the second time goes to the settings. */
    private fun allow() {
        if (asked) startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) else ask.launch(state.wanted + state.extras)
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
