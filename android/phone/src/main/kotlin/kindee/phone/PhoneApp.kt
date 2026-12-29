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
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

class PhoneApp : Application() {
    val configured get() = FirebaseApp.getApps(this).isNotEmpty()
    val reader by lazy { HealthReader(this) }
    val sync by lazy { Sync(this, reader, ::upload) }
    private val one = Mutex()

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

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhoneApp
        if (!HealthReader.available(app) || BACKGROUND !in app.reader.granted()) return Result.success()
        return if (app.runSync()) Result.success() else Result.retry()
    }

    companion object {
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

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
