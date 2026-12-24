package com.carlink.protocol

/** The adapter operations used by the projection lifecycle, independent of its USB wire format. */
internal interface ProjectionDriver {
    suspend fun start(config: AdapterConfig, initMode: String, pendingChanges: Set<String>, surfaceWidth: Int, surfaceHeight: Int): Boolean
    fun stop()
    fun send(data: ByteArray): Boolean
    fun sendCommand(command: CommandMapping): Boolean
    fun sendMultiTouch(touches: List<MessageSerializer.TouchPoint>): Boolean
    fun sendSingleTouch(x: Int, y: Int, action: MultiTouchAction, encoderType: Int = 2, offScreen: Int = 0): Boolean
    fun sendAudio(data: ByteArray, decodeType: Int = 5, audioType: Int = 3): Boolean
    fun sendGnssData(nmeaSentences: String): Boolean
    fun rebootAdapter(): Boolean
    fun disconnectPhone(): Boolean
    fun sendAutoConnectByBtAddress(btMac: String): Boolean
    fun sendForgetBluetoothAddr(btMac: String): Boolean
    fun overrideAutoConnectWithTarget(btMac: String): Boolean
    fun sendGetBtOnlineList(): Boolean
    fun sendGracefulTeardown(reboot: Boolean = false)
}
