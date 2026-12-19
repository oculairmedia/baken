package ca.oculair.baken.runtime.sensors

interface DeviceSensorSnapshotProvider {
    fun snapshot(nowMillis: Long = System.currentTimeMillis()): DeviceSensorSnapshot
}
