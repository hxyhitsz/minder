package com.example.helloworld

import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/** 一块板：内容仍是老的 Java View，只有容器与动效走 Compose。 */
class DeckCard(val view: View, val dismissible: Boolean, val tag: Any?)

/** 看板的全部可变状态：位置是连续浮点数，渲染端只负责把 pos 映射成 3D 变换。 */
class DeckState {
    var pos by mutableFloatStateOf(0f)   // 卡片位置，整数值 = 当前卡
    var dx by mutableFloatStateOf(0f)    // 横向拖拽位移（px）
    var enter by mutableFloatStateOf(0f) // 进入弹簧：1=刚就位（偏下偏小），0=回正
    var active by mutableFloatStateOf(0f) // 拖动激活权重：1=手指按住正在拖，0=静止
    var scrubbing by mutableStateOf(false) // 右侧滑轨拖拽中
    var scrubFrac by mutableFloatStateOf(0f) // 滑轨当前纵向比例 0..1
}

/** 给 Java 侧用的单 int 回调。 */
fun interface DeckIntSink {
    fun accept(v: Int)
}

/** 右滑「完成」回调：返回 true 表示这块板从栈里移除。 */
fun interface DeckCardSwipe {
    fun onSwipe(card: DeckCard): Boolean
}

/**
 * 看板动效常量集中处：真机上边滑边改参数，不用散落在手势和渲染代码里。
 * 调参顺序：先 FLIP_THRESHOLD（翻页手感），再 MAX_FOCUS_TILT / MAX_NEIGHBOR_TILT（弧面强弱），
 * 最后 CARD_SPACING_DP / CAMERA_DISTANCE_DP（间距与透视）。
 */
object DeckMotionConfig {
    /** 慢拖位移占卡高比例，超过即翻页，不到回弹回原卡；0.12 ≈ 轻推一小段 */
    const val FLIP_THRESHOLD = 0.12f
    /** 轻甩速度（px/s）：超过即按方向直接翻页，不必拖到位移阈值 */
    const val FLICK_VELOCITY = 260f
    /** 焦点卡拖动最大俯仰角（度），克制不把文字掰斜 */
    const val MAX_FOCUS_TILT = 12f
    /** 邻卡弧面最大倾角（度） */
    const val MAX_NEIGHBOR_TILT = 18f
    /** 看板垂直间隙（dp） */
    const val CARD_SPACING_DP = 4f
    /** 相机距离（dp），越小透视汇聚越强 */
    const val CAMERA_DISTANCE_DP = 1300f
    /** fractional pos → motionWeight 斜率：静止整数位=0，拖动/惯性小数位→1 */
    const val MOTION_RISE = 2.2f
    /** 焦点卡位移→俯仰放大倍数：小位移也能看出弯折 */
    const val FOCUS_LEAN = 3.5f
}

/**
 * 看板容器。
 *
 * 手势裁决（上下拖动 = 3D 滚轮，左右拖动 = 完成/延后/换页）仍在 FrameLayout 的
 * onInterceptTouchEvent 里完成：ViewGroup 拦截后内层 View 会收到 CANCEL，不会出现
 * 「拖完之后又触发一次点击」。拦截之后只改一个 float，透视、倾角、露边、右侧胶囊
 * 指示器全部由 Compose 从这个 pos 推导，不再手工同步前/中/后三张卡的引用。
 */
class DeckView(context: Context) : FrameLayout(context) {

    val state = DeckState()
    val cards: SnapshotStateList<DeckCard> = mutableStateListOf()

    private var onCardSwipe: DeckCardSwipe? = null
    private var onTabSwipe: DeckIntSink? = null
    private var onIndex: DeckIntSink? = null

    private var downX = 0f
    private var downY = 0f
    private var startPos = 0f
    private var lastIdx = -1
    private var axis = 0                     // 0 未定 / 1 横 / 2 竖 / 3 右侧滑轨
    private var inRail = false
    internal var scrubTargetPos = 0f
    private var tracking = false
    private var tracker: VelocityTracker? = null
    private var anim: ValueAnimator? = null

