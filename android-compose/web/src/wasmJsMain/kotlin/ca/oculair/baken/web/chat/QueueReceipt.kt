package ca.oculair.baken.web.chat

/** Per-tab proof that this browser submitted the message [key] names; a [stamp] writes it, null only reads it. */
internal fun queueReceipt(key: String, stamp: String?): String? = js("""(() => {
    try {
        const name = 'baken.queued.' + key;
        if (stamp !== null) sessionStorage.setItem(name, stamp);
        return sessionStorage.getItem(name);
    } catch (_) { return null; }
})()""")
