package dev.aigw.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.ComponentCallbacks
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import dev.aigw.app.MainActivity
import dev.aigw.app.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 「悬浮窗保活」：在屏幕上留一个极小的悬浮标签。
 *
 * 原理：带可见悬浮窗（TYPE_APPLICATION_OVERLAY）的应用会被系统视为前台可见进程，
 * 后台回收优先级低于纯后台服务；它只影响系统回收，不改变任何上游行为。
 *
 * 只有两种形态，都保持「可见」这一前提：
 * - 收起：贴住屏幕左/右边缘的圆形兔子图标（[COLLAPSED_WIDTH_DP] × [COLLAPSED_HEIGHT_DP]）；
 * - 展开：原来的「网关 8790」绿色胶囊标签。
 *
 * 收纳分两步走，先贴边再变形：胶囊先平移到最近的边缘，贴住之后再收成兔子图标；
 * 这样「往边缘滑」和「变成兔子」是两个连续动作，而不是先变形再平移。
 *
 * 展开后 [AUTO_COLLAPSE_DELAY_MS] 内没有操作会自动收回同侧，不长期占屏；
 * 点按跳转应用同样计时，切到应用里之后悬浮窗照样会收拢贴边。
 *
 * 全部方法必须在主线程调用；窗口用 try/catch 包住——权限被收回或系统拒绝时只返回 false，
 * 不影响网关本身运行。
 */
object FloatingKeepAlive {

    /** 旧版本存的是左上角横坐标，现在只用于升级时推断「该收在哪一侧」。 */
    private const val PREF_X_LEGACY = "overlay_x"
    private const val PREF_Y = "overlay_y"
    private const val PREF_SIDE = "overlay_side"
    private const val PREF_COLLAPSED = "overlay_collapsed"

    private const val SIDE_LEFT = "left"
    private const val SIDE_RIGHT = "right"

    /** 收起态：透明底兔子图标（[COLLAPSED_WIDTH_DP] × [COLLAPSED_HEIGHT_DP]）。 */
    private const val COLLAPSED_WIDTH_DP = 27
    private const val COLLAPSED_HEIGHT_DP = 27
    /** 展开态胡萝卜底图高度，宽度按 257:108.46 的比例推导。 */
    private const val EXPANDED_HEIGHT_DP = 44
    private const val CARROT_ASPECT = 257f / 108.46f
    /** 胡萝卜橙色主体中心在整图横向的位置：橙色区 x=160..508 / 图宽 514 → 中心 0.6488。 */
    private const val CARROT_TEXT_CENTER_RATIO = 0.6488f
    /** 收起态的兔子 emoji 与字号。 */
    private const val EXPANDED_TEXT_SP = 12f

    /** 展开时与边缘保持的距离，避免文字贴着屏幕边。 */
    private const val EDGE_INSET_DP = 4
    private const val DRAG_SLOP_DP = 4

    /** 点开后多久没有操作就收回兔子图标。 */
    private const val AUTO_COLLAPSE_DELAY_MS = 3000L
    private const val SLIDE_DURATION_MS = 160L

    private val mainHandler = Handler(Looper.getMainLooper())

    private var view: FrameLayout? = null
    /** 收起态的兔子图标；贴左边时耳朵朝右，贴右边时镜像朝左。 */
    private var iconView: ImageView? = null
    /** 展开态的胶囊文字。 */
    private var textView: TextView? = null
    /** 展开态的胡萝卜底图。 */
    private var carrotView: ImageView? = null
    private var params: WindowManager.LayoutParams? = null
    private var windowManager: WindowManager? = null
    private var appContext: Context? = null
    private var label: String = ""
    private var collapsed: Boolean = true
    private var side: String = SIDE_LEFT
    private var slideAnimator: ValueAnimator? = null
    private var autoCollapse: Runnable? = null
    /** 屏幕旋转/尺寸变化监听：转屏后要把窗口重新贴回边缘。 */
    private var configCallbacks: ComponentCallbacks? = null

