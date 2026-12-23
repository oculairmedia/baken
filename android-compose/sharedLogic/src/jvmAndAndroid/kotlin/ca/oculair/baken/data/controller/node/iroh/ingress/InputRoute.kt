package ca.oculair.baken.data.controller.node.iroh.ingress

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred

internal class InputRoute<T>(
    val original: T?,
    val steering: AtomicBoolean,
    val transferred: AtomicBoolean,
    val routed: CompletableDeferred<Unit>,
)
