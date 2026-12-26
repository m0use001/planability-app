package app.ui.common

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 全局动效规范 —— **动效改造的唯一真相源**（M3 Expressive 弹簧体系）。
 * 从手机端 `ui/common/Motion.kt`（314 行）直译，P1。
 *
 * 桌面差异（仅两处，别抄回手机版）：
 *  1. 无 `android.provider.Settings` 减弱动画检查——桌面没有该开关，wobbleOn 直接执行；
 *  2. 无触感（Haptics）——档位↔触感对照表不适用，触感语义归调用点（桌面同样无）。
 *
 * 三档从 `MotionScheme.expressive()` 取官方弹簧（CMP 1.13.0 的 material3 已公开，
 * 桌面侧 AppTheme 已在用）：
 *
 * | 档 | 官方规格 | dampingRatio / stiffness | 用在哪 |
 * |---|---|---|---|
 * | quick | fastSpatial | 0.6 / 800 | 收起/取消/看门狗回弹——起步最猛、轻微过冲 |
 * | standard | defaultSpatial | 0.8 / 380 | 二级 tab/分段内容、展开、子页程序化关闭 |
 * | emphasized | slowSpatial | 0.8 / 200 | 弹层进入、大块位移——慢、有分量、收尾轻过冲 |
 *
 * 透明度/颜色这类**非空间**动画走 effects 规格（critical damping）——官方口径
 * "位移可以过冲、透明度不许闪"。
 */
object Motion {

    /** 官方 expressive 弹簧的唯一来源。 */
    private val expressive = MotionScheme.expressive()

    /** 微反馈档（≈120ms 沉降）—— 收起、取消、看门狗回弹。 */
    const val quickMs = 120

    /** 常规档（≈180ms 沉降）—— 二级 tab/分段切换、展开、子页程序化关闭。 */
    const val standardMs = 180

    /** 强调档（≈300ms 沉降）—— 弹层进入等大块位移。 */
    const val emphasizedMs = 300

    /**
     * wobble 档（≈200ms 沉降）—— 状态翻转的一次性「抖一下」。**过冲强度档**，
     * 不是节奏档（MediumBouncy 级 0.5/380，冲过头、回弹一次再落定）。
     * 红线沿用手机端：一个触发时刻只配一次 wobble；只碰 scale/位移/尺寸。
     */
    const val wobbleMs = 200

    /** 常规缓动 = Material 标准曲线（FastOutSlowIn）。对照/备用。 */
    val standardEasing: Easing = FastOutSlowInEasing

    /** 强调缓动 = Material emphasized 曲线 (0.2, 0, 0, 1)。对照/备用。 */
    val emphasizedEasing: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** quick 档弹簧（fastSpatial）—— 收起/回弹/纯位移类微反馈。 */
    fun quick(): FiniteAnimationSpec<Float> = expressive.fastSpatialSpec()

    /** standard 档弹簧（defaultSpatial）—— 二级 tab、分段、展开。 */
    fun standard(): FiniteAnimationSpec<Float> = expressive.defaultSpatialSpec()

    /** emphasized 档弹簧（slowSpatial）—— 弹层进入等大面积动效。 */
    fun emphasized(): FiniteAnimationSpec<Float> = expressive.slowSpatialSpec()

    /** wobble 档弹簧 —— 一次性「抖一下」；唯一调用入口是 [Modifier.wobbleOn]。 */
    fun wobble(): FiniteAnimationSpec<Float> = spring(dampingRatio = 0.5f, stiffness = 380f)

    /**
     * 页级横滑弹簧 —— **临界阻尼（1.0，零过冲）** + defaultSpatial 同款刚度（380）。
     * 整屏页面位移不过冲：过冲 = 先滑过头露出隔壁页再弹回 =「不稳」。
     */
    fun pageSlide(): FiniteAnimationSpec<Float> = spring(dampingRatio = 1f, stiffness = 380f)

    /** standard 档，按任意值类型取弹簧（IntOffset/IntSize 接口用）。 */
    fun <T> standardSpatial(): FiniteAnimationSpec<T> = expressive.defaultSpatialSpec()

    /** quick 档，按任意值类型取弹簧（Dp 版给非 Float 尺寸）。 */
    fun <T> quickSpatial(): FiniteAnimationSpec<T> = expressive.fastSpatialSpec()

    /** 容器尺寸弹簧（泛型）—— SizeTransform / animateContentSize 的标准接法。 */
    fun <T> sizeSpring(): FiniteAnimationSpec<T> = expressive.defaultSpatialSpec()

