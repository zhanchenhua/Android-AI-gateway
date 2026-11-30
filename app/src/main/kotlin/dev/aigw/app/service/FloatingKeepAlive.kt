package dev.aigw.app.service

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import dev.aigw.app.MainActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 「悬浮窗保活」：在屏幕上留一个极小的悬浮标签。
 *
 * 原理：带可见悬浮窗（TYPE_APPLICATION_OVERLAY）的应用会被系统视为前台可见进程，
 * 后台回收优先级低于纯后台服务；它只影响系统回收，不改变任何上游行为。
 *
 * 形态只有两种，都保持「可见」这一前提：
 * - 收起：贴住屏幕左/右边缘的半圆（[COLLAPSED_WIDTH_DP] × [COLLAPSED_HEIGHT_DP]，内侧圆角）；
 * - 展开：原来的「网关 8790」胶囊标签。
 *
 * 交互：半圆上按下即展开，展开后点按进入应用；拖动松手会吸附到较近的一侧边缘并重新收起；
 * 展开后 [AUTO_COLLAPSE_DELAY_MS] 内没有操作也会自动收起，不长期占屏。
 *
 * 全部方法必须在主线程调用；窗口用 try/catch 包住——权限被收回或系统拒绝时只返回 false，
 * 不影响网关本身运行。
 */
object FloatingKeepAlive {

    private const val PREFS = "aigw_overlay"

    /** 旧版本存的是左上角横坐标，现在只用于升级时推断「该收在哪一侧」。 */
    private const val PREF_X_LEGACY = "overlay_x"
    private const val PREF_Y = "overlay_y"
    private const val PREF_SIDE = "overlay_side"
    private const val PREF_COLLAPSED = "overlay_collapsed"

    private const val SIDE_LEFT = "left"
    private const val SIDE_RIGHT = "right"

    /** 半圆的宽即半径，高为两倍宽，内侧两个圆角正好拼成一个半圆。 */
    private const val COLLAPSED_WIDTH_DP = 18
    private const val COLLAPSED_HEIGHT_DP = 36
    private const val EXPANDED_CORNER_DP = 14

    /** 展开时与边缘保持的距离，避免文字贴着屏幕边。 */
    private const val EDGE_INSET_DP = 4
    private const val DRAG_SLOP_DP = 4
    private const val AUTO_COLLAPSE_DELAY_MS = 4000L
    private const val SLIDE_DURATION_MS = 160L
    private const val OVERLAY_COLOR = 0xB3222222.toInt()

    private val mainHandler = Handler(Looper.getMainLooper())

    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var windowManager: WindowManager? = null
    private var label: String = ""
    private var collapsed: Boolean = true
    private var side: String = SIDE_LEFT
    private var slideAnimator: ValueAnimator? = null
    private var autoCollapse: Runnable? = null

    /** 是否已获得「显示在其他应用上层」权限。 */
    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isShowing(): Boolean = view != null

    fun permissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            .setData(android.net.Uri.parse("package:${context.packageName}"))

    /**
     * 显示悬浮窗；未授权或添加失败时返回 false（调用方据此提示用户）。
     * [label] 展示在展开态悬浮窗上的文字（如「网关 8790」）；已显示时只更新文字，不重建窗口。
     */
    fun show(context: Context, label: String): Boolean {
        this.label = label
        val existing = view
        if (existing != null) {
            refreshLabel(existing)
            return true
        }
        if (!canDraw(context)) return false
        val app = context.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        side = when {
            prefs.contains(PREF_SIDE) -> if (prefs.getString(PREF_SIDE, null) == SIDE_RIGHT) SIDE_RIGHT else SIDE_LEFT
            // 从旧版本升级：按原来存的横坐标落在屏幕哪半边，决定收起方向
            prefs.getInt(PREF_X_LEGACY, 0) > app.resources.displayMetrics.widthPixels / 2 -> SIDE_RIGHT
            else -> SIDE_LEFT
        }
        collapsed = prefs.getBoolean(PREF_COLLAPSED, true)
        return try {
            val params = buildParams(app, prefs)
            val text = TextView(app).apply {
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 11f
                gravity = Gravity.CENTER
            }
            wm.addView(text, params)
            view = text
            this.params = params
            windowManager = wm
            // 首帧直接落到目标形态，避免启动时先在屏幕中间闪一下
            applyState(text, wm, params, app, animate = false)
            if (!collapsed) scheduleAutoCollapse(text, wm, params, app)
            true
        } catch (_: Exception) {
            resetState()
            false
        }
    }

