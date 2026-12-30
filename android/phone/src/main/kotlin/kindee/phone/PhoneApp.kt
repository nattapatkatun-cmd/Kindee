package kindee.phone

import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kindee.core.parseNotifyPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

class PhoneApp : Application() {
    val configured get() = FirebaseApp.getApps(this).isNotEmpty()
    val reader by lazy { HealthReader(this) }
    val sync by lazy { Sync(this, reader, ::upload) }
    val alerts by lazy { Alerts(this) }
    val drinks by lazy { Drinks(this) }
    val today by lazy { TodayStore(this) }
    val updates by lazy { Updates(this) }
    val updateError = MutableStateFlow<String?>(null)
    private val one = Mutex()
    private val reminding = Mutex()
    private val drinking = Mutex()
    val uid get() = if (configured) FirebaseAuth.getInstance().currentUser?.uid else null

    /** Sends the water logged on this phone. False when it should be tried again later. */
    suspend fun sendDrinks(): Boolean = drinking.withLock {
        val uid = uid ?: return true
        try {
            drinks.send { e -> withTimeout(20_000) { FirebaseFirestore.getInstance().document("users/$uid/waterEvents/${e.id}").set(e.toDoc()).await() } }
            true
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Kindee", "drinks", e)
            "PERMISSION_DENIED" in e.message.orEmpty()
        }
    }

    /** False when it should be tried again later. */
    suspend fun remind(): Boolean = reminding.withLock {
        val uid = uid ?: return true
        val began = System.currentTimeMillis()
        try {
            withTimeout(60_000) {
                alerts.check(FirestoreCloud(uid), began, steps = { runCatching { reader.steps() }.getOrNull() }) { if (uid == this@PhoneApp.uid) today.save(it, began) }
            }
            true
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Kindee", "reminders", e)
            "PERMISSION_DENIED" in e.message.orEmpty()
        }
    }

    /** Reads today for the widget, unless there is none or `maxAge` ms have not passed. False when it should be tried again later. */
    suspend fun readToday(maxAge: Long): Boolean {
        val uid = uid ?: return true
        val began = System.currentTimeMillis()
        if (!KindeeWidget.placed(this) || today.isFresh(began, maxAge)) return true
        return try {
            withTimeout(60_000) {
                val cloud = FirestoreCloud(uid)
                val facts = loadEaten(cloud, parseNotifyPlan(cloud.setting("notifyPlan")), began, ZoneId.systemDefault()).first
                if (uid == this@PhoneApp.uid) today.save(facts, began)
            }
            true
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Kindee", "widget", e)
            "PERMISSION_DENIED" in e.message.orEmpty()
        }
    }

    private suspend fun upload(date: String, doc: Map<String, Any>) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: error("ยังไม่ได้เข้าสู่ระบบ")
        // Merged: the web app keeps a field of its own here (WATCH.md).
        withTimeout(20_000) {
            FirebaseFirestore.getInstance().document("users/$uid/healthDays/$date").set(doc, SetOptions.merge()).await()
        }
    }

    /** False when it should be tried again later. */
    suspend fun runSync(): Boolean = one.withLock {
        if (!configured || FirebaseAuth.getInstance().currentUser == null || !HealthReader.available(this)) return true
        try {
            sync.run()
            true
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            sync.failed("ส่งข้อมูลไม่ได้ เช็กอินเทอร์เน็ต")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sync.failed(if ("PERMISSION_DENIED" in e.message.orEmpty()) "บัญชีนี้ยังไม่ได้รับอนุญาตให้ใช้กินดี" else "ซิงค์ไม่สำเร็จ: ${e.message}")
            false
        }
    }
}

internal val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhoneApp
        app.updates.look(every = 12 * 60 * 60 * 1000L)?.let { if (app.updates.isNews(it)) app.alerts.showUpdate(it.name) }
        val drunk = app.sendDrinks()   // before the reminders, which count them
        val synced = !HealthReader.available(app) || BACKGROUND !in app.reader.granted() || app.runSync()
        // After the sync, for what it has just brought. This also sets the alarm again after a restart.
        val reminded = app.remind()
        // Usually read by the reminders just now, which makes this nothing.
        val seen = app.readToday(maxAge = 10 * 60 * 1000L)
        KindeeWidget.redraw(app)
        return if (drunk && synced && reminded && seen) Result.success() else Result.retry()
    }

    companion object {
        /** Kindee was opened. A worker, because the browser is in front by then, not this app. */
        fun now(context: Context) {
            val work = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online).build()
            WorkManager.getInstance(context).enqueueUniqueWork("opened", ExistingWorkPolicy.KEEP, work)
        }

        fun schedule(context: Context) {
            val work = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS)
                .setConstraints(online)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("health", ExistingPeriodicWorkPolicy.KEEP, work)
        }
    }
}