    /** 是否已获得「显示在其他应用上层」权限。 */
    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isShowing(): Boolean = view != null

    fun permissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            .setData(android.net.Uri.parse("package:${context.packageName}"))

    /**
     * 显示悬浮窗；未授权或添加失败时返回 false（调用方据此提示用户）。
     * [label] 是展开态展示的文字（如「网关 8790」）；已显示时只更新文字，不重建窗口。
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
            prefs.contains(PREF_SIDE) ->
                if (prefs.getString(PREF_SIDE, null) == SIDE_RIGHT) SIDE_RIGHT else SIDE_LEFT
            // 从旧版本升级：按原来存的横坐标落在屏幕哪半边，决定收起方向
            prefs.getInt(PREF_X_LEGACY, 0) > app.resources.displayMetrics.widthPixels / 2 -> SIDE_RIGHT
            else -> SIDE_LEFT
        }
        collapsed = prefs.getBoolean(PREF_COLLAPSED, true)
        return try {
            val windowParams = buildParams(app, prefs)
            // 根容器：收起态显示兔子 ImageView，展开态显示文字 TextView
            val root = FrameLayout(app)
            val icon = ImageView(app).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageResource(R.drawable.ic_overlay_rabbit)
            }
            val carrot = ImageView(app).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageResource(R.drawable.ic_overlay_carrot)
                visibility = View.GONE
            }
            val text = TextView(app).apply {
                setTextColor(0xFF332C2B.toInt())
                textSize = EXPANDED_TEXT_SP
                gravity = Gravity.CENTER
            }
            root.addView(icon, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            root.addView(carrot, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            root.addView(text, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            iconView = icon
            carrotView = carrot
            textView = text
            wm.addView(root, windowParams)
            attachTouch(root, wm, windowParams, app)
            view = root
            params = windowParams
            windowManager = wm
            appContext = app
            // 首帧直接落到目标形态与贴边位置，避免启动时先闪在屏幕中间
            applyForm(root, windowParams, app)
            windowParams.x = if (collapsed) {
                collapsedRestingX(app, windowParams.width)
            } else {
                expandedRestingX(app, windowParams.width)
            }
            updateLayout(wm, root, windowParams)
            persist(app)
            registerConfigListener(app)
            if (!collapsed) scheduleAutoCollapse(root, wm, windowParams, app)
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

    private fun buildParams(app: Context, prefs: SharedPreferences): WindowManager.LayoutParams {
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
            // 存的位置可能是上个分辨率/旋转方向下的：applyForm 之前会夹回当前屏幕内
            y = prefs.getInt(PREF_Y, dp(app, 160))
        }
    }

    /**
     * 只按 [collapsed] / [side] 刷新文字、背景、内边距与尺寸，不动纵向位置。
     *
     * 纵向中心由调用方决定：动画过程中不在这里改，否则每帧都会把窗口「扶正」，
     * 拖动时会出现回弹。
     */
    private fun applyForm(target: FrameLayout, layout: WindowManager.LayoutParams, app: Context) {
        val icon = iconView
        val carrot = carrotView
        val text = textView
        if (collapsed) {
            // 收起态：只显示兔子图标，不设底色（矢量图自身就是图标）
            text?.visibility = View.GONE
            carrot?.visibility = View.GONE
            icon?.visibility = View.VISIBLE
            // 耳朵朝向屏幕内侧：贴左边顺时针转 90°（耳朵朝右），贴右边逆时针转 90°（耳朵朝左）
            icon?.rotation = if (side == SIDE_RIGHT) -90f else 90f
            target.background = null
            target.setPadding(0, 0, 0, 0)
            layout.width = dp(app, COLLAPSED_WIDTH_DP)
            layout.height = dp(app, COLLAPSED_HEIGHT_DP)
        } else {
            icon?.visibility = View.GONE
            carrot?.visibility = View.VISIBLE
            text?.visibility = View.VISIBLE
            text?.text = label
            text?.textSize = EXPANDED_TEXT_SP
            target.background = null
            // 尺寸：高度固定，宽度按胡萝卜比例推导
            val heightPx = dp(app, EXPANDED_HEIGHT_DP)
            val widthPx = (heightPx * CARROT_ASPECT).roundToInt()
            layout.width = widthPx
            layout.height = heightPx
            // 橘色靠贴边一侧、绿叶朝内侧：原图绿叶在左、橘色在右
            // 贴右边：原图即可（橘在右靠边）；贴左边：水平镜像（橘翻到左边靠边）
            val mirrored = side != SIDE_RIGHT
            carrot?.scaleX = if (mirrored) -1f else 1f
            // 文字落在橙色主体中心：用 leftMargin 定位文字块，避免 padding 与 gravity 叠加造成偏移
            text?.setPadding(0, 0, 0, 0)
            text?.measure(unspecifiedMeasureSpec(), unspecifiedMeasureSpec())
            val textWidth = text?.measuredWidth ?: 0
            val centerRatio = if (mirrored) 1f - CARROT_TEXT_CENTER_RATIO else CARROT_TEXT_CENTER_RATIO
            val leftMargin = (widthPx * centerRatio - textWidth / 2f).roundToInt()
                .coerceIn(0, (widthPx - textWidth).coerceAtLeast(0))
            (text?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = FrameLayout.LayoutParams.WRAP_CONTENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.leftMargin = leftMargin
                lp.gravity = Gravity.CENTER_VERTICAL
                text?.layoutParams = lp
            }
            target.setPadding(0, 0, 0, 0)
        }
    }

