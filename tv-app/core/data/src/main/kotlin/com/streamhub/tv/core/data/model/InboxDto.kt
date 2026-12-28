package com.streamhub.tv.core.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** GET /inbox: what the owner sent to this device since it last asked. Each item is given once. */
@Serializable
data class Inbox(
    /** Seconds to wait before the next ask. */
    @SerialName("poll_s") val pollS: Int = 10,
    /** Oldest first. */
    val messages: List<InboxMessage> = emptyList(),
    /** Streams of this device that the owner stopped. */
    val stopped: List<InboxStop> = emptyList(),
)

/** A short text from the owner, to show once on this screen. */
@Serializable
data class InboxMessage(
    val id: String = "",
    val text: String = "",
    @SerialName("from_name") val fromName: String? = null,
    @SerialName("sent_at") val sentAt: String? = null,
)

/** One stopped stream: the id the server resolved, then the ids the player asked for. */
@Serializable
data class InboxStop(
    @SerialName("content_ids") val contentIds: List<String> = emptyList(),
    val at: String? = null,
)
