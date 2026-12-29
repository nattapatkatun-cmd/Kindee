package kindee.wear

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import java.util.concurrent.TimeUnit
import kindee.core.WatchPlan
import kindee.core.WaterEvent
import kindee.core.appDay
import kindee.core.parsePlan
import kindee.core.waterTotal
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

data class CloudState(
    val configured: Boolean = true,
    val signedIn: Boolean = false,
    val planLoaded: Boolean = false,
    val plan: WatchPlan? = null,
    val drinks: List<WaterEvent> = emptyList(),
    val waterBefore: Int = 0,
    val drinksLoaded: Boolean = false,
    val beforeLoaded: Boolean = false,
    val error: String? = null,
) {
    val waterLoaded: Boolean get() = drinksLoaded && beforeLoaded
    val waterMl: Int get() = waterTotal(drinks, waterBefore)
}

/** Firestore under users/{uid}. The document shapes are in WATCH.md. */
class Repo(private val context: Context) {
    // No google-services.json was bundled: say so on screen instead of crashing.
    private val configured = FirebaseApp.getApps(context).isNotEmpty()
    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }

    private val _state = MutableStateFlow(CloudState(configured = configured))
    val state: StateFlow<CloudState> = _state

    private var listeners = emptyList<ListenerRegistration>()
    private var listeningTo: Pair<String, String>? = null

    init {
        if (configured) auth.addAuthStateListener { listen() }
        // Keeps the tile showing what the app shows. The first value is only the starting state.
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            state.map { listOf(it.signedIn, it.waterLoaded, it.waterMl, it.plan?.waterGoalMl) }
                .distinctUntilChanged().drop(1).collect { WaterTile.refresh(context) }
        }
    }

    private fun user() = db.collection("users").document(auth.currentUser!!.uid)

    /** Safe to call often: only re-subscribes when the user or the app's day has changed. */
    fun listen() {
        if (!configured) return
        val uid = auth.currentUser?.uid
        val today = appDay(System.currentTimeMillis()).toString()
        val key = uid?.let { it to today }
        if (key == listeningTo && key != null) return
        listeners.forEach { it.remove() }
        listeners = emptyList()
        listeningTo = key
        if (uid == null) {
            _state.value = CloudState()
            return
        }
        _state.update { it.copy(signedIn = true, drinks = emptyList(), waterBefore = 0, drinksLoaded = false, beforeLoaded = false, error = null) }
        val settings = user().collection("settings")
        listeners = listOf(
            settings.document("watchPlan").addSnapshotListener { doc, e ->
                if (e != null) return@addSnapshotListener failed(e)
                _state.update { it.copy(planLoaded = true, plan = parsePlan(doc?.getString("v"))) }
            },
            settings.document("waterLog").addSnapshotListener { doc, e ->
                if (e != null) return@addSnapshotListener failed(e)
                val before = runCatching { JSONObject(doc?.getString("v") ?: "{}").optInt(today, 0) }.getOrDefault(0)
                _state.update { it.copy(waterBefore = before, beforeLoaded = true) }
            },
            user().collection("waterEvents").whereEqualTo("date", today).addSnapshotListener { snap, e ->
                if (e != null) return@addSnapshotListener failed(e)
                val drinks = snap?.documents.orEmpty().mapNotNull { d -> d.data?.let(WaterEvent::fromDoc) }
                _state.update { it.copy(drinks = drinks, drinksLoaded = true) }
            },
        )
    }

    private fun failed(e: FirebaseFirestoreException) {
        listeningTo = null   // a failed listener is dead; the next listen() starts again
        val text = if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
            "บัญชีนี้ยังไม่ได้รับอนุญาตให้ใช้กินดี"
        } else {
            "โหลดข้อมูลไม่สำเร็จ (${e.code})"
        }
        _state.update { it.copy(error = text) }
    }

    suspend fun signIn(googleIdToken: String) {
        auth.signInWithCredential(GoogleAuthProvider.getCredential(googleIdToken, null)).await()
    }

    fun signOut() = auth.signOut()

    // Writes are not awaited: Firestore stores them on the watch at once, shows them through the
    // listeners, and sends them when there is a connection.
    fun addWater(ml: Int): WaterEvent {
        val suffix = Random.nextInt(0x1000000).toString(16).padStart(6, '0')
        val e = WaterEvent.drink(ml, System.currentTimeMillis(), suffix)
        listen()   // the day may have changed since the app was opened
        user().collection("waterEvents").document(e.id).set(e.toDoc())
        SyncWorker.schedule(context)
        return e
    }

    /** For the tile, whose process may end right after: returns once the drink is on disk and counted. */
    suspend fun addWaterAndWait(ml: Int) {
        val e = addWater(ml)
        isStored(user().collection("waterEvents").document(e.id))
        withTimeoutOrNull(1_000) { state.first { s -> s.drinks.any { it.id == e.id } } }
    }

    fun undoWater(): WaterEvent? {
        val last = _state.value.drinks.maxByOrNull { it.at } ?: return null
        user().collection("waterEvents").document(last.id).delete()
        SyncWorker.schedule(context)
        return last
    }

    /** Returns true once the session is stored on the watch; uploading may come later. */
    suspend fun saveSession(session: Map<String, Any?>): Boolean {
        if (!configured || auth.currentUser == null) return false
        val doc = user().collection("watchSessions").document(session["id"].toString())
        doc.set(session)
        val stored = isStored(doc)
        SyncWorker.schedule(context)
        return stored
    }

    // Runs after the write above in Firestore's own queue, so finding it means it is on disk.
    private suspend fun isStored(doc: DocumentReference): Boolean = withTimeoutOrNull(5_000) {
        runCatching { doc.get(Source.CACHE).await().exists() }.getOrDefault(false)
    } ?: false
}

/**
 * Sends what was logged without a connection, even if the app is never opened again: Firestore
 * keeps pending writes on disk but only sends them while the app's process is running.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (FirebaseApp.getApps(applicationContext).isEmpty()) return Result.success()
        val sent = withTimeoutOrNull(60_000) {
            runCatching { FirebaseFirestore.getInstance().waitForPendingWrites().await() }.isSuccess
        }
        return if (sent == true) Result.success() else Result.retry()
    }

    companion object {
        fun schedule(context: Context) {
            val work = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, work)
        }
    }
}