    private val slop = 6f * resources.displayMetrics.density
    private val peekPx = 10f * resources.displayMetrics.density
    private val railHitPx = 30f * resources.displayMetrics.density

    private var undoBar: View? = null

    private val compose: ComposeView
    private var host: HostSavedLifecycle? = null

    // 自带 Recomposer：宿主是原生 Activity，不能依赖窗口级 Recomposer 的查找，
    // 否则 ComposeView 换父容器 / 重建时会出现「重组了但画面不刷新」。
    private var uiScope = CoroutineScope(AndroidUiDispatcher.Main + Job())
    private var recomposer = Recomposer(uiScope.coroutineContext)

    init {
        clipChildren = false
        clipToPadding = false
        compose = ComposeView(context)
        compose.clipChildren = false
        compose.clipToPadding = false
        addView(compose, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        uiScope.launch { recomposer.runRecomposeAndApplyChanges() }
        compose.setParentCompositionContext(recomposer)
        compose.setContent { DeckContent(this) }
    }

    // ---- 装载 -----------------------------------------------------------

    fun addCard(card: DeckCard) {
        cards.add(card)
    }

    fun clearCards() {
        cards.clear()
        state.pos = 0f
        state.dx = 0f
        state.enter = 0f
    }

    fun cardCount(): Int = cards.size

    /** 环形索引：pos 不设上下界，取模回到 0..n-1。 */
    fun currentIndex(): Int {
        val n = cards.size
        if (n == 0) return 0
        return ((state.pos.roundToInt() % n) + n) % n
    }

    fun setCardSwipeListener(l: DeckCardSwipe?) { onCardSwipe = l }

    fun setTabSwipeListener(l: DeckIntSink?) { onTabSwipe = l }

    fun setIndexListener(l: DeckIntSink?) { onIndex = l }

    /** 停在某块板上；animated=false 用于恢复上次位置。 */
    fun show(index: Int, animated: Boolean) {
        val n = cards.size
        if (n == 0) return
        var target = (((index % n) + n) % n).toFloat()
        // 环形：走最近的一圈，避免从 0 绕回末尾时倒着转一整轮
        if (animated && abs(target - state.pos) > n / 2f) {
            target += if (target < state.pos) n.toFloat() else -n.toFloat()
        }
        cancelAnim()
        if (!animated) {
            state.pos = target
            state.dx = 0f
            notifyIndex()
            return
        }
        animateTo(state.pos, target) { notifyIndex() }
    }

    /**
     * 飞出/重建后新顶卡的进入弹簧：从偏下 24dp、缩小 4% 用 200ms 平滑回正，
     * 替代之前的瞬间瞬移。轻阻尼 Decelerate，不来回晃。
     */
    fun playEnterSpring() {
        cancelAnim()
        state.enter = 1f
        anim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { state.enter = it.animatedValue as Float }
            start()
        }
    }

    private fun notifyIndex() {
        val i = currentIndex()
        if (i != lastIdx) {
            lastIdx = i
            onIndex?.accept(i)
        }
    }

