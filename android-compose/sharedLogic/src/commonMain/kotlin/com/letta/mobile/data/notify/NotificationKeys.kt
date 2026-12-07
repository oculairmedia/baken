package com.letta.mobile.data.notify

/** Namespaces a notification key only when the producer can prove which host sent it. */
fun notificationKeyOnHost(key: String, hostId: NotificationHost?): String =
    if (hostId == null) key else "host:${hostId.value.length}:${hostId.value}:$key"
