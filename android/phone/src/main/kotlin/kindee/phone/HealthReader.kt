package kindee.phone

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.permission.HealthPermission.Companion.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.ZoneId
import kindee.core.HeartSample
import kindee.core.Reading
import kindee.core.SleepSession
import kindee.core.Span
import kindee.core.Stage
import kindee.core.Weighing
import kindee.core.appDay
import kotlin.math.roundToInt
import kotlin.reflect.KClass

val WEIGHT = HealthPermission.getReadPermission(WeightRecord::class)
/** All three are needed: without sleep and exercise a resting heart rate cannot be told apart. */
val HEART = setOf(HeartRateRecord::class, SleepSessionRecord::class, ExerciseSessionRecord::class)
    .map { HealthPermission.getReadPermission(it) }.toSet()
/** Only for the reminder about steps, and only asked for with it. */
val STEPS = HealthPermission.getReadPermission(StepsRecord::class)
/** Extras: each works without the others, and everything else works without them. */
val OXYGEN = HealthPermission.getReadPermission(OxygenSaturationRecord::class)
val VO2_MAX = HealthPermission.getReadPermission(Vo2MaxRecord::class)
val SKIN = HealthPermission.getReadPermission(SkinTemperatureRecord::class)
val VITALS = setOf(OXYGEN, VO2_MAX, SKIN)
const val BACKGROUND = PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

/** What the sync needs from Health Connect; replaced in tests. */
interface HealthSource {
    suspend fun granted(): Set<String>
    suspend fun weighings(from: Instant, to: Instant): List<Weighing>
    suspend fun heart(from: Instant, to: Instant): List<HeartSample>
    suspend fun sleep(from: Instant, to: Instant): List<SleepSession>
    suspend fun exercise(from: Instant, to: Instant): List<Span>
    suspend fun oxygen(from: Instant, to: Instant): List<Reading>
    suspend fun vo2Max(from: Instant, to: Instant): List<Reading>
    suspend fun skin(from: Instant, to: Instant): List<Reading>
}

class HealthReader(context: Context) : HealthSource {
    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    override suspend fun granted() = client.permissionController.getGrantedPermissions()

    fun wanted(): Set<String> {
        val background = client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)
        return HEART + WEIGHT + if (background == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) setOf(BACKGROUND) else emptySet()
    }

    /** What this phone can read of the extras. */
    fun extras() =
        if (client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) VITALS
        else VITALS - SKIN

    override suspend fun weighings(from: Instant, to: Instant) = read(WeightRecord::class, from, to)
        .map { Weighing((it.weight.inKilograms * 100).roundToInt() / 100.0, it.time.toEpochMilli(), it.metadata.dataOrigin.packageName) }

    // One app only: two devices worn together would be averaged into something neither measured.
    override suspend fun heart(from: Instant, to: Instant) = read(HeartRateRecord::class, from, to, setOf(DataOrigin(SAMSUNG_HEALTH)))
        .flatMap { r -> r.samples.map { HeartSample(it.time.toEpochMilli(), it.beatsPerMinute.toInt()) } }

    override suspend fun sleep(from: Instant, to: Instant) = read(SleepSessionRecord::class, from, to, setOf(DataOrigin(SAMSUNG_HEALTH)))
        .map { r -> SleepSession(Span(r.startTime.toEpochMilli(), r.endTime.toEpochMilli()), r.stages.map { stage(it.stage) to Span(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) }) }

    private fun stage(type: Int) = when (type) {
        SleepSessionRecord.STAGE_TYPE_DEEP -> Stage.DEEP
        SleepSessionRecord.STAGE_TYPE_REM -> Stage.REM
        SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED, SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> Stage.AWAKE
        else -> Stage.LIGHT
    }

    override suspend fun exercise(from: Instant, to: Instant) = read(ExerciseSessionRecord::class, from, to)
        .map { Span(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) }

    // From the watch only, like the heart rate: another device would shift the trend.
    override suspend fun oxygen(from: Instant, to: Instant) = read(OxygenSaturationRecord::class, from, to, setOf(DataOrigin(SAMSUNG_HEALTH)))
        .map { Reading(it.time.toEpochMilli(), it.percentage.value) }

    override suspend fun vo2Max(from: Instant, to: Instant) = read(Vo2MaxRecord::class, from, to, setOf(DataOrigin(SAMSUNG_HEALTH)))
        .map { Reading(it.time.toEpochMilli(), it.vo2MillilitersPerMinuteKilogram) }

    override suspend fun skin(from: Instant, to: Instant) = read(SkinTemperatureRecord::class, from, to, setOf(DataOrigin(SAMSUNG_HEALTH)))
        .flatMap { r -> r.deltas.map { Reading(it.time.toEpochMilli(), it.delta.inCelsius) } }

    /** Today's steps so far and an average day of the last week, both from Samsung Health. Never uploaded. */
    suspend fun steps(now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Pair<Int, Int>? {
        if (STEPS !in granted()) return null
        val today = appDay(now, zone)
        suspend fun count(back: Long): Int? {
            val from = today.minusDays(back).atTime(4, 0).atZone(zone).toInstant()
            val to = if (back == 0L) Instant.ofEpochMilli(now) else today.minusDays(back - 1).atTime(4, 0).atZone(zone).toInstant()
            return client.aggregate(AggregateRequest(setOf(StepsRecord.COUNT_TOTAL), TimeRangeFilter.between(from, to), setOf(DataOrigin(SAMSUNG_HEALTH))))[StepsRecord.COUNT_TOTAL]?.toInt()
        }
        val week = (1L..7L).mapNotNull { count(it) }
        if (week.size < 4) return null
        return (count(0) ?: return null) to week.average().roundToInt()
    }

    private suspend fun <T : Record> read(type: KClass<T>, from: Instant, to: Instant, apps: Set<DataOrigin> = emptySet()): List<T> {
        val all = mutableListOf<T>()
        var page: String? = null
        do {
            val r = client.readRecords(ReadRecordsRequest(type, TimeRangeFilter.between(from, to), apps, pageToken = page))
            all += r.records
            page = r.pageToken
        } while (!page.isNullOrEmpty())
        return all
    }

    companion object {
        const val SAMSUNG_HEALTH = "com.sec.android.app.shealth"
        fun available(context: Context) = HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE
    }
}
