package com.nuvio.app.features.player

internal actual object PlaybackConnectivity : RecoveryNetwork {
    override fun online() = !isNetworkOffline()
    override suspend fun awaitOnline() = Unit
}
