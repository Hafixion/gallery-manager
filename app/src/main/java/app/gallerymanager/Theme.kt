package app.gallerymanager

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Palette: near-black base, one mint accent for "saved / good", amber for "needs attention". */
object C {
    val bg = Color(0xFF0B0D10)
    val surface = Color(0xFF13171D)
    val high = Color(0xFF1B2029)
    val line = Color(0xFF262C37)
    val text = Color(0xFFE8ECF2)
    val muted = Color(0xFF8B94A5)
    val mint = Color(0xFF6EE7B7)
    val mintDim = Color(0xFF16352B)
    val amber = Color(0xFFFBBF24)
    val red = Color(0xFFF87171)
}

fun fmt(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0)
    b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
    else -> "%d KB".format(b / 1024)
}

@Composable
fun GmTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = C.mint, onPrimary = Color(0xFF04261C), background = C.bg, onBackground = C.text,
        surface = C.surface, onSurface = C.text, surfaceVariant = C.high, onSurfaceVariant = C.muted,
        outline = C.line, error = C.red,
    ),
    content = content,
)

@Composable
fun Panel(modifier: Modifier = Modifier, brush: Brush? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier.fillMaxWidth().clip(shape).background(brush ?: Brush.linearGradient(listOf(C.surface, C.surface)))
            .border(1.dp, C.line, shape).padding(18.dp),
        content = content,
    )
}

@Composable
fun Label(text: String, color: Color = C.muted) =
    Text(text.uppercase(), color = color, fontSize = 11.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold)

@Composable
fun Pill(text: String, color: Color = C.mint) {
    Text(
        text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
fun Thumb(key: Any, size: Dp = 52.dp, load: () -> Bitmap?) {
    val bmp by produceState<Bitmap?>(null, key) { value = withContext(Dispatchers.IO) { try { load() } catch (e: Exception) { null } } }
    Box(Modifier.size(size).clip(RoundedCornerShape(14.dp)).background(C.high)) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
fun Bar(fraction: Float, color: Color = C.mint, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(C.high)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).fillMaxHeight().clip(RoundedCornerShape(50)).background(color))
    }
}
