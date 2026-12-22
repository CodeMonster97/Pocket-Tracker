package dev.pocketfinder.owner

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Dark, map-first palette inspired by modern finder apps. */
object Palette {
    val BG = Color.parseColor("#070B14")
    val BG_2 = Color.parseColor("#0B1426")
    val SURFACE = Color.parseColor("#101A2D")
    val SURFACE_2 = Color.parseColor("#152238")
    val SURFACE_3 = Color.parseColor("#1B2B45")
    val BORDER = Color.parseColor("#22314D")
    val BORDER_SOFT = Color.parseColor("#19263C")
    val TEXT = Color.parseColor("#F4F7FF")
    val TEXT_2 = Color.parseColor("#B9C6DC")
    val MUTED = Color.parseColor("#8294B0")
    val ACCENT = Color.parseColor("#4F8CFF")
    val ACCENT_2 = Color.parseColor("#7C5CFF")
    val CYAN = Color.parseColor("#6EE7F9")
    val GREEN = Color.parseColor("#34D399")
    val AMBER = Color.parseColor("#FBBF24")
    val RED = Color.parseColor("#F87171")
    val GRADIENT = intArrayOf(Color.parseColor("#3B82F6"), Color.parseColor("#22D3EE"))
    val GRADIENT_VIOLET = intArrayOf(Color.parseColor("#4F8CFF"), Color.parseColor("#8B5CF6"))
}

fun Int.alpha(a: Int): Int = (this and 0x00FFFFFF) or ((a.coerceIn(0, 255)) shl 24)

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Number): Float = v.toFloat() * resources.displayMetrics.density

fun rounded(
    fill: Int,
    radiusDp: Float,
    stroke: Int? = null,
    strokeDp: Float = 1f,
    orientation: GradientDrawable.Orientation? = null,
    colors: IntArray? = null
): GradientDrawable = GradientDrawable().apply {
    val density = android.content.res.Resources.getSystem().displayMetrics.density
    shape = GradientDrawable.RECTANGLE
    cornerRadius = radiusDp * density
    if (colors != null) {
        this.colors = colors
        if (orientation != null) this.orientation = orientation
    } else {
        setColor(fill)
    }
    if (stroke != null) setStroke((strokeDp * density).toInt().coerceAtLeast(1), stroke)
}

fun Context.ripple(content: Drawable, color: Int = Palette.ACCENT.alpha(60)): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(color), content, null)

fun TextView.style(sizeSp: Float, color: Int, bold: Boolean = false, medium: Boolean = false, mono: Boolean = false) {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    typeface = when {
        mono -> Typeface.MONOSPACE
        bold -> Typeface.create("sans-serif", Typeface.BOLD)
        medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        else -> Typeface.create("sans-serif", Typeface.NORMAL)
    }
    includeFontPadding = false
}

fun Context.textView(
    text: String,
    sizeSp: Float,
    color: Int,
    bold: Boolean = false,
    medium: Boolean = false,
    mono: Boolean = false
): TextView = TextView(this).apply {
    this.text = text
    style(sizeSp, color, bold, medium, mono)
}

fun Context.editText(
    hint: String,
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    imeAction: Int = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
): EditText = EditText(this).apply {
    this.hint = hint
    this.inputType = inputType
    imeOptions = imeAction
    setSingleLine(true)
    style(15f, Palette.TEXT)
    setHintTextColor(Palette.MUTED)
    setPadding(dp(16), dp(14), dp(16), dp(14))
    background = rounded(Palette.SURFACE_2, 14f, Palette.BORDER)
}

fun Context.iconView(res: Int, tint: Int, sizeDp: Int = 24, paddingDp: Int = 0): ImageView =
    ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        if (paddingDp > 0) setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

fun Context.pillButton(
    label: String,
    onClick: () -> Unit,
    gradient: IntArray? = Palette.GRADIENT,
    fill: Int = Palette.SURFACE_2,
    textColor: Int = Palette.TEXT,
    stroke: Int? = null,
    iconRes: Int? = null,
    iconTint: Int = textColor,
    heightDp: Int = 54,
    radiusDp: Float = 17f,
    sizeSp: Float = 15f
): LinearLayout {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(heightDp)
        setPadding(dp(16), 0, dp(16), 0)
        isClickable = true
        isFocusable = true
        background = ripple(
            if (gradient != null) rounded(0, radiusDp, colors = gradient, orientation = GradientDrawable.Orientation.LEFT_RIGHT)
            else rounded(fill, radiusDp, stroke)
        )
        setOnClickListener { onClick() }
    }
    if (iconRes != null) {
        val icon = iconView(iconRes, iconTint, 20)
        val lp = LinearLayout.LayoutParams(dp(20), dp(20))
        lp.marginEnd = dp(8)
        row.addView(icon, lp)
    }
    row.addView(textView(label, sizeSp, textColor, bold = true).apply {
        gravity = Gravity.CENTER
    })
    return row
}