    /** 把窗口夹在屏幕内并写入布局；纵向只保证可见，不强制居中。 */
    private fun settleLayout(
        wm: WindowManager,
        target: FrameLayout,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        val metrics = app.resources.displayMetrics
        layout.x = layout.x.coerceIn(0, (metrics.widthPixels - layout.width).coerceAtLeast(0))
        layout.y = layout.y.coerceIn(0, (metrics.heightPixels - layout.height).coerceAtLeast(0))
        updateLayout(wm, target, layout)
    }

    /** 收起态的贴边横坐标：兔子图标外侧贴住屏幕边缘。 */
    private fun collapsedRestingX(app: Context, width: Int): Int {
        val maxX = (app.resources.displayMetrics.widthPixels - width).coerceAtLeast(0)
        return if (side == SIDE_RIGHT) maxX else 0
    }

    /** 展开态的贴边横坐标：留出 [EDGE_INSET_DP] 的呼吸位，不贴死屏幕边。 */
    private fun expandedRestingX(app: Context, width: Int): Int {
        val metrics = app.resources.displayMetrics
        val maxX = (metrics.widthPixels - width).coerceAtLeast(0)
        return if (side == SIDE_RIGHT) (maxX - dp(app, EDGE_INSET_DP)).coerceAtLeast(0) else dp(app, EDGE_INSET_DP)
    }

    /** 已显示时更新文字：展开态要重新量宽重排，收起态把新文字留着下次展开用。 */
    private fun refreshLabel(target: FrameLayout) {
        if (collapsed) return
        if (textView?.text?.toString() == label) return
        val wm = windowManager ?: return
        val current = params ?: return
        val app = target.context.applicationContext
        applyForm(target, current, app)
        current.x = expandedRestingX(app, current.width)
        settleLayout(wm, target, current, app)
        persist(app)
    }

