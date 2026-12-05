package com.streamhub.tv.feature.browse

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.Size
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TMDB artwork at the size it is drawn: a poster 120 dp wide is 240 px on a 1080p TV, so `w342`
 * rather than `w500`/`original` — a third of the bytes and of the decode on a TV's slow CPU.
 * Other hosts (the hub's own `/images/…`, Plex, logos) are left as they are.
 */
internal fun tmdbSized(url: String?, widthPx: Int): String? {
    if (url == null) return null
    val m = TMDB.find(url) ?: return url
    val buckets = if (m.groupValues[2].startsWith("h")) intArrayOf(632) else intArrayOf(92, 154, 185, 342, 500, 780, 1280)
    val pick = buckets.firstOrNull { it >= widthPx } ?: return url.replaceRange(m.groups[2]!!.range, "original")
    return url.replaceRange(m.groups[2]!!.range, if (m.groupValues[2].startsWith("h")) m.groupValues[2] else "w$pick")
}

private val TMDB = Regex("""(image\.tmdb\.org/t/p/)(w\d+|h\d+|original)/""")

/** An image request decoded at exactly the size drawn, so the memory cache holds small bitmaps. */
@Composable
internal fun sized(url: String?, w: Dp, h: Dp, fade: Boolean = true): ImageRequest {
    val context = LocalContext.current
    val d = LocalDensity.current
    val wpx = with(d) { w.roundToPx() }
    val hpx = with(d) { h.roundToPx() }
    return remember(url, wpx, hpx) { sizedRequest(context, url, wpx, hpx, fade) }
}

internal fun sizedRequest(context: Context, url: String?, wpx: Int, hpx: Int, fade: Boolean = true): ImageRequest =
    ImageRequest.Builder(context)
        .data(tmdbSized(url, wpx))
        .size(Size(wpx, hpx))
        .precision(Precision.INEXACT)
        .crossfade(if (fade) 140 else 0)
        .build()

/** Starts loading the art of the tiles beside the focused one, at the size their cards will ask for. */
internal fun prefetch(context: Context, urls: List<String?>, wpx: Int, hpx: Int) {
    val loader = SingletonImageLoader.get(context)
    urls.filterNotNull().forEach { loader.enqueue(sizedRequest(context, it, wpx, hpx, fade = false)) }
}

/**
 * The page colour behind a title: the artwork's own colour, darkened so white type stays legible (the
 * reference tints the whole page red, green or teal after the focused title). Read from a 64×36 decode
 * of the backdrop off the main thread, and cached per URL.
 */
internal object ArtTint {
    private val cache = LruCache<String, Int>(160)

    fun cached(url: String?): Color? = url?.let { cache.get(it) }?.let(::Color)

    suspend fun of(context: Context, url: String?): Color? {
        if (url == null) return null
        cache.get(url)?.let { return Color(it) }
        val request = ImageRequest.Builder(context).data(tmdbSized(url, 300)).size(64, 36).allowHardware(false).build()
        val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult ?: return null
        val argb = withContext(Dispatchers.Default) { runCatching { pageColour(result.image.toBitmap()) }.getOrNull() } ?: return null
        cache.put(url, argb)
        return Color(argb)
    }

    fun pageColour(bitmap: Bitmap): Int? {
        val p = Palette.from(bitmap).maximumColorCount(12).generate()
        val swatch = p.vibrantSwatch ?: p.darkVibrantSwatch ?: p.dominantSwatch ?: p.mutedSwatch ?: return null
        return pageColourOf(swatch.rgb)
    }

    /** Hue kept, saturation held up, lightness brought into the band white type reads on. */
    fun pageColourOf(rgb: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(rgb, hsl)
        hsl[1] = hsl[1].coerceIn(0.35f, 0.85f).let { if (hsl[1] < 0.08f) hsl[1] else it }
        hsl[2] = hsl[2].coerceIn(0.20f, 0.34f)
        return ColorUtils.HSLToColor(hsl)
    }

    /** For tests: seed the cache (the screenshot test has no network). */
    fun put(url: String, colour: Color) { cache.put(url, colour.toArgb()) }
}
