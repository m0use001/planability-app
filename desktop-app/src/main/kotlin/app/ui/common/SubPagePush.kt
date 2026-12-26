package app.ui.common

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith

/**
 * 子页钻入动画的**唯一一份过渡口径**（phone-c 2026-12-19 动效移植批）。
 *
 * 语义与手机 `ui/info/InfoCenterScreen.kt` v70h 一致：**只推主框内容**——
 * 进一级新内容从右滑入、旧内容向左让位（让位距离 1/3 宽）；返回反向。
 * 弹簧走 standard 档（defaultSpatial），淡入淡出走 effects 档——
 * 「位移可以过冲、透明度不许闪」的官方口径。
 *
 * 为什么收成一个函数：三处宿主（信息 tab 子页 / 我的页二级页 / 对话板落地↔对话）
 * 各写一份 transitionSpec 会漂（手机实测教训：三处各写导致缝与框错位）。
 *
 * 注意：[AnimatedContentScope] 不是 @Composable——调用方**不许**在 transitionSpec
 * lambda 里再调 composable 函数；方向（forward）由宿主在组合期算好传进来。
 */
fun subPageTransitionSpec(forward: Boolean): ContentTransform =
    if (forward) {
        (slideInHorizontally(Motion.standardSpatial()) { it } + fadeIn(Motion.quickEffects())) togetherWith
            (slideOutHorizontally(Motion.standardSpatial()) { -it / 3 } + fadeOut(Motion.quickEffects()))
    } else {
        (slideInHorizontally(Motion.standardSpatial()) { -it / 3 } + fadeIn(Motion.quickEffects())) togetherWith
            (slideOutHorizontally(Motion.standardSpatial()) { it } + fadeOut(Motion.quickEffects()))
    }