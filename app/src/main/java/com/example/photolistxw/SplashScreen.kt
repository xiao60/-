package com.example.photolistxw

import android.app.Activity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 启动页品牌色：靛蓝紫渐变，与 res/values/colors.xml 中的 splash_* 保持一致 */
private val SplashStart = Color(0xFF3D49E0)
private val SplashMid = Color(0xFF5663FF)
private val SplashEnd = Color(0xFF6A78FF)
private val SplashTeal = Color(0xFF0E9F9A)

/**
 * Photo-ListXW 品牌启动页：
 * - 靛蓝紫渐变背景 + 两处柔光光斑装饰；
 * - 中央玻璃质感圆角图标（叠放照片卡片 Logo）弹性缩放入场；
 * - 应用名「Photo-ListXW」与副标题「本地相册 · 局域网共享」淡入上移；
 * - 底部进度条与「正在加载相册…」提示，约 1.4 秒后淡出进入主界面。
 */
@Composable
internal fun BrandSplashScreen(onFinish: () -> Unit) {
    val background = remember {
        Brush.linearGradient(
            colors = listOf(SplashStart, SplashMid, SplashEnd),
            start = Offset(0f, 0f),
            end = Offset(1200f, 2200f),
        )
    }

    // 启动页期间状态栏使用浅色图标，退出时恢复原样
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val previous = controller?.isAppearanceLightStatusBars
        controller?.isAppearanceLightStatusBars = false
        onDispose {
            if (previous != null) controller.isAppearanceLightStatusBars = previous
        }
    }

    val logoAlpha = remember { Animatable(0f) }
    val logoScale = remember { Animatable(0.78f) }
    val titleAlpha = remember { Animatable(0f) }
    val titleShift = remember { Animatable(26f) }
    val barProgress = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        launch { logoAlpha.animateTo(1f, tween(420, easing = FastOutSlowInEasing)) }
        launch { logoScale.animateTo(1f, spring(dampingRatio = 0.58f, stiffness = 240f)) }
        launch { barProgress.animateTo(1f, tween(1150, easing = FastOutSlowInEasing)) }
        delay(260)
        launch { titleAlpha.animateTo(1f, tween(420, easing = FastOutSlowInEasing)) }
        launch { titleShift.animateTo(0f, tween(460, easing = FastOutSlowInEasing)) }
        delay(1180)
        onFinish()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(background),
    ) {
        // 右上柔白光斑
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 110.dp, y = (-90).dp)
                .size(320.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.22f), Color.Transparent),
                    )
                ),
        )
        // 左下湖蓝绿光斑
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset(x = (-100).dp, y = 110.dp)
                .size(300.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(SplashTeal.copy(alpha = 0.38f), Color.Transparent),
                    )
                ),
        )

        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = (-56).dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(128.dp)
                    .graphicsLayer {
                        alpha = logoAlpha.value
                        scaleX = logoScale.value
                        scaleY = logoScale.value
                    }
                    .clip(RoundedCornerShape(34.dp))
                    .background(Color.White.copy(alpha = 0.15f))
                    .border(1.dp, Color.White.copy(alpha = 0.28f), RoundedCornerShape(34.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_splash_logo),
                    contentDescription = "Photo-ListXW",
                    modifier = Modifier.size(106.dp),
                )
            }

            Spacer(Modifier.height(26.dp))

            Text(
                text = "Photo-ListXW",
                color = Color.White,
                fontSize = 31.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.6.sp,
                modifier = Modifier.graphicsLayer {
                    alpha = titleAlpha.value
                    translationY = titleShift.value
                },
            )

            Spacer(Modifier.height(10.dp))

            Text(
                text = "本地相册 · 局域网共享",
                color = Color.White.copy(alpha = 0.86f),
                fontSize = 14.sp,
                letterSpacing = 2.4.sp,
                modifier = Modifier.graphicsLayer {
                    alpha = titleAlpha.value
                    translationY = titleShift.value * 0.75f
                },
            )

            Spacer(Modifier.height(18.dp))

            // 品牌三色点装饰（湖蓝绿 / 白 / 珊瑚橙）
            Row(
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(7.dp),
                modifier = Modifier.graphicsLayer { alpha = titleAlpha.value },
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(Color(0xFF7DD6D2)))
                Box(Modifier.size(6.dp).clip(CircleShape).background(Color.White))
                Box(Modifier.size(6.dp).clip(CircleShape).background(Color(0xFFFFB59E)))
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .width(132.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.22f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(barProgress.value)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White),
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "正在加载相册…",
                color = Color.White.copy(alpha = 0.74f),
                fontSize = 12.sp,
                letterSpacing = 1.sp,
            )
        }
    }
}