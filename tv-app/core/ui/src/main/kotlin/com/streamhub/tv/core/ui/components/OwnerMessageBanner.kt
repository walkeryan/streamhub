package com.streamhub.tv.core.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

/** The first line of the banner. */
fun ownerMessageTitle(from: String?): String = "Message from ${from?.trim()?.takeIf { it.isNotEmpty() } ?: "the owner"}"

/**
 * A short message from the owner, at the top of the screen, over whatever is on show.
 * [text] null hides it. It is only drawn: it takes no focus, no key and no touch, so the screen
 * under it (the player too) carries on as if it were not there.
 */
@Composable
fun OwnerMessageBanner(from: String?, text: String?, modifier: Modifier = Modifier) {
    // What was last shown stays while the banner fades out.
    var shown by remember { mutableStateOf<Pair<String?, String>?>(null) }
    if (text != null) shown = from to text
    Box(modifier.fillMaxSize()) {
        AnimatedVisibility(text != null, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
            val (sender, body) = shown ?: return@AnimatedVisibility
            val shape = RoundedCornerShape(26.dp)
            Column(
                Modifier.padding(top = 18.dp, start = 24.dp, end = 24.dp).widthIn(max = 900.dp).shadow(20.dp, shape).clip(shape)
                    .background(BannerInk).border(1.dp, Color.White.copy(alpha = 0.12f), shape).padding(horizontal = 22.dp, vertical = 12.dp).testTag(OWNER_MESSAGE_TAG),
            ) {
                Text(ownerMessageTitle(sender), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(body, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

const val OWNER_MESSAGE_TAG = "owner-message"

/** The same dark panel as the player's own banners. */
private val BannerInk = Color(0xF20D0E12)