    fun hide(context: Context) {
        val current = view ?: return
        cancelAutoCollapse()
        cancelSlide()
        val wm = windowManager
            ?: context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.removeView(current) }
        resetState()
    }

    private fun buildParams(app: Context, prefs: android.content.SharedPreferences): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            // 不可获焦：不影响任何输入
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            // 存的位置可能是上个分辨率/旋转方向下的：applyState 里会夹回当前屏幕内
            y = prefs.getInt(PREF_Y, dp(app, 160))
        }
    }

    /**
     * 按当前的 [collapsed] / [side] 刷新尺寸、背景、内边距与横向贴边位置。
     *
     * 纵向保持原来的中心不动，只做屏幕内夹取，避免切换形态时窗口「往上跳」。
     * [animate] 只控制横向是否滑动过渡：拖动过程中必须传 false，否则动画会和拖动抢位置。
     */
    private fun applyState(
        target: TextView,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        app: Context,
        animate: Boolean,
    ) {
        val metrics = app.resources.displayMetrics
        val previousHeight = if (params.height > 0) params.height else target.height
        val hasPrevious = previousHeight > 0
        val centerY = if (hasPrevious) params.y + previousHeight / 2 else params.y

        if (collapsed) {
            target.text = ""
            target.setPadding(0, 0, 0, 0)
            target.background = collapsedBackground(app)
            params.width = dp(app, COLLAPSED_WIDTH_DP)
            params.height = dp(app, COLLAPSED_HEIGHT_DP)
        } else {
            target.text = label
            target.setPadding(dp(app, 10), dp(app, 6), dp(app, 10), dp(app, 6))
            target.background = expandedBackground(app)
            // 尺寸自己量：WRAP_CONTENT 要等下一帧布局才有效，而这里立刻要算贴边横坐标
            target.measure(unspecifiedMeasureSpec(), unspecifiedMeasureSpec())
            params.width = target.measuredWidth
            params.height = target.measuredHeight
        }

        params.y = if (hasPrevious) centerY - params.height / 2 else centerY
        params.y = params.y.coerceIn(0, (metrics.heightPixels - params.height).coerceAtLeast(0))

        val maxX = (metrics.widthPixels - params.width).coerceAtLeast(0)
        params.x = params.x.coerceIn(0, maxX)
        val restingX = if (collapsed) {
            if (side == SIDE_RIGHT) maxX else 0
        } else {
            if (side == SIDE_RIGHT) (maxX - dp(app, EDGE_INSET_DP)).coerceAtLeast(0) else dp(app, EDGE_INSET_DP)
        }

        updateLayout(wm, target, params)
        if (animate) {
            slideTo(target, wm, params, restingX)
        } else {
            cancelSlide()
            params.x = restingX
            updateLayout(wm, target, params)
        }
        persist(app)
    }

    /** 已显示时更新文字：只有展开态需要重新量宽并重排，收起态把新文字留着下次展开用。 */
    private fun refreshLabel(target: TextView) {
        if (collapsed) return
        if (target.text.toString() == label) return
        val wm = windowManager ?: return
        val current = params ?: return
        applyState(target, wm, current, target.context.applicationContext, animate = false)
    }

    private fun expand(
        target: TextView,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        app: Context,
    ) {
        if (!collapsed) return
        collapsed = false
        applyState(target, wm, params, app, animate = true)
    }

    private fun collapse(
        target: TextView,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        app: Context,
    ) {
        if (collapsed) return
        collapsed = true
        cancelAutoCollapse()
        applyState(target, wm, params, app, animate = true)
    }

    /** 拖动松手：按窗口中心落在屏幕哪半边决定吸附方向，随后收起成半圆。 */
    private fun collapseToNearestSide(
        target: TextView,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        app: Context,
    ) {
        val metrics = app.resources.displayMetrics
        val centerX = params.x + params.width / 2
        side = if (centerX > metrics.widthPixels / 2) SIDE_RIGHT else SIDE_LEFT
        collapse(target, wm, params, app)
    }

    private fun scheduleAutoCollapse(
        target: TextView,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        app: Context,
    ) {
        cancelAutoCollapse()
        val runnable = Runnable { collapse(target, wm, params, app) }
        autoCollapse = runnable
        mainHandler.postDelayed(runnable, AUTO_COLLAPSE_DELAY_MS)
    }

    private fun cancelAutoCollapse() {
        autoCollapse?.let { mainHandler.removeCallbacks(it) }
        autoCollapse = null
    }

    private fun slideTo(target: TextView, wm: WindowManager, params: WindowManager.LayoutParams, toX: Int) {
        cancelSlide()
        val fromX = params.x
        if (fromX == toX) return
        val animator = ValueAnimator.ofInt(fromX, toX).apply {
            duration = SLIDE_DURATION_MS
            addUpdateListener { running ->
                params.x = running.animatedValue as Int
                updateLayout(wm, target, params)
            }
        }
        slideAnimator = animator
        animator.start()
    }

    private fun cancelSlide() {
        slideAnimator?.cancel()
        slideAnimator = null
    }

    private fun updateLayout(wm: WindowManager, target: TextView, params: WindowManager.LayoutParams) {
        runCatching { wm.updateViewLayout(target, params) }
    }

    private fun persist(app: Context) {
        val current = params ?: return
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(PREF_Y, current.y)
            .putString(PREF_SIDE, side)
            .putBoolean(PREF_COLLAPSED, collapsed)
            .apply()
    }

    private fun resetState() {
        view = null
        params = null
        windowManager = null
        slideAnimator = null
        autoCollapse = null
    }

    private fun collapsedBackground(app: Context): GradientDrawable {
        val radius = dp(app, COLLAPSED_WIDTH_DP).toFloat()
        // cornerRadii 顺序：左上、右上、右下、左下。只圆内侧那一对角，贴在边缘的一侧保持直角
        val radii = if (side == SIDE_RIGHT) {
            floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius)
        } else {
            floatArrayOf(0f, 0f, radius, radius, radius, radius, 0f, 0f)
        }
        return GradientDrawable().apply {
            cornerRadii = radii
            setColor(OVERLAY_COLOR)
        }
    }

    private fun expandedBackground(app: Context): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(app, EXPANDED_CORNER_DP).toFloat()
        setColor(OVERLAY_COLOR)
    }

    /**
     * 触摸：半圆上按下即展开；拖动期间只移动窗口；松手时靠边收起，未拖动的点按则进应用。
     */
    private fun attachTouch(
        target: TextView,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        app: Context,
    ) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        var wasCollapsed = false

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelAutoCollapse()
                    dragging = false
                    wasCollapsed = collapsed
                    // 半圆上按下就恢复成完整标签（不滑动：拖动要以此刻的位置为基准）
                    expand(target, wm, params, app)
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && (abs(dx) > dp(app, DRAG_SLOP_DP) || abs(dy) > dp(app, DRAG_SLOP_DP))) {
                        dragging = true
                    }
                    if (dragging) {
                        if (slideAnimator != null) {
                            // 展开/收起的滑动还在跑：先停在当前位置重新取基准，否则两者互相覆盖
                            cancelSlide()
                            startX = params.x
                            startY = params.y
                            touchX = event.rawX
                            touchY = event.rawY
                        }
                        params.x = startX + (event.rawX - touchX).roundToInt()
                        params.y = startY + (event.rawY - touchY).roundToInt()
                        clampToScreen(app, params, params.width, params.height)
                        updateLayout(wm, target, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        collapseToNearestSide(target, wm, params, app)
                    } else if (!wasCollapsed) {
                        openApp(app)
                    } else {
                        // 从半圆点开：留在展开态一会儿，超时自动收回原侧
                        scheduleAutoCollapse(target, wm, params, app)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun openApp(app: Context) {
        runCatching {
            app.startActivity(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /**
     * 把悬浮窗位置夹在屏幕内。
     *
     * 保活依赖「窗口真的可见」：拖到屏幕外会既找不回来、又可能不被系统计为可见进程，
     * 所以这里不允许拖出屏幕；尺寸未知（首帧布局前）时按 0 处理，至少保证左上角在屏内。
     */
    private fun clampToScreen(context: Context, params: WindowManager.LayoutParams, viewW: Int, viewH: Int) {
        val metrics = context.resources.displayMetrics
        val maxX = (metrics.widthPixels - viewW).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - viewH).coerceAtLeast(0)
        params.x = params.x.coerceIn(0, maxX)
        params.y = params.y.coerceIn(0, maxY)
    }

    private fun unspecifiedMeasureSpec(): Int =
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}
