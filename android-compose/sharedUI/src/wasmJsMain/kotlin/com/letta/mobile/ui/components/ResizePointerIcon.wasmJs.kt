package com.letta.mobile.ui.components

// Compose for web exposes no public constructor for CSS cursors, so web keeps the default arrow
// over resize, move and grab handles (the documented fallback for platforms without one).
actual val platformHandleCursors: HandleCursors = DefaultHandleCursors