    /** 卡片飞出之后底部的「撤销」条，4 秒后自动消失。 */
    fun showUndo(text: String, onUndo: Runnable) {
        undoBar?.let { removeView(it) }
        val c = context
        val bar = android.widget.LinearLayout(c)
        bar.orientation = android.widget.LinearLayout.HORIZONTAL
        bar.gravity = android.view.Gravity.CENTER_VERTICAL
        bar.background = Ui.round(c, 14f, 0xFF1C2230.toInt(), 0xFF2C3446.toInt())
        bar.setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 8f), Ui.dp(c, 10f))
        bar.addView(Ui.tv(c, text, 12.5f, 0xFFE8EDF5.toInt()),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val undo = Ui.tv(c, "撤销", 12.5f, 0xFF7FA3E0.toInt())
        undo.setPadding(Ui.dp(c, 12f), Ui.dp(c, 6f), Ui.dp(c, 12f), Ui.dp(c, 6f))
        undo.setOnClickListener {
            removeView(bar)
            if (undoBar === bar) undoBar = null
            onUndo.run()
        }
        bar.addView(undo, Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val lp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.gravity = android.view.Gravity.BOTTOM
        lp.setMargins(Ui.dp(c, 14f), 0, Ui.dp(c, 14f), Ui.dp(c, 12f))
        addView(bar, lp)
        bar.alpha = 0f
        bar.animate().alpha(1f).setDuration(140).start()
        undoBar = bar
        postDelayed({
            if (undoBar === bar) {
                bar.animate().alpha(0f).setDuration(160).withEndAction {
                    if (undoBar === bar) {
                        removeView(bar)
                        undoBar = null
                    }
                }.start()
            }
        }, 4200)
    }

    // ---- 手势 -----------------------------------------------------------

    /** 告诉外层的 SwipeFrame：这次手势别拿去切 tab。 */
    private fun blockTabSwipe(block: Boolean) {
        var p: android.view.ViewParent? = parent
        while (p != null) {
            if (p is HomeActivity.TabSwipeBlocker) {
                p.setBlockTabSwipe(block)
                return
            }
            p = p.parent
        }
    }

    private fun cardAt(i: Int): DeckCard? =
            cards.getOrNull(i.coerceIn(0, maxOf(0, cards.size - 1)))

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                startPos = state.pos
                axis = 0
                inRail = width > 0 && ev.x >= width - railHitPx && cards.size > 1
                tracking = false
                blockTabSwipe(inRail || cardAt(currentIndex())?.dismissible == true)
                if (tracker == null) tracker = VelocityTracker.obtain()
                tracker?.clear()
                tracker?.addMovement(ev)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracking) return true
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                if (inRail && dy > slop * 0.35f && dy >= dx * 0.8f && cards.size > 1) {
                    startRailScrub(ev.y)
                    return true
                }
                if (dy > slop && dy > dx * 1.1f && cards.size > 1) {
                    axis = 2
                    tracking = true
                    state.active = 1f
                    return true
                }
                if (dx > slop * 1.4f && dx > dy * 1.1f && cards.isNotEmpty()) {
                    axis = 1
                    tracking = true
                    state.active = 1f
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun startRailScrub(y: Float) {
        cancelAnim()
        val n = cards.size
        if (n > 1) {
            state.pos = ((state.pos % n) + n) % n
        }
        axis = 3
        tracking = true
        state.scrubbing = true
        state.active = 1f
        updateRailScrub(y)
    }

    private fun updateRailScrub(y: Float) {
        val n = cards.size
        if (n <= 1 || height <= 0) return
        val top = height * 0.14f
        val span = (height * 0.72f).coerceAtLeast(1f)
        val frac = ((y - top) / span).coerceIn(0f, 1f)
        state.scrubFrac = frac
        scrubTargetPos = frac * (n - 1)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        tracker?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (inRail) {
                    startRailScrub(ev.y)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (axis == 3) {
                    updateRailScrub(ev.y)
                } else if (axis == 2) {
                    val step = (height - peekPx).coerceAtLeast(1f)
                    // 环形看板：pos 可以无限往下/往上，渲染时按取模折叠
                    state.pos = startPos - (ev.y - downY) / step
                } else if (axis == 1) {
                    state.dx = ev.x - downX
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracker?.computeCurrentVelocity(1000, Float.MAX_VALUE)
                val vx = tracker?.xVelocity ?: 0f
                val vy = tracker?.yVelocity ?: 0f
                tracker?.clear()
                tracking = false
                inRail = false
                if (axis == 3) {
                    state.scrubbing = false
                    val target = scrubTargetPos.roundToInt().coerceIn(0, maxOf(0, cards.size - 1)).toFloat()
                    animateTo(state.pos, target) { notifyIndex() }
                } else {
                    state.active = 0f
                    if (axis == 2) settleVertical(vy) else if (axis == 1) settleHorizontal(vx)
                }
                axis = 0
                blockTabSwipe(false)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun settleVertical(vy: Float) {
        val p = state.pos
        val disp = p - startPos
        var target: Float
        when {
            // 轻甩：速度过线直接按方向翻一页（与慢拖同向：disp>0 为下一页）
            abs(vy) > DeckMotionConfig.FLICK_VELOCITY -> {
                target = p.roundToInt() - sign(vy).toFloat()
                state.active = 1f
            }
            // 慢拖：位移过 1/8 卡高即翻页，不到回弹回原卡
            disp > DeckMotionConfig.FLIP_THRESHOLD -> target = floor(startPos) + 1f
            disp < -DeckMotionConfig.FLIP_THRESHOLD -> target = ceil(startPos) - 1f
            else -> target = startPos.roundToInt().toFloat()
        }
        if (target == p) {
            notifyIndex()
            return
        }
        animateTo(p, target) { notifyIndex() }
    }

    private fun settleHorizontal(vx: Float) {
        val w = width.toFloat().coerceAtLeast(1f)
        val card = cardAt(currentIndex()) ?: return
        if (state.dx == 0f) return
        val flung = abs(vx) > 900f
        val far = abs(state.dx) > w * 0.28f

        if (far || flung) {
            val toRight = state.dx > 0f
            flyOut(if (toRight) w else -w) {
                if (card.dismissible) {
                    if (toRight) {
                        if (onCardSwipe?.onSwipe(card) == true) removeCard(card)
                    } else {
                        moveToEnd(card)
                    }
                } else {
                    // 不可消：横向意图是换页
                    onTabSwipe?.accept(if (toRight) -1 else 1)
                }
                state.dx = 0f
            }
            return
        }
        animateDx(state.dx, 0f, 200)
    }

    private fun removeCard(card: DeckCard) {
        val i = cards.indexOf(card)
        if (i < 0) return
        val cur = currentIndex()
        cards.removeAt(i)
        val n = cards.size
        state.pos = if (n == 0) 0f else cur.coerceAtMost(n - 1).toFloat()
        notifyIndex()
    }

    /** 左滑「延后」：把这块板挪到队尾，位置跟过去。 */
    private fun moveToEnd(card: DeckCard) {
        val i = cards.indexOf(card)
        if (i < 0 || i == cards.size - 1) return
        val cur = currentIndex()
        cards.removeAt(i)
        cards.add(card)
        // 挪完之后，之前看的那张往后错了一位
        animateTo(state.pos, (if (i < cur) cur - 1 else cur).coerceAtMost(cards.size - 1).toFloat()) { notifyIndex() }
    }

    private fun cancelAnim() {
        anim?.cancel()
        anim = null
    }

    private fun flyOut(to: Float, done: () -> Unit) {
        cancelAnim()
        val from = state.dx
        anim = ValueAnimator.ofFloat(from, to).apply {
            duration = 210
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { state.dx = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { done() }
            })
            start()
        }
    }

    private fun animateDx(from: Float, to: Float, ms: Long) {
        cancelAnim()
        anim = ValueAnimator.ofFloat(from, to).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener { state.dx = it.animatedValue as Float }
            start()
        }
    }

    private fun animateTo(from: Float, to: Float, done: (() -> Unit)? = null) {
        cancelAnim()
        anim = ValueAnimator.ofFloat(from, to).apply {
            duration = 240
            // 平滑 ease-out，不用 Overshoot 过冲——过冲会让位置来回弹，看着像抖动
            interpolator = android.view.animation.PathInterpolator(0.3f, 0f, 0.2f, 1f)
            addUpdateListener { state.pos = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    state.pos = to
                    state.active = 0f
                    done?.invoke()
                }
            })
            start()
        }
    }

    // ---- 生命周期（宿主是原生 Activity，没有 AndroidX 生命周期，这里补一个）----

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (recomposer.currentState.value == Recomposer.State.ShutDown) {
            uiScope = CoroutineScope(AndroidUiDispatcher.Main + Job())
            recomposer = Recomposer(uiScope.coroutineContext)
            uiScope.launch { recomposer.runRecomposeAndApplyChanges() }
            compose.setParentCompositionContext(recomposer)
        }
        val h = HostSavedLifecycle()
        h.start()
        host = h
        attachOwner(h)
    }

    /**
     * Compose 的 WindowRecomposer 会从「当前视图子树的根」向上找 LifecycleOwner，
     * 而宿主是原生 Activity（没有 AndroidX 生命周期），所以沿着父链一路补上，
     * 直到某个祖先自己已经能解析出 owner 为止。
     */
    private fun attachOwner(h: HostSavedLifecycle) {
        compose.setViewTreeLifecycleOwner(h)
        compose.setViewTreeSavedStateRegistryOwner(h)
        var v: View? = this
        while (v != null) {
            if (v.findViewTreeLifecycleOwner() != null) break
            v.setViewTreeLifecycleOwner(h)
            v.setViewTreeSavedStateRegistryOwner(h)
            v = v.parent as? View
        }
    }

    override fun onDetachedFromWindow() {
        cancelAnim()
        recomposer.cancel()
        tracker?.recycle()
        tracker = null
        host?.destroy()
        host = null
        super.onDetachedFromWindow()
    }
}

