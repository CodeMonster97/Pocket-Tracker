package dev.pocketfinder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.View
import kotlin.math.exp
import kotlin.math.min

/**
 * Full-screen compass dial.
 *
 * It is a real magnetic compass: it reads the device orientation sensors while
 * the activity is resumed and releases them in onPause/onDetachedFromWindow.
 * It never touches location, FCM, networking, or the lookup path.
 *
 * Performance notes: the sensor listener is registered at the game rate
 * (about 50 Hz) so the needle moves fluidly; smoothing is time-based, so it
 * behaves the same on devices with different sensor rates; and onDraw reuses
 * preallocated paths, rect and cached heading text so a frame allocates
 * nothing on the heap.
 */
class CompassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), SensorEventListener {

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val dialInset = 2f * resources.displayMetrics.density

    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasGeomagnetic = false
    private var hasReading = false
    private var active = false
    private var listening = false
    private var sensorChecked = false
    private var sensorAvailable = false
    private var lastAccelNs = 0L
    private var lastMagNs = 0L
    private var lastAzimuthNs = 0L

    /** Smoothed azimuth in degrees clockwise from north. */
    private var azimuth = 0f
    private var headingDeg = 0
    private var headingDir = "N"
    private var headingText = "N · 0°"

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }

    // Reused every frame so onDraw does not allocate.
    private val indexPath = Path()
    private val northPath = Path()
    private val southPath = Path()
    private val pillRect = RectF()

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
        sensorChecked = true
        if (manager == null) {
            sensorAvailable = false
            invalidate()
            return
        }
        val rotation = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotation != null && register(rotation)) {
            sensorAvailable = true
            listening = true
        } else {
            val accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magnet = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            if (accel != null && magnet != null && register(accel) && register(magnet)) {
                sensorAvailable = true
                listening = true
            } else {
                manager.unregisterListener(this)
                sensorAvailable = false
                listening = false
            }
        }
        invalidate()
    }

    /** Register at the smooth game rate, falling back to the UI rate if refused. */
    private fun register(sensor: Sensor): Boolean {
        val manager = sensorManager ?: return false
        if (manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)) return true
        return manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    private fun stopListening() {
        if (listening) {
            sensorManager?.unregisterListener(this)
            listening = false
        }
        // Drop stale filter state so the next resume snaps to the real heading
        // instead of easing from an old one.
        hasGravity = false
        hasGeomagnetic = false
        hasReading = false
        lastAccelNs = 0L
        lastMagNs = 0L
        lastAzimuthNs = 0L
    }

    // -------------------------------------------------------------- sensors

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientation)
                updateAzimuth(Math.toDegrees(orientation[0].toDouble()).toFloat(), event.timestamp)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (!hasGravity) {
                    System.arraycopy(event.values, 0, gravity, 0, 3)
                    hasGravity = true
                    lastAccelNs = event.timestamp
                } else {
                    val dt = dtMs(event.timestamp, lastAccelNs)
                    lastAccelNs = event.timestamp
                    lowPass(event.values, gravity, dt)
                }
                updateFromAccelMag(event.timestamp)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (!hasGeomagnetic) {
                    System.arraycopy(event.values, 0, geomagnetic, 0, 3)
                    hasGeomagnetic = true
                    lastMagNs = event.timestamp
                } else {
                    val dt = dtMs(event.timestamp, lastMagNs)
                    lastMagNs = event.timestamp
                    lowPass(event.values, geomagnetic, dt)
                }
                updateFromAccelMag(event.timestamp)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Elapsed time between samples, clamped against clock jumps. */
    private fun dtMs(nowNs: Long, lastNs: Long): Float =
        ((nowNs - lastNs) / 1_000_000f).coerceIn(4f, 250f)

    private fun lowPass(input: FloatArray, output: FloatArray, dtMs: Float) {
        val alpha = 1f - exp(-dtMs / LOW_PASS_TAU_MS)
        for (i in 0..2) output[i] += alpha * (input[i] - output[i])
    }

    private fun updateFromAccelMag(timestampNs: Long) {
        if (!hasGravity || !hasGeomagnetic) return
        if (SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) {
            SensorManager.getOrientation(rotationMatrix, orientation)
            updateAzimuth(Math.toDegrees(orientation[0].toDouble()).toFloat(), timestampNs)
        }
    }

    private fun updateAzimuth(degrees: Float, timestampNs: Long) {
        val target = ((degrees % 360f) + 360f) % 360f
        if (!hasReading) {
            azimuth = target
            hasReading = true
            lastAzimuthNs = timestampNs
        } else {
            val dt = dtMs(timestampNs, lastAzimuthNs)
            lastAzimuthNs = timestampNs
            // Time-based exponential smoothing: same feel at 15 Hz or 50 Hz.
            val alpha = (1f - exp(-dt / AZIMUTH_TAU_MS)).coerceIn(0.05f, 1f)
            val delta = ((target - azimuth + 540f) % 360f) - 180f
            azimuth = ((azimuth + delta * alpha) + 360f) % 360f
        }
        val rounded = ((azimuth + 0.5f).toInt() % 360 + 360) % 360
        if (rounded != headingDeg) {
            headingDeg = rounded
            headingDir = directionFor(rounded)
            headingText = "$headingDir · $rounded°"
        }
        invalidate()
    }

    private fun directionFor(deg: Int): String = when {
        deg >= 338 || deg < 23 -> "N"
        deg < 68 -> "NE"
        deg < 113 -> "E"
        deg < 158 -> "SE"
        deg < 203 -> "S"
        deg < 248 -> "SW"
        deg < 293 -> "W"
        else -> "NW"
    }

    // ---------------------------------------------------------------- paint

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // Dial takes 36% of the shorter screen side (72% diameter), leaving
        // clear space around it in every orientation and on tablets.
        val radius = min(width, height) * 0.36f - dialInset
        if (radius <= 0f) return

        // Everything scales with the dial radius, so it stays proportional in
        // portrait, landscape, and on tablets. 160 units == the reference radius.
        val unit = radius / 160f

        fill.color = FACE
        canvas.drawCircle(cx, cy, radius, fill)

        stroke.color = BORDER
        stroke.strokeWidth = 1.4f * unit
        canvas.drawCircle(cx, cy, radius, stroke)
        canvas.drawCircle(cx, cy, radius - 11f * unit, stroke)

        canvas.save()
        canvas.rotate(-azimuth, cx, cy)
        drawTicks(canvas, cx, cy, radius, unit)
        drawCardinals(canvas, cx, cy, radius, unit)
        drawNeedle(canvas, cx, cy, radius)
        canvas.restore()

        // Fixed heading index at the top of the dial.
        indexPath.reset()
        indexPath.moveTo(cx, cy - radius + 1f * unit)
        indexPath.lineTo(cx - 7f * unit, cy - radius + 12f * unit)
        indexPath.lineTo(cx + 7f * unit, cy - radius + 12f * unit)
        indexPath.close()
        fill.color = ACCENT
        canvas.drawPath(indexPath, fill)

        drawHeadingPill(canvas, cx, cy, unit)
    }

    private fun drawTicks(canvas: Canvas, cx: Float, cy: Float, radius: Float, unit: Float) {
        val outer = radius - 13f * unit
        for (i in 0 until 72) {
            val cardinal = i % 18 == 0
            val major = i % 6 == 0
            val length = when {
                cardinal -> 12f * unit
                major -> 7.5f * unit
                else -> 4f * unit
            }
            stroke.color = when {
                i == 0 -> NORTH
                cardinal -> MAJOR_TICK
                major -> MID_TICK
                else -> MINOR_TICK
            }
            stroke.strokeWidth = when {
                cardinal -> 2.2f * unit
                major -> 1.5f * unit
                else -> 1f * unit
            }
            canvas.save()
            canvas.rotate(i * 5f, cx, cy)
            canvas.drawLine(cx, cy - outer, cx, cy - outer + length, stroke)
            canvas.restore()
        }
    }

    private fun drawCardinals(canvas: Canvas, cx: Float, cy: Float, radius: Float, unit: Float) {
        label.textSize = 19f * unit
        val textRadius = radius - 47f * unit
        val baseline = cy - textRadius + label.textSize * 0.36f
        for (i in CARDINAL_ANGLES.indices) {
            canvas.save()
            canvas.rotate(CARDINAL_ANGLES[i], cx, cy)
            label.color = if (i == 0) NORTH else INK
            canvas.drawText(CARDINAL_LABELS[i], cx, baseline, label)
            canvas.restore()
        }
    }

    private fun drawNeedle(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val tip = radius * 0.58f
        val waist = radius * 0.12f
        val halfWidth = radius * 0.078f

        northPath.reset()
        northPath.moveTo(cx, cy - tip)
        northPath.lineTo(cx + halfWidth, cy)
        northPath.lineTo(cx, cy - waist)
        northPath.lineTo(cx - halfWidth, cy)
        northPath.close()
        fill.color = NORTH
        canvas.drawPath(northPath, fill)

        southPath.reset()
        southPath.moveTo(cx, cy + tip)
        southPath.lineTo(cx + halfWidth, cy)
        southPath.lineTo(cx, cy + waist)
        southPath.lineTo(cx - halfWidth, cy)
        southPath.close()
        fill.color = SOUTH
        canvas.drawPath(southPath, fill)
    }

    private fun drawHeadingPill(canvas: Canvas, cx: Float, cy: Float, unit: Float) {
        if (!sensorChecked) return
        val pillWidth = 84f * unit
        val pillHeight = 27f * unit
        pillRect.set(
            cx - pillWidth / 2f,
            cy - pillHeight / 2f,
            cx + pillWidth / 2f,
            cy + pillHeight / 2f
        )
        fill.color = CARD
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, fill)
        stroke.color = ACCENT_DIM
        stroke.strokeWidth = 1.2f * unit
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, stroke)

        headingPaint.textSize = 12f * unit
        val baseline = cy - (headingPaint.ascent() + headingPaint.descent()) / 2f
        if (sensorAvailable) {
            headingPaint.color = ACCENT
            canvas.drawText(headingText, cx, baseline, headingPaint)
        } else {
            headingPaint.color = MUTED
            canvas.drawText(NO_SENSOR_TEXT, cx, baseline, headingPaint)
        }
    }

    private companion object {
        /** Smoothing time constants (milliseconds), independent of sensor rate. */
        const val AZIMUTH_TAU_MS = 45f
        const val LOW_PASS_TAU_MS = 90f

        val CARDINAL_ANGLES = floatArrayOf(0f, 90f, 180f, 270f)
        val CARDINAL_LABELS = arrayOf("N", "E", "S", "W")
        const val NO_SENSOR_TEXT = "NO SENSOR"

        val FACE = Color.parseColor("#0A1728")
        val CARD = Color.parseColor("#0E1C2F")
        val BORDER = Color.parseColor("#1E3552")
        val ACCENT_DIM = Color.parseColor("#2A5F5A")
        val INK = Color.parseColor("#EAF2FF")
        val MUTED = Color.parseColor("#7F97B5")
        val ACCENT = Color.parseColor("#5EEAD4")
        val NORTH = Color.parseColor("#FF6B57")
        val SOUTH = Color.parseColor("#C7D6EA")
        val MAJOR_TICK = Color.parseColor("#9FB8D6")
        val MID_TICK = Color.parseColor("#4C6B90")
        val MINOR_TICK = Color.parseColor("#2A4463")
    }
}
