package app.clipsync.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.clipsync.R
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource

/** Inter (variable) so Medium/SemiBold come from one file. SF Pro is licensed for Apple platforms only. */
val Inter = FontFamily(
    listOf(400, 500, 600, 700).map { w ->
        Font(R.font.inter_variable, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
    },
)

object T {
    val title = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Bold, fontSize = 30.sp, letterSpacing = (-0.5).sp)
    val h = TextStyle(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
    val body = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 21.sp)
    val small = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 12.sp, letterSpacing = 0.2.sp)
    val mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
}

class Palette(val dark: Boolean) {
    val text = if (dark) Color(0xFFF4F6FB) else Color(0xFF0E1320)
    val sub = if (dark) Color(0xB3F4F6FB) else Color(0xA00E1320)
    val tint = if (dark) Color(0x40000000) else Color(0x2EFFFFFF)         // 25% black / ~18% white
    val base = if (dark) Color(0xFF0B0F1A) else Color(0xFFEAF0FF)
    val edge = if (dark) Color(0x33FFFFFF) else Color(0x66FFFFFF)
    val row = if (dark) Color(0x1FFFFFFF) else Color(0x80FFFFFF)           // list rows are tinted, not blurred
    val accent = Color(0xFF6C8CFF)
    val good = Color(0xFF3DDC97)
    val warn = Color(0xFFFFB454)
}

@Composable fun rememberPalette(): Palette { val d = isSystemInDarkTheme(); return remember(d) { Palette(d) } }

fun reducedMotion(ctx: Context): Boolean =
    Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/** Soft drifting colour blobs: gives the glass something to blur. */
@Composable
fun GlassBackground(hazeState: HazeState, p: Palette, modifier: Modifier = Modifier) {
    val still = reducedMotion(LocalContext.current)
    val t = rememberInfiniteTransition(label = "bg")
    val a = t.animateFloat(0f, 1f, infiniteRepeatable(tween(26000, easing = LinearEasing), RepeatMode.Reverse), label = "a")
    val b = t.animateFloat(1f, 0f, infiniteRepeatable(tween(34000, easing = LinearEasing), RepeatMode.Reverse), label = "b")
    Box(modifier.fillMaxSize().background(p.base).hazeSource(hazeState)) {
        Canvas(Modifier.fillMaxSize()) {
            val x = if (still) 0.5f else a.value
            val y = if (still) 0.5f else b.value
            fun blob(c: Color, cx: Float, cy: Float, r: Float) = drawCircle(
                Brush.radialGradient(listOf(c, Color.Transparent), center = Offset(cx, cy), radius = r), radius = r, center = Offset(cx, cy))
            blob(Color(0xFF5B8CFF).copy(alpha = if (p.dark) 0.55f else 0.65f), size.width * (0.15f + 0.5f * x), size.height * (0.12f + 0.2f * y), size.width * 0.8f)
            blob(Color(0xFFB45CFF).copy(alpha = if (p.dark) 0.45f else 0.5f), size.width * (0.85f - 0.4f * y), size.height * (0.55f + 0.2f * x), size.width * 0.75f)
            blob(Color(0xFF2FD3C0).copy(alpha = if (p.dark) 0.35f else 0.45f), size.width * (0.3f + 0.3f * y), size.height * (0.95f - 0.15f * x), size.width * 0.7f)
        }
    }
}

/** A blurred glass panel: 28 dp blur, tint, hairline border. Use for at most two or three panels at once. */
@Composable
fun Modifier.glass(state: HazeState, p: Palette, shape: Shape = RoundedCornerShape(26.dp)): Modifier = this
    .clip(shape)
    .hazeEffect(state) {
        style = HazeStyle(backgroundColor = p.base, tint = HazeTint(p.tint), blurRadius = 28.dp, noiseFactor = 0.04f)
    }
    .border(0.5.dp, p.edge, shape)