private class HostSavedLifecycle : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    private var restored = false

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

    fun start() {
        if (!restored) {
            controller.performRestore(null)
            restored = true
        }
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        if (registry.currentState != Lifecycle.State.DESTROYED) {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }
}

// ---- Compose 渲染 ------------------------------------------------------

@Composable
private fun DeckContent(deck: DeckView) {
    val st = deck.state
    val dens = LocalDensity.current
    var size by remember { mutableStateOf(IntSize.Zero) }
    val dragZoom by animateFloatAsState(
        targetValue = if (st.active > 0.5f) 1f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
        label = "deckZoom"
    )

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                                .onSizeChanged { size = it }
        ) {
            val h = size.height.toFloat()
            val w = size.width.toFloat()
            val n = deck.cards.size
            if (h <= 0f || w <= 0f || n == 0) return@Box

                        val peek = with(dens) { 14.dp.toPx() }
                        val gap = with(dens) { DeckMotionConfig.CARD_SPACING_DP.dp.toPx() }
                        // 底部不再留层叠边距，卡片占满更多纵向空间
                        val cardH = (h - peek - gap).coerceAtLeast(1f)
            // 位置步进 = 卡高 + 间隙，相邻看板之间留出缝，不再首尾相连
            val stepDown = cardH + gap
            val p = st.pos
            // 相机距离取自配置，越小透视汇聚越强
            val cameraPx = DeckMotionConfig.CAMERA_DISTANCE_DP * dens.density

            fun wrapDelta(raw: Float): Float {
                if (n <= 1) return raw
                var d = raw % n
                if (d > n / 2f) d -= n
                if (d < -n / 2f) d += n
                return d
            }

            val retreat = (1f - abs(st.dx) / w * 1.7f).coerceIn(0f, 1f)

            (0 until n)
                .map { it to wrapDelta(it - p) }
                .filter { abs(it.second) <= 2.5f }
                .sortedByDescending { abs(it.second) }
                .forEach { (i, d) ->
                    key(deck.cards[i]) {
                        // 当前卡 = 离最近整数位最近的那张（pos 是环形的，不能只看 abs(d)<0.02）
                        val nearInt = abs(d - kotlin.math.round(d))
                        val here = nearInt < 0.03f
                        val dx = if (here) st.dx else 0f
                        val absD = abs(d)
                        val fl = floor(absD)
                        val fr = absD - fl
                        // 弧面压缩：整数位保持整卡间距，小数位 sin 加速，
                        // 模拟滚筒切线处纵向投影变短（中间跟手、边缘收敛）
                        val eased = fl + sin(fr * (Math.PI.toFloat() / 2f))
                        // motionWeight：手指一按住拖动立刻=1（弧面激活），
                        // 惯性/落定由位置小数位接力，静止=0（平整克制）
                        val posFrac = abs(p - kotlin.math.round(p)) * DeckMotionConfig.MOTION_RISE
                        val motionWeight = maxOf(posFrac, st.active, dragZoom).coerceIn(0f, 1f)
                        // 静止层叠：邻卡只露一条窄边，层层错开在当前卡上下缘；
                        // 拖动时按 motionWeight 滑入滚轨位置，整体先微缩以同时看清上下卡片
                        val layerK = floor(absD).toInt() + 1
                        val peekStrip = with(dens) { 5.dp.toPx() }
                        val yRest = if (d < 0f) sign(d) * layerK * peekStrip else 0f
                        val yDrag = stepDown * 0.80f * sign(d) * eased
                        val y = yRest + (yDrag - yRest) * motionWeight
                        val away = min(absD, 1f)
                        val focused = absD < 0.5f
                        // 焦点卡：静止正立；拖动时按位移放大俯仰，小位移也看得出弯折
                        val focusTilt = ((d - kotlin.math.round(d)) * DeckMotionConfig.FOCUS_LEAN *
                                -DeckMotionConfig.MAX_FOCUS_TILT * motionWeight)
                                .coerceIn(-DeckMotionConfig.MAX_FOCUS_TILT, DeckMotionConfig.MAX_FOCUS_TILT)
                        // 邻卡：弧面倾角随 motionWeight 升起，静止完全水平隐藏
                        val neighborTilt = -(if (d < 0f) -1f else 1f) * away *
                                DeckMotionConfig.MAX_NEIGHBOR_TILT * motionWeight
                        val rotX = if (focused) focusTilt else neighborTilt
                        // 纵深缩放：滚动时先将当前卡及邻卡整体缩小（约 0.86x），松手选中后弹簧放大回 1.0x
                        val zoomOut = 1f - 0.14f * dragZoom
                        val scaleRest = 1f - 0.035f * layerK
                        val scaleDrag = (1f - 0.12f * absD * motionWeight) * zoomOut
                        val scale = scaleRest + (scaleDrag - scaleRest) * motionWeight
                        // 进入弹簧：焦点卡从偏下 24dp、小 4% 回正
                        val enter = st.enter
                        val enterY = if (focused) enter * with(dens) { 24.dp.toPx() } else 0f
                        val enterScale = if (focused) 1f - 0.04f * enter else 1f
                        val shade = 1f - 0.16f * away
                        // 邻卡渐显：静止上方只露 5dp 细边（不露标题），拖动/微缩时直接淡出上下邻卡
                        val restFade = when {
                            focused -> 1f
                            d < 0f -> 0.55f.pow(layerK)
                            else -> 0f
                        }
                        val neighborFade = maxOf(((nearInt - 0.02f) / 0.18f).coerceIn(0f, 1f), dragZoom * 0.9f) *
                                (0.92f * motionWeight)
                        val cardAlpha = if (focused) 1f else shade * retreat * maxOf(restFade, neighborFade)
                        val boxAlpha = 1f
                        val z = 2f - abs(d)
                        Box(
                            Modifier
                                .align(Alignment.Center)
                                .zIndex(z)
                                .fillMaxWidth()
                                .height(with(dens) { cardH.toDp() })
                        ) {
                            if (here && dx != 0f) {
                                val right = dx > 0f
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(
                                            if (right) Color(0xFF2F6B4F) else Color(0xFF6B5230),
                                            RoundedCornerShape(20.dp)
                                        ),
                                    contentAlignment = if (right) Alignment.CenterStart
                                    else Alignment.CenterEnd
                                ) {
                                    BasicText(
                                        text = if (right) "✓  标记已完成" else "→  稍后处理",
                                        modifier = Modifier.padding(
                                            start = if (right) 26.dp else 0.dp,
                                            end = if (right) 0.dp else 26.dp
                                        ),
                                        style = TextStyle(
                                            color = if (right) Color(0xFFE6F4EC) else Color(0xFFF6EBD7),
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    )
                                }
                            }
                            AndroidView(
                                factory = {
                                    val host = FrameLayout(deck.context)
                                    val card = deck.cards[i].view
                                    (card.parent as? ViewGroup)?.removeView(card)
                                    host.addView(card, FrameLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT))
                                    host
                                },
                                // AndroidView 里的内容是由 View 树自己绘制的，
                                // Compose 的 graphicsLayer 变换不会作用到它，
                                // 所以 3D 变换必须直接写在承载它的 View 上。
                                update = { host ->
                                    host.pivotX = host.width / 2f
                                    // 邻卡绕靠近滚筒的那条边旋转：下方卡绕顶边、上方卡绕底边；
                                    // 焦点卡保持中心轴，避免倾斜时中心漂移
                                    host.pivotY = when {
                                        focused -> host.height / 2f
                                        d > 0f -> 0f
                                        else -> host.height.toFloat()
                                    }
                                    host.translationY = y + enterY
                                    host.translationX = dx
                                    host.rotationX = rotX
                                    // 右滑时卡片绕 Y 轴倾斜飞出，越拉越斜；顺手轻微缩小
                                    host.rotationY = if (here) -dx / w * 16f else 0f
                                    host.rotation = if (here) dx / w * 3.5f else 0f
                                    val dragScale = (if (here && dx != 0f)
                                        scale * (1f - abs(dx) / w * 0.10f) else scale) * enterScale
                                    host.scaleX = dragScale
                                    host.scaleY = dragScale
                                    host.alpha = cardAlpha * boxAlpha
                                    host.cameraDistance = cameraPx
                                    host.translationZ = z
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
        }

        // ---- 右侧独立指示器（支持上下拖拽快切 + 3D 滚轮连动）----
        val n2 = deck.cards.size
        LaunchedEffect(st.scrubbing) {
            if (!st.scrubbing) return@LaunchedEffect
            var lastTickIdx = deck.currentIndex()
            while (st.scrubbing) {
                withFrameNanos {
                    val diff = deck.scrubTargetPos - st.pos
                    if (abs(diff) < 0.002f) {
                        st.pos = deck.scrubTargetPos
                    } else {
                        st.pos += diff * 0.28f
                    }
                    val cur = deck.currentIndex()
                    if (cur != lastTickIdx) {
                        lastTickIdx = cur
                        deck.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            }
        }
        if (n2 > 1) {
            val curIdx = (((st.pos.roundToInt() % n2) + n2) % n2) + 1
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .width(24.dp)
                    .fillMaxHeight()
                    .graphicsLayer { translationX = 0f },
                contentAlignment = Alignment.Center
            ) {
                Canvas(Modifier.fillMaxHeight(0.72f).width(24.dp)) {
                    val p2 = deck.state.pos
                    val dotW = if (st.scrubbing) 5.dp.toPx() else 4.dp.toPx()
                    val minH = 4.dp.toPx()
                    val maxH = if (st.scrubbing) 18.dp.toPx() else 14.dp.toPx()
                    val gap = 5.dp.toPx()
                    val pw = ((p2 % n2) + n2) % n2
                    fun wgtOf(i: Int): Float {
                        val raw = abs(i - pw)
                        val dist = min(raw, n2 - raw)
                        return (1f - dist).coerceIn(0f, 1f)
                    }
                    val heights = (0 until n2).map { i -> minH + (maxH - minH) * wgtOf(i) }
                    val total = heights.sum() + gap * (n2 - 1)
                    var y = (this.size.height - total) / 2f
                    val cx = this.size.width / 2f
                    if (st.scrubbing) {
                        drawRoundRect(
                            color = Color(0x227FA3E0),
                            topLeft = Offset(cx - 7.dp.toPx(), 0f),
                            size = Size(14.dp.toPx(), this.size.height),
                            cornerRadius = CornerRadius(7.dp.toPx())
                        )
                    }
                    heights.forEachIndexed { i, hh ->
                        drawRoundRect(
                            color = lerp(Color(0xFF39414F), Color(0xFF7FA3E0), wgtOf(i)),
                            topLeft = Offset(cx - dotW / 2f, y),
                            size = Size(dotW, hh),
                            cornerRadius = CornerRadius(dotW / 2f)
                        )
                        y += hh + gap
                    }
                }
            }
            if (st.scrubbing && size.height > 0) {
                val bubbleYDp = with(dens) {
                    val topPx = size.height * 0.14f
                    val spanPx = size.height * 0.72f
                    (topPx + st.scrubFrac * spanPx - 14.dp.toPx()).coerceIn(8f, size.height - 32.dp.toPx()).toDp()
                }
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 12.dp)
                        .offset(y = bubbleYDp)
                        .background(Color(0xE61F293A), RoundedCornerShape(10.dp))
                        .border(1.dp, Color(0xFF5A85D6), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    BasicText(
                        text = "$curIdx / $n2",
                        style = TextStyle(
                            color = Color(0xFFEEF2F8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
            }
        }
    }
}