    /**
     * 展开：先保持胶囊形态平移到边缘，贴边后再变形并展开标签。
     *
     * 拖动过程中（[animate] = false）不做动画，直接就地切换形态，避免动画和拖动抢位置。
     */
    private fun expand(
        target: FrameLayout,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
        animate: Boolean = true,
    ) {
        if (!collapsed) return
        cancelSlide()
        collapsed = false
        if (!animate) {
            applyForm(target, layout, app)
            settleLayout(wm, target, layout, app)
            persist(app)
            return
        }
        val fromHeight = layout.height
        val centerY = layout.y + fromHeight / 2
        // 第一步：兔子圆形先平移到屏幕边缘，形态仍是收起态
        val approachX = if (side == SIDE_RIGHT) {
            (app.resources.displayMetrics.widthPixels - layout.width).coerceAtLeast(0)
        } else {
            0
        }
        slideTo(target, wm, layout, approachX) {
            // 第二步：贴边之后再变成胶囊，并修正尺寸变化带来的位置差
            applyForm(target, layout, app)
            layout.x = expandedRestingX(app, layout.width)
            layout.y = centerY - layout.height / 2
            settleLayout(wm, target, layout, app)
            persist(app)
        }
    }

    /**
     * 收起：先保持胶囊形态平移到最近的边缘，贴边后再收成兔子图标。
     *
     * 这正是「靠边后往左/往右收纳」的手感：位移与变形分成两段，不会看到窗口先在原地
     * 缩成兔子再滑过去。
     */
    private fun collapse(
        target: FrameLayout,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
        animate: Boolean = true,
    ) {
        if (collapsed) return
        cancelSlide()
        cancelAutoCollapse()
        collapsed = true
        if (!animate) {
            applyForm(target, layout, app)
            layout.x = collapsedRestingX(app, layout.width)
            settleLayout(wm, target, layout, app)
            persist(app)
            return
        }
        val centerY = layout.y + layout.height / 2
        // 第一步：胶囊先滑到该贴的那一侧，形态保持胶囊
        val approachX = if (side == SIDE_RIGHT) {
            (app.resources.displayMetrics.widthPixels - layout.width).coerceAtLeast(0)
        } else {
            0
        }
        slideTo(target, wm, layout, approachX) {
            // 第二步：贴边之后再收成兔子图标
            applyForm(target, layout, app)
            layout.x = collapsedRestingX(app, layout.width)
            layout.y = centerY - layout.height / 2
            settleLayout(wm, target, layout, app)
            persist(app)
        }
    }

    /** 拖动松手：按窗口中心落在屏幕哪半边决定吸附方向，随后贴边收起。 */
    private fun collapseToNearestSide(
        target: FrameLayout,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        val metrics = app.resources.displayMetrics
        val centerX = layout.x + layout.width / 2
        side = if (centerX > metrics.widthPixels / 2) SIDE_RIGHT else SIDE_LEFT
        collapse(target, wm, layout, app, animate = true)
    }

    private fun scheduleAutoCollapse(
        target: FrameLayout,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        cancelAutoCollapse()
        val runnable = Runnable { collapse(target, wm, layout, app, animate = true) }
        autoCollapse = runnable
        mainHandler.postDelayed(runnable, AUTO_COLLAPSE_DELAY_MS)
    }

    private fun cancelAutoCollapse() {
        autoCollapse?.let { mainHandler.removeCallbacks(it) }
        autoCollapse = null
    }

