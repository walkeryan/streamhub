package com.streamhub.tv.feature.browse

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import com.streamhub.tv.core.ui.components.GlassIcons

/** The menu's and title page's icons: the web app's set (24-unit box, 2-unit round strokes), white. */
internal object Icons {
    private fun icon(name: String, strokes: List<String> = emptyList(), fills: List<String> = emptyList()): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            fills.forEach { addPath(addPathNodes(it), fill = SolidColor(Color.White)) }
            strokes.forEach {
                addPath(addPathNodes(it), stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            }
        }.build()

    private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r},$cy a$r,$r 0 1,0 ${2 * r},0 a$r,$r 0 1,0 ${-2 * r},0z"
    private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float) =
        "M${x + r},$y h${w - 2 * r} a$r,$r 0 0,1 $r,$r v${h - 2 * r} a$r,$r 0 0,1 ${-r},$r h${-(w - 2 * r)} a$r,$r 0 0,1 ${-r},${-r} v${-(h - 2 * r)} a$r,$r 0 0,1 $r,${-r}z"

    val Search = icon("search", listOf(circle(11f, 11f, 6.5f), "M16 16l4.5 4.5"))
    val Home = icon("home", listOf("M4 11 12 4l8 7", "M6 9.5V20h12V9.5", "M10 20v-5h4v5"))
    val Menu = icon("menu", listOf("M4 7h16", "M4 12h16", "M4 17h16"))
    val Bookmark = icon("bookmark", listOf("M7 4h10v16l-5-3.5L7 20z"))
    val Film = icon("film", listOf(rect(4f, 4f, 16f, 16f, 2f), "M8 4v16", "M16 4v16", "M4 9h4", "M4 15h4", "M16 9h4", "M16 15h4"))
    val Tv = icon("tv", listOf(rect(3f, 5f, 18f, 12f, 2f), "M8 20h8"))
    val Record = icon("record", listOf(circle(12f, 12f, 8f)), listOf(circle(12f, 12f, 3.5f)))
    val Live = GlassIcons.Live
    val Trophy = icon("trophy", listOf("M8 4h8v6a4 4 0 0 1-8 0z", "M8 6H5a3 3 0 0 0 3 4", "M16 6h3a3 3 0 0 1-3 4", "M12 14v3", "M9 20h6"))
    val Star = icon("star", listOf("M12 4l2.4 5 5.4.6-4 3.7 1.1 5.4L12 16l-4.9 2.7 1.1-5.4-4-3.7 5.4-.6z"))
    val List = icon("list", listOf("M9 7h11", "M9 12h11", "M9 17h11", "M4.5 7h.01", "M4.5 12h.01", "M4.5 17h.01"))
    val Settings = GlassIcons.Settings
    val Users = GlassIcons.People
    val Source = GlassIcons.Source
    val Phone = icon("phone", listOf(rect(7f, 3f, 10f, 18f, 2f), "M11 17.5h2"))
    val More = icon("more", fills = listOf(circle(6f, 12f, 1.6f), circle(12f, 12f, 1.6f), circle(18f, 12f, 1.6f)))
    val Play = GlassIcons.Play
    val Restart = GlassIcons.Retry
    val Check = GlassIcons.Check
    val Plus = icon("plus", listOf("M12 5v14", "M5 12h14"))
    val People = GlassIcons.People
    val Info = GlassIcons.Info
    val ChevronRight = GlassIcons.ChevronRight
    val Web = GlassIcons.OpenApp
    val Heart = icon("heart", listOf("M12 19s-7-4.4-7-9.5A4 4 0 0 1 12 7a4 4 0 0 1 7 2.5C19 14.6 12 19 12 19z"))
    val Mic = icon("mic", listOf(rect(9f, 3f, 6f, 11f, 3f), "M5.5 11a6.5 6.5 0 0 0 13 0", "M12 17.5V21"))
    val Backspace = icon("backspace", listOf("M9 6h11v12H9l-6-6z", "M12 9.5l5 5", "M17 9.5l-5 5"))
    val Close = icon("close", listOf("M6 6l12 12", "M18 6 6 18"))
    val History = icon("history", listOf("M4 12a8 8 0 1 0 2.4-5.7", "M4 4v4h4", "M12 8v4l3 2"))
    val Space = icon("space", listOf("M5 10v4h14v-4"))
    val Eye = icon("eye", listOf("M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z", circle(12f, 12f, 3f)))
    val ChevronUp = icon("chevron-up", listOf("M6 15l6-6 6 6"))
    val ThumbUp = icon("thumb-up", listOf("M7 11v9H4v-9z", "M7 11l4-7a2 2 0 0 1 2.6 2.2L13 10h5.3a2 2 0 0 1 2 2.4l-1.3 6A2 2 0 0 1 17 20H7"))
    val ThumbDown = icon("thumb-down", listOf("M7 13V4H4v9z", "M7 13l4 7a2 2 0 0 0 2.6-2.2L13 14h5.3a2 2 0 0 0 2-2.4l-1.3-6A2 2 0 0 0 17 4H7"))
    val Trash = icon("trash", listOf("M4 7h16", "M9 7V4h6v3", "M6.5 7l1 13h9l1-13", "M10 11v6", "M14 11v6"))
    val Filter = icon("filter", listOf("M4 5h16l-6 7.5V19l-4 1.5v-8z"))
    val Sort = icon("sort", listOf("M7 4v16", "M3.5 16.5 7 20l3.5-3.5", "M13 6h8", "M13 11h6", "M13 16h4"))
    val ArrowUp = icon("arrow-up", listOf("M12 19V5", "M6 11l6-6 6 6"))
    val ArrowDown = icon("arrow-down", listOf("M12 5v14", "M6 13l6 6 6-6"))
    val ChevronDown = icon("chevron-down", listOf("M6 9l6 6 6-6"))
    val Lock = icon("lock", listOf(rect(5f, 11f, 14f, 9f, 2f), "M8 11V8a4 4 0 0 1 8 0v3"))
    val Undo = icon("undo", listOf("M9 14 4 9l5-5", "M4 9h10a6 6 0 0 1 0 12h-3"))
}