    /** quick 档 effects（fastEffects 1.0/3800）——透明度类"快淡出/快淡入"。 */
    fun quickEffects(): FiniteAnimationSpec<Float> = expressive.fastEffectsSpec()

    /** standard 档 effects（defaultEffects 1.0/1600）——透明度类标准淡入淡出。 */
    fun standardEffects(): FiniteAnimationSpec<Float> = expressive.defaultEffectsSpec()

    /** effects 档，按任意值类型取弹簧（Color 动画用）。 */
    fun <T> effects(): FiniteAnimationSpec<T> = expressive.defaultEffectsSpec()

    /**
     * 展开进场 = 淡入（不过冲）+ 纵向展开（带弹性落位）。
     * 只淡入的话内容第一帧占满高度 =「闪现」；expandVertically 让下面的卡片被**推**下去。
     */
    val expandIn: EnterTransition =
        fadeIn(expressive.defaultEffectsSpec()) +
            expandVertically(expressive.defaultSpatialSpec())

    /**
     * 收起出场 = 纵向收缩（fastSpatial）+ 淡出（fastEffects）。
     * 收起比展开快是故意的：回到原状，"干脆消失"更利索。
     */
    val collapseOut: ExitTransition =
        shrinkVertically(expressive.fastSpatialSpec()) +
            fadeOut(expressive.fastEffectsSpec())

    /** 内容尺寸变化（Modifier.animateContentSize）用 spring。 */
    val contentSize: FiniteAnimationSpec<IntSize> = sizeSpring()
}

/**
 * 弹层/对话框的统一进入：快速淡入 + 轻微上移落位（standard 档 ≈180ms）。
 * 官方速度表把「部分遮挡屏幕的组件」归 Default 档；不做缩放（规范明文
 * "Scale and z-axis motion is avoided"）。只做进场不出场（出场拦 onDismiss 会改交互语义）。
 */
fun Modifier.motionEnter(): Modifier = composed {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, Motion.standard()) }
    graphicsLayer {
        val p = progress.value.coerceIn(0f, 1f)
        alpha = p
        translationY = 8.dp.toPx() * (1f - p)
    }
}

/**
 * 按压缩放反馈（M3E 的 "squish"）：按住缩到 [pressedScale]，松手回弹。
 * 自包含指针检测（不走 InteractionSource）；手感 = quick 弹簧。
 *
 * **摆放铁律**（手机端实测踩过）：graphicsLayer 挂裸卡片链时必须放在 `.clip()` **之前**
 * ——放后面只缩得到文字、缩不到底块。
 */
fun Modifier.pressScale(pressedScale: Float = 0.96f): Modifier = composed {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = Motion.quick(),
        label = "pressScale"
    )
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            pressed = true
            waitForUpOrCancellation()
            pressed = false
        }
    }.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 编辑器等子页的**内容错峰进场**（手机 M3ETitleBar.editorContentEnter 直译，第八批）：
 * 顶栏立即在场，正文 **8dp 短上滑 + 快淡入**——全局 32dp 上滑会把「标题」字段带着飞进来
 * （用户点名）；8dp 短到读不出飞入，只有一层「轻轻落定」。
 * alpha 走 quickEffects（透明度不过冲），位移走 quick 弹簧。
 */
fun Modifier.editorContentEnter(): Modifier = composed {
    val alpha = remember { Animatable(0f) }
    val rise = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        launch { alpha.animateTo(1f, Motion.quickEffects()) }
        launch { rise.animateTo(0f, Motion.quick()) }
    }
    graphicsLayer {
        this.alpha = alpha.value
        translationY = 8.dp.toPx() * rise.value
    }
}

/**
 * 一次性「抖一下」：[trigger] 变化时 scale 沿 wobble 弹簧做 1 → [scaleTo] → 1 往返。
 * 首次组合不抖（seen 门闩）。桌面无减弱动画开关，直接执行。
 * [scaleTo] 合理范围 1.03~1.10。摆放铁律同 [pressScale]。
 */
fun Modifier.wobbleOn(trigger: Any?, scaleTo: Float = 1.06f): Modifier = composed {
    val scale = remember { Animatable(1f) }
    val seen = remember { mutableStateOf(false) }
    LaunchedEffect(trigger) {
        if (!seen.value) {
            seen.value = true
            return@LaunchedEffect
        }
        scale.snapTo(1f)
        scale.animateTo(scaleTo, Motion.wobble())
        scale.animateTo(1f, Motion.wobble())
    }
    graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }
}
