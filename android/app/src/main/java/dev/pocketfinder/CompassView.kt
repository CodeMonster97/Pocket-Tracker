package dev.pocketfinder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * The dial shown on the main screen.
 *
 * It is a real magnetic compass: it reads the device orientation sensors while
 * the view is attached (screen visible) and releases them in onDetachedFromWindow.
 * It never touches location, FCM, networking, or the lookup path.
 */
class CompassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), SensorEventListener {

    var onHeadingChanged: ((Float) -> Unit)? = null
    var onSensorState: ((Boolean) -> Unit)? = null

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasGeomagnetic = false
    private var hasReading = false
    private var active = false
    private var listening = false
    private var sensorAvailable = false

    /** Smoothed azimuth in degrees clockwise from north. */
    private var azimuth = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * Sensors run only while the activity is resumed. The activity calls this
     * from onResume/onPause, so nothing is read when the screen is off.
     */
    fun setActive(value: Boolean) {
        active = value
        if (value) startListening() else stopListening()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) startListening()
    }

    override fun onDetachedFromWindow() {
        stopListening()
        super.onDetachedFromWindow()
    }

    private fun startListening() {
        if (listening || isInEditMode || !isAttachedToWindow) return
        val manager = sensorManager
        if (manager == null) {
            sensorAvailable = false
            onSensorState?.invoke(false)
            return
        }
        val rotation = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotation != null) {
            manager.registerListener(this, rotation, SensorManager.SENSOR_DELAY_UI)
            sensorAvailable = true
        } else {
            val accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magnet = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            if (accel != null && magnet != null) {
                manager.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI)
                manager.registerListener(this, magnet, SensorManager.SENSOR_DELAY_UI)
                sensorAvailable = true
            } else {
                sensorAvailable = false
            }
        }
        listening = sensorAvailable
        onSensorState?.invoke(sensorAvailable)
        invalidate()
    }

    private fun stopListening() {
        if (!listening) return
        sensorManager?.unregisterListener(this)
        listening = false
    }

    // -------------------------------------------------------------- sensors

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientation)
                updateAzimuth(Math.toDegrees(orientation[0].toDouble()).toFloat())
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (!hasGravity) {
                    System.arraycopy(event.values, 0, gravity, 0, 3)
                    hasGravity = true
                } else {
                    lowPass(event.values, gravity)
                }
                updateFromAccelMag()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (!hasGeomagnetic) {
                    System.arraycopy(event.values, 0, geomagnetic, 0, 3)
                    hasGeomagnetic = true
                } else {
                    lowPass(event.values, geomagnetic)
                }
                updateFromAccelMag()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun lowPass(input: FloatArray, output: FloatArray) {
        val alpha = 0.18f
        for (i in 0..2) output[i] += alpha * (input[i] - output[i])
    }

    private fun updateFromAccelMag() {
        if (!hasGravity || !hasGeomagnetic) return
        if (SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) {
            SensorManager.getOrientation(rotationMatrix, orientation)
            updateAzimuth(Math.toDegrees(orientation[0].toDouble()).toFloat())
        }
    }

    private fun updateAzimuth(degrees: Float) {
        val target = ((degrees % 360f) + 360f) % 360f
        if (!hasReading) {
            azimuth = target
            hasReading = true
        } else {
            val delta = ((target - azimuth + 540f) % 360f) - 180f
            azimuth = ((azimuth + delta * 0.28f) + 360f) % 360f
        }
        onHeadingChanged?.invoke(azimuth)
        invalidate()
    }

    // ---------------------------------------------------------------- paint

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - dp(6f)

        fill.color = FACE
        canvas.drawCircle(cx, cy, radius, fill)

        stroke.color = BORDER
        stroke.strokeWidth = dp(1.2f)
        canvas.drawCircle(cx, cy, radius, stroke)
        canvas.drawCircle(cx, cy, radius - dp(11f), stroke)

        canvas.save()
        canvas.rotate(-azimuth, cx, cy)
        drawTicks(canvas, cx, cy, radius)
        drawCardinals(canvas, cx, cy, radius)
        drawNeedle(canvas, cx, cy, radius)
        canvas.restore()

        // Fixed heading index at the top of the dial.
        val index = Path().apply {
            moveTo(cx, cy - radius + dp(1f))
            lineTo(cx - dp(7f), cy - radius + dp(13f))
            lineTo(cx + dp(7f), cy - radius + dp(13f))
            close()
        }
        fill.color = ACCENT
        canvas.drawPath(index, fill)
    }

    private fun drawTicks(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val outer = radius - dp(13f)
        for (i in 0 until 72) {
            val cardinal = i % 18 == 0
            val major = i % 6 == 0
            val length = when {
                cardinal -> dp(12f)
                major -> dp(7.5f)
                else -> dp(4f)
            }
            stroke.color = when {
                i == 0 -> NORTH
                cardinal -> MAJOR_TICK
                major -> MID_TICK
                else -> MINOR_TICK
            }
            stroke.strokeWidth = when {
                cardinal -> dp(2.2f)
                major -> dp(1.5f)
                else -> dp(1f)
            }
            canvas.save()
            canvas.rotate(i * 5f, cx, cy)
            canvas.drawLine(cx, cy - outer, cx, cy - outer + length, stroke)
            canvas.restore()
        }
    }

    private fun drawCardinals(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val labels = arrayOf(0f to "N", 90f to "E", 180f to "S", 270f to "W")
        label.textSize = dp(19f)
        val textRadius = radius - dp(47f)
        for ((angle, text) in labels) {
            canvas.save()
            canvas.rotate(angle, cx, cy)
            label.color = if (text == "N") NORTH else INK
            canvas.drawText(text, cx, cy - textRadius + label.textSize * 0.36f, label)
            canvas.restore()
        }
    }

    private fun drawNeedle(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val tip = radius * 0.58f
        val waist = radius * 0.105f
        val halfWidth = radius * 0.078f

        val north = Path().apply {
            moveTo(cx, cy - tip)
            lineTo(cx + halfWidth, cy)
            lineTo(cx, cy - waist)
            lineTo(cx - halfWidth, cy)
            close()
        }
        fill.color = NORTH
        canvas.drawPath(north, fill)

        val south = Path().apply {
            moveTo(cx, cy + tip)
            lineTo(cx + halfWidth, cy)
            lineTo(cx, cy + waist)
            lineTo(cx - halfWidth, cy)
            close()
        }
        fill.color = SOUTH
        canvas.drawPath(south, fill)

        fill.color = FACE
        canvas.drawCircle(cx, cy, dp(8f), fill)
        stroke.color = ACCENT
        stroke.strokeWidth = dp(2f)
        canvas.drawCircle(cx, cy, dp(8f), stroke)
        fill.color = ACCENT
        canvas.drawCircle(cx, cy, dp(2.4f), fill)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        val FACE = Color.parseColor("#0A1728")
        val BORDER = Color.parseColor("#1E3552")
        val INK = Color.parseColor("#EAF2FF")
        val ACCENT = Color.parseColor("#5EEAD4")
        val NORTH = Color.parseColor("#FF6B57")
        val SOUTH = Color.parseColor("#C7D6EA")
        val MAJOR_TICK = Color.parseColor("#9FB8D6")
        val MID_TICK = Color.parseColor("#4C6B90")
        val MINOR_TICK = Color.parseColor("#2A4463")
    }
}
