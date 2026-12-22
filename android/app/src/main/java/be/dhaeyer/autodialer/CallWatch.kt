package be.dhaeyer.autodialer

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.InCallService

/**
 * Kijkt mee met het gesprek. Dit is de enige manier waarop Android vertelt dat er
 * opgenomen is. De gewone telefoon-app blijft gewoon de telefoon-app.
 *
 * Nodig: `adb shell appops set be.dhaeyer.autodialer MANAGE_ONGOING_CALLS allow`.
 */
class CallWatch : InCallService() {

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = look(call)
    }

    override fun onCallAdded(call: Call) {
        val dialing = DialService.current?.placed == true
        if (!dialing || ours != null || call.details.callDirection != Call.Details.DIRECTION_OUTGOING) return
        ours = call
        service = this
        call.registerCallback(callback)
        look(call)
    }

    override fun onCallRemoved(call: Call) {
        if (call !== ours) return
        look(call)
        call.unregisterCallback(callback)
        ours = null
        service = null
    }

    @Suppress("DEPRECATION")
    private fun useSpeaker() = setAudioRoute(CallAudioState.ROUTE_SPEAKER)

    private fun look(call: Call) {
        when (call.details.state) {
            Call.STATE_ACTIVE -> {
                // Ook met een headset verbonden moet het bericht langs de luidspreker.
                if (DialService.current?.speaker == true) useSpeaker()
                DialService.current?.event("answered")
            }
            Call.STATE_DISCONNECTED -> DialService.current?.cause = when (call.details.disconnectCause?.code) {
                DisconnectCause.BUSY -> "busy"
                DisconnectCause.REJECTED -> "rejected"
                DisconnectCause.ERROR, DisconnectCause.RESTRICTED -> "error"
                else -> "other"
            }
        }
    }

    companion object {
        /** Het gesprek dat deze app gestart heeft. */
        var ours: Call? = null
            private set
        private var service: CallWatch? = null

        /** Zet tijdens het gesprek de luidspreker aan. */
        fun loud() = service?.useSpeaker()

        /** Mag de app meekijken? Zo niet, dan begint het bericht na een vaste tijd. */
        fun allowed(context: Context): Boolean {
            val ops = context.getSystemService(AppOpsManager::class.java)
            return runCatching {
                ops.unsafeCheckOpNoThrow("android:manage_ongoing_calls", Process.myUid(), context.packageName)
            }.getOrNull() == AppOpsManager.MODE_ALLOWED
        }
    }
}
