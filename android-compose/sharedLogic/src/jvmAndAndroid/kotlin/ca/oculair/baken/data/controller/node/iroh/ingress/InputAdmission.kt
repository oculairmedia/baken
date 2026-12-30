package ca.oculair.baken.data.controller.node.iroh.ingress

/** One reservation, distinct from every retry with the same message key. */
internal class InputAdmission(val key: Triple<String, String, String>?)
