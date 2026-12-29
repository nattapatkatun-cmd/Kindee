package kindee.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.roundToInt

val HEART_RATE_PERMISSION: String =
    if (Build.VERSION.SDK_INT >= 36) "android.permission.health.READ_HEART_RATE" else Manifest.permission.BODY_SENSORS

/**
 * The pulse while this is on screen, or null without permission, a reading or skin contact.
 * Only shown, never stored. Reads the sensor directly instead of starting a Health Services
 * exercise: that would end the one another app, such as Samsung Health, is recording.
 */
@Composable
fun rememberHeartRate(): State<Int?> {
    val context = LocalContext.current
    val bpm = remember { mutableStateOf<Int?>(null) }
    // On resume, because the permission dialog pauses the activity.
    LifecycleResumeEffect(Unit) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val ok = event.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW && event.values[0] > 0
                bpm.value = if (ok) event.values[0].roundToInt() else null
            }
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        if (sensor != null && context.checkSelfPermission(HEART_RATE_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }
        onPauseOrDispose {
            sensors.unregisterListener(listener)
            bpm.value = null
        }
    }
    return bpm
}