    /** 横向平移动画；[onEnd] 在第一段动作结束后执行，用来接第二段（贴边后变形）。 */
    private fun slideTo(
        target: FrameLayout,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        toX: Int,
        onEnd: () -> Unit,
    ) {
        cancelSlide()
        val fromX = layout.x
        if (fromX == toX) {
            onEnd()
            return
        }
        val animator = ValueAnimator.ofInt(fromX, toX).apply {
            duration = SLIDE_DURATION_MS
            addUpdateListener { running ->
                layout.x = running.animatedValue as Int
                updateLayout(wm, target, layout)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var done = false

                override fun onAnimationEnd(animation: Animator) {
                    if (done) return
                    done = true
                    slideAnimator = null
                    onEnd()
                }
            })
        }
        slideAnimator = animator
        animator.start()
    }

    private fun cancelSlide() {
        slideAnimator?.cancel()
        slideAnimator = null
    }

    private fun updateLayout(wm: WindowManager, target: FrameLayout, layout: WindowManager.LayoutParams) {
        runCatching { wm.updateViewLayout(target, layout) }
    }

    private fun persist(app: Context) {
        val current = params ?: return
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(PREF_Y, current.y)
            .putString(PREF_SIDE, side)
            .putBoolean(PREF_COLLAPSED, collapsed)
            .apply()
    }

    /** 注册屏幕尺寸/配置变化监听（含旋转），首次注册失败时保持静默，不影响悬浮窗本身。 */
    private fun registerConfigListener(app: Context) {
        if (configCallbacks != null) return
        val callbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                realignOnRotation()
            }
            @Suppress("DEPRECATION")
            override fun onLowMemory() {}
        }
        runCatching { app.registerComponentCallbacks(callbacks) }
            .onSuccess { configCallbacks = callbacks }
    }

    /**
     * 旋转/尺寸变化后重新贴边：上次贴边的横坐标是按旧屏幕宽度算的，转屏后会停在屏幕中间。
     * 这里按当前形态（收起兔子 / 展开胶囊）重算贴边横坐标，并把纵向夹回屏内。
     */
    private fun realignOnRotation() {
        val target = view ?: return
        val wm = windowManager ?: return
        val layout = params ?: return
        val app = appContext ?: target.context.applicationContext ?: return
        cancelSlide()
        applyForm(target, layout, app)
        layout.x = if (collapsed) {
            collapsedRestingX(app, layout.width)
        } else {
            expandedRestingX(app, layout.width)
        }
        settleLayout(wm, target, layout, app)
        persist(app)
    }

    private fun resetState() {
        view = null
        iconView = null
        carrotView = null
        textView = null
        params = null
        windowManager = null
        slideAnimator = null
        autoCollapse = null
        configCallbacks?.let { runCatching { appContext?.unregisterComponentCallbacks(it) } }
        configCallbacks = null
        appContext = null
    }

    /** 触摸：展开态点按进应用；兔子上按下即展开；拖动松手贴边收纳。 */
    private fun attachTouch(
        target: FrameLayout,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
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
                    // 兔子上按下就就地恢复成胶囊（不做位移）：拖动要以此刻位置为基准
                    expand(target, wm, layout, app, animate = false)
                    startX = layout.x
                    startY = layout.y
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
                            // 收纳/展开的滑动还在跑：先停在当前位置重取基准，否则两者互相覆盖
                            cancelSlide()
                            startX = layout.x
                            startY = layout.y
                            touchX = event.rawX
                            touchY = event.rawY
                        }
                        layout.x = startX + (event.rawX - touchX).roundToInt()
                        layout.y = startY + (event.rawY - touchY).roundToInt()
                        layout.x = layout.x.coerceIn(0, (app.resources.displayMetrics.widthPixels - layout.width).coerceAtLeast(0))
                        layout.y = layout.y.coerceIn(0, (app.resources.displayMetrics.heightPixels - layout.height).coerceAtLeast(0))
                        updateLayout(wm, target, layout)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        collapseToNearestSide(target, wm, layout, app)
                    } else if (wasCollapsed) {
                        // 从兔子点开：留着展开，[AUTO_COLLAPSE_DELAY_MS] 没操作就收回
                        scheduleAutoCollapse(target, wm, layout, app)
                    } else {
                        // 展开态点按：进应用；再点一次同样会进应用
                        openApp(app)
                        // 跳转后同样要按时收纳：漏掉这句会让悬浮窗停在展开态、永不贴边
                        scheduleAutoCollapse(target, wm, layout, app)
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

    private fun unspecifiedMeasureSpec(): Int =
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private const val PREFS = "aigw_overlay"
}
