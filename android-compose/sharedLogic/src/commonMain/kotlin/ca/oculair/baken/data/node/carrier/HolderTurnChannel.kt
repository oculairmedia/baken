package ca.oculair.baken.data.node.carrier

internal suspend fun DeviceJoinChannel.readHolderFrame(): HolderTurnFrame? {
    val text = readFrame(HolderTurnWire.MAX_FRAME_BYTES) ?: return null
    return HolderTurnWire.decode(text.encodeToByteArray()) ?: throw DeviceJoinWireFailure(malformed = true)
}

internal suspend fun DeviceJoinChannel.writeHolderFrame(frame: HolderTurnFrame) {
    writeFrame(HolderTurnWire.encode(frame).decodeToString(), HolderTurnWire.MAX_FRAME_BYTES)
}
