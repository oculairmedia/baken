package com.letta.mobile.ui.audit

/**
 * The four widths every UI change is checked at: the phone, the narrow and wide sides of the
 * tablet breakpoint, and the desktop window. Heights are each class's usual window.
 */
internal enum class UiAuditViewport(val widthDp: Int, val heightDp: Int) {
    W360(widthDp = 360, heightDp = 780),
    W700(widthDp = 700, heightDp = 900),
    W760(widthDp = 760, heightDp = 900),
    W1200(widthDp = 1200, heightDp = 800),
}
