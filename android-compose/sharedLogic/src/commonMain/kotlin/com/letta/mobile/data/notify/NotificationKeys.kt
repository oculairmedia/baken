package com.letta.mobile.data.notify

import kotlin.jvm.JvmInline

/** The host namespace of a delivered notification. */
@JvmInline
value class NotificationHost(val value: String)

/** Namespaces a notification key only when the producer can prove which host sent it. */
fun notificationKeyOnHost(key: String, hostId: NotificationHost?): String =
    if (hostId == null) key else "host:${hostId.value.length}:${hostId.value}:$key"