fun Context.tagView(label: String, color: Int): TextView = TextView(this).apply {
    text = label
    style(11f, color, medium = true)
    setPadding(dp(10), dp(5), dp(10), dp(5))
    background = rounded(color.alpha(28), 20f, color.alpha(80))
}

fun space(ctx: Context, heightDp: Int): View = View(ctx).apply {
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(heightDp))
}

/** Decorative dark gradient background with soft blue/cyan glows. */
class GlowBackgroundView(context: Context) : View(context) {
    private val bgPaint = Paint()
    private val glowBlue = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowCyan = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(Palette.BG, Color.parseColor("#0A1222"), Color.parseColor("#060A12")),
            null,
            Shader.TileMode.CLAMP
        )
        glowBlue.shader = RadialGradient(
            w * 0.88f, h * 0.10f, w * 0.85f,
            intArrayOf(Palette.ACCENT.alpha(92), Palette.ACCENT.alpha(26), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        glowCyan.shader = RadialGradient(
            w * 0.05f, h * 0.72f, w * 0.8f,
            intArrayOf(Palette.CYAN.alpha(48), Palette.CYAN.alpha(12), Color.TRANSPARENT),
            floatArrayOf(0f, 0.4f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), glowBlue)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), glowCyan)
    }
}

/** Animated radar/pulse used while a phone is being located. */
class PulseView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fraction = 0f
    private var animator: ValueAnimator? = null

    fun setActive(active: Boolean) {
        if (active) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1600
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener {
                        fraction = it.animatedValue as Float
                        invalidate()
                    }
                }
            }
            if (!animator!!.isStarted) animator!!.start()
        } else {
            animator?.cancel()
            animator = null
            fraction = 0f
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        setActive(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(cx, cy) - context.dpf(1)
        for (i in 0 until 3) {
            val f = (fraction + i / 3f) % 1f
            val r = maxR * (0.22f + 0.78f * f)
            val a = ((1f - f) * 170f).toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dpf(1.8f)
            paint.color = Palette.CYAN.alpha(a)
            canvas.drawCircle(cx, cy, r, paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = Palette.CYAN
        canvas.drawCircle(cx, cy, maxR * 0.2f, paint)
    }
}

/** Small rounded gradient brand badge with the map pin. */
fun brandBadge(ctx: Context, sizeDp: Int = 46): FrameLayout {
    val badge = FrameLayout(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ctx.dp(sizeDp), ctx.dp(sizeDp))
        background = rounded(0, sizeDp * 0.3f, colors = Palette.GRADIENT_VIOLET, orientation = GradientDrawable.Orientation.TL_BR)
    }
    val icon = ctx.iconView(R.drawable.ic_pin, Color.WHITE, (sizeDp * 0.56f).toInt())
    val lp = FrameLayout.LayoutParams(ctx.dp((sizeDp * 0.56f)), ctx.dp((sizeDp * 0.56f)), Gravity.CENTER)
    badge.addView(icon, lp)
    return badge
}

/** Circular gradient avatar with the first letter of the account email. */
fun avatarView(ctx: Context, email: String, sizeDp: Int = 44): FrameLayout {
    val avatar = FrameLayout(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ctx.dp(sizeDp), ctx.dp(sizeDp))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            colors = Palette.GRADIENT
            orientation = GradientDrawable.Orientation.TL_BR
        }
    }
    val initial = (email.firstOrNull() ?: '?').uppercaseChar().toString()
    val tv = ctx.textView(initial, 18f, Color.WHITE, bold = true).apply {
        gravity = Gravity.CENTER
    }
    avatar.addView(tv, FrameLayout.LayoutParams(ctx.dp(sizeDp), ctx.dp(sizeDp), Gravity.CENTER))
    return avatar
}

fun divider(ctx: Context, color: Int = Palette.BORDER_SOFT): View = View(ctx).apply {
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(1))
    setBackgroundColor(color)
}

/** A ScrollView that never grows taller than a fraction of the screen, so bottom sheets stay compact. */
class MaxHeightScrollView(context: Context) : android.widget.ScrollView(context) {
    var maxHeightFraction: Float = 0.68f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val available = MeasureSpec.getSize(heightMeasureSpec)
        val cap = (resources.displayMetrics.heightPixels * maxHeightFraction).toInt()
        val limit = if (mode == MeasureSpec.UNSPECIFIED) cap else minOf(available, cap)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
    }
}

fun Context.roundedCornerRect(radiusDp: Float): GradientDrawable = rounded(Palette.SURFACE, radiusDp, Palette.BORDER)

@Suppress("unused")
private val unusedRect = RectF()
