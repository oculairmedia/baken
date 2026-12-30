package ca.oculair.baken.ui.window

/**
 * Whether popups may be native windows of their own. Not under native Wayland: Nucleus 3.0.2 attaches them
 * to a surface without a role, which stays invisible, so they are drawn inside the window instead.
 */
fun useNativePopupLayers(
    os: String = System.getProperty("os.name"),
    display: String? = System.getenv("WAYLAND_DISPLAY"),
    backend: String? = System.getenv("GDK_BACKEND"),
): Boolean = !os.equals("Linux", ignoreCase = true) || backend == "x11" ||
    (display.isNullOrBlank() && backend != "wayland")
