package com.letta.mobile.util
infix fun String.attr(value: String) = "$this=$value"
object Telemetry { fun event(tag: String, name: String, vararg values: String) { println("$tag $name ${values.joinToString(" ")}") } }
