package com.example.voiceapp3.ui

/**
 * The waiting panel is only for sessions that are not connected and have not
 * started rendering. Presence is authoritative for the phone connection; the
 * render surface describes only this app's current TextureView attachment.
 */
internal object ProjectionMessagePolicy {
    fun shouldShowMessage(isConnected: Boolean, isRendering: Boolean): Boolean =
        !isConnected && !isRendering
}
