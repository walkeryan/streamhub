package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackRequest

/**
 * The server's word on what this TV cannot play of a file ([PlaybackDescriptor.deviceGaps]): with a
 * converted form on offer the player asks for it before it tries the file, rather than finding out
 * from a decoder error (or, for a Dolby Vision picture with no HDR base, never: it plays in the wrong
 * colours).
 */
internal object DeviceGaps {
    /** Ask for the converted form in place of [descriptor]: it is the file, this TV cannot play it, and the server can convert it. */
    fun convertFirst(descriptor: PlaybackDescriptor, request: PlaybackRequest): Boolean =
        descriptor.deviceGaps.isNotEmpty() && descriptor.tvCompatibleAvailable && !request.preferHls

    /** The picture is HEVC this TV's decoder cannot take, so the converted form is not to be HEVC either. */
    fun hevcRefused(descriptor: PlaybackDescriptor): Boolean = "hevc_10bit" in descriptor.deviceGaps
}
