package com.streamhub.tv.core.ui.components

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/** What this app is running on, so copy and layout can say "phone" rather than "TV". */
enum class DeviceKind(val noun: String) {
    Tv("TV"), Tablet("tablet"), Phone("phone");

    val isTouch: Boolean get() = this != Tv

    companion object {
        fun of(context: Context, smallestWidthDp: Int): DeviceKind {
            val ui = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            val tv = ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                !context.packageManager.hasSystemFeature("android.hardware.touchscreen")
            return when {
                tv -> Tv
                // A Fold unfolded is tablet-sized, but it's still the phone in your hand.
                context.packageManager.hasSystemFeature("android.hardware.telephony") -> Phone
                smallestWidthDp >= 600 -> Tablet
                else -> Phone
            }
        }
    }
}

@Composable
fun rememberDeviceKind(): DeviceKind = DeviceKind.of(LocalContext.current, LocalConfiguration.current.smallestScreenWidthDp)

/** True when the window is too narrow to put a form and its illustration side by side. */
@Composable
fun isNarrowWindow(): Boolean = LocalConfiguration.current.screenWidthDp < 720
