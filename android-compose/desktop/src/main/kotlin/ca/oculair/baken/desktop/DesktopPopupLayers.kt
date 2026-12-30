package ca.oculair.baken.desktop

// Nucleus 3.0.2 attaches a buffer to a roleless surface for a native Wayland sheet.
// Compose layers instead draw into the already mapped parent window.
internal fun useNativePopupLayers(
    os: String = System.getProperty("os.name"),
    display: String? = System.getenv("WAYLAND_DISPLAY"),
    backend: String? = System.getenv("GDK_BACKEND"),
): Boolean = !os.equals("Linux", ignoreCase = true) || backend == "x11" ||
    (display.isNullOrBlank() && backend != "wayland")
