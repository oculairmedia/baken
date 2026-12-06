package com.letta.mobile.data.desktop.lifecycle

import dev.nucleusframework.systeminfo.SystemInfo

/** Live connectivity and the latest host metrics rendered by desktop Settings. */
data class DesktopSystemSnapshot(
    val available: Boolean = false,
    val cpuUsagePercent: Float? = null,
    val physicalCores: Int? = null,
    val memoryUsedBytes: Long? = null,
    val memoryTotalBytes: Long? = null,
    val gpuName: String? = null,
    val gpuUsagePercent: Float? = null,
    val gpuTemperatureCelsius: Float? = null,
    val cpuTemperatureCelsius: Float? = null,
    val receivedBytes: Long = 0,
    val transmittedBytes: Long = 0,
    val connected: Boolean? = null,
)

internal fun readHostMetrics(): DesktopSystemSnapshot {
    val cpu = SystemInfo.cpuInfo()
    val memory = SystemInfo.memoryInfo()
    val gpu = SystemInfo.gpus().firstOrNull()
    val components = SystemInfo.components()
    val cpuTemperature = components
        .filter { it.label.contains("cpu", ignoreCase = true) }
        .mapNotNull { it.temperature }
        .takeIf { it.isNotEmpty() }
        ?.average()
        ?.toFloat()
    val networks = SystemInfo.networks()
    return DesktopSystemSnapshot(
        available = SystemInfo.isAvailable(),
        cpuUsagePercent = cpu?.globalCpuUsage,
        physicalCores = cpu?.physicalCoreCount,
        memoryUsedBytes = memory?.usedMemory,
        memoryTotalBytes = memory?.totalMemory,
        gpuName = gpu?.name,
        gpuUsagePercent = gpu?.gpuUsage,
        gpuTemperatureCelsius = gpu?.temperature,
        cpuTemperatureCelsius = cpuTemperature,
        receivedBytes = networks.sumOf { network -> network.receivedBytes },
        transmittedBytes = networks.sumOf { network -> network.transmittedBytes },
    )
}
