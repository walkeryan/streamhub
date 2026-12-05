package com.streamhub.tv.feature.browse

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streamhub.tv.core.ui.theme.InterFamily

/**
 * The native browsing look, measured off the reference TV app at 1920×1080 (960×540 dp): white type on
 * an artwork-tinted page, near-black menu panel, white pills for focus. StreamHub's own name and accent;
 * no other brand's marks.
 */
internal object Look {
    val Page = Color(0xFF0B0C10)
    val Panel = Color(0xFA0D0E12)
    val Ink = Color(0xFF101216)
    val Text = Color(0xFFF5F6F8)
    val Muted = Color(0xFFD0D3DA)
    val Dim = Color(0xFF9CA1AC)
    val Chip = Color(0x33FFFFFF)
    val ChipLine = Color(0x8CFFFFFF)
    val Round = Color(0x66505257)
    val Progress = Color(0xFFE5A00D)
    /** StreamHub's accent: progress, the live dot, the current section in the rail. */
    val Accent = Color(0xFFFFB020)
    /** The page washes out (a pale veil) behind the open menu, as in the reference. */
    val Veil = Color(0x4DECEEF2)

    /** Where page content starts: right of the slim rail. */
    val ContentStart = 60.dp
    val RailWidth = 56.dp
    val PosterW = 120.dp
    val PosterH = 180.dp
    val LandW = 214.dp
    val LandH = 120.dp
    val CardGap = 12.dp
    val CardRadius = 6.dp

    private fun inter(size: Int, weight: FontWeight, color: Color = Text, line: Float = size * 1.25f) =
        TextStyle(fontFamily = InterFamily, fontSize = size.sp, fontWeight = weight, color = color, lineHeight = line.sp)

    val Hero = inter(40, FontWeight.ExtraBold, line = 44f)
    val Info = inter(12, FontWeight.SemiBold, Muted)
    val Synopsis = inter(13, FontWeight.Medium, Text, 18f)
    val Cast = inter(11, FontWeight.Medium, Muted)
    val RowTitle = inter(15, FontWeight.Bold)
    val Tab = inter(12, FontWeight.SemiBold)
    val Menu = inter(14, FontWeight.SemiBold)
    val MenuHead = inter(9, FontWeight.Bold, Color(0xB3FFFFFF))
    val Caption = inter(11, FontWeight.SemiBold)
    val Small = inter(10, FontWeight.Medium, Dim)
    val Heading = inter(18, FontWeight.Bold)
    val Body = inter(13, FontWeight.Normal, Muted, 19f)
    val Clock = inter(10, FontWeight.SemiBold)

    val Ellipsis = TextOverflow.Ellipsis
}
