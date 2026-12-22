package be.dhaeyer.autodialer

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import org.json.JSONObject

/**
 * Voert een belronde uit. Meldt aan Rust wat er gebeurt ([event]) en doet wat Rust dan
 * vraagt ([perform]): bellen, het bericht spelen, ophangen, wachten of stoppen.
 */
class DialService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val telecom by lazy { getSystemService(TelecomManager::class.java) }
    private val telephony by lazy { getSystemService(TelephonyManager::class.java) }
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var player: MediaPlayer? = null
    private var direct: DirectAudio? = null
    private var volumeBefore: Int? = null

    /** Er is een oproep gevraagd die nog niet voorbij is. */
    var placed = false
        private set
    private var offHook = false

    /** Alleen aan als het bericht langs de luidspreker moet, dus zonder hulpje. */
    var speaker = false
        private set

    /** Waarom het gesprek stopte, zoals [CallWatch] het zag. */
    var cause = "other"

    private inner class Line : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            if (!placed) return
            if (state == TelephonyManager.CALL_STATE_OFFHOOK && !offHook) {
                offHook = true
                event("off_hook")
            } else if (state == TelephonyManager.CALL_STATE_IDLE && offHook) {
                offHook = false
                placed = false
                stopPlayer()
                // De reden komt soms net na het vrijkomen van de lijn binnen.
                handler.postDelayed({ event("ended", "cause" to cause) }, 500)
            }
        }
    }
    private var line: Line? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION, notification("Autodialer"), ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        current = this
        when (intent?.action) {
            STOP -> event("stop")
            START -> event(
                "start",
                "scheduled" to intent.getBooleanExtra(SCHEDULED, false),
                "sees_answer" to CallWatch.allowed(this),
                "has_message" to (Core.message(this)?.use { true } ?: false),
            )
        }
        // Stop getikt terwijl er niets liep.
        if (!Core.send(this, "state").state.getBoolean("running")) finish()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopPlayer()
        line?.let { telephony.unregisterTelephonyCallback(it) }
        wakeLock?.takeIf { it.isHeld }?.release()
        if (current === this) current = null
        super.onDestroy()
    }

    /** Meldt iets aan Rust en voert uit wat het antwoord vraagt. */
    fun event(op: String, vararg values: Pair<String, Any>) {
        val reply = Core.send(this, op, *values)
        if (reply.state.getBoolean("running")) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION, notification(reply.state.getString("status")))
        }
        reply.actions.forEach(::perform)
    }

    private fun perform(action: JSONObject) {
        when (action.getString("do")) {
            "wait" -> {
                val token = action.getLong("token")
                handler.postDelayed({ event("elapsed", "token" to token) }, action.getLong("seconds") * 1000)
            }
            "call" -> call(action.getString("number"), action.getBoolean("speaker"))
            "play" -> play()
            "hang_up" -> hangUp()
            "finish" -> finish()
        }
    }

    private fun call(number: String, withSpeaker: Boolean) {
        val problem = when {
            PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } ->
                "De app mag nog niet bellen. Open ze en geef toestemming."
            telecom.isInCall -> "Er loopt al een gesprek."
            telecom.callCapablePhoneAccounts.size > 1 && telecom.getDefaultOutgoingPhoneAccount("tel") == null ->
                "Kies bij de instellingen van je gsm eerst met welke sim je belt."
            else -> null
        }
        if (problem != null) return event("call_failed", "reason" to problem)

        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodialer:bellen")
            .also { it.setReferenceCounted(false) }
        wakeLock = lock
        lock.acquire(WAKE_LIMIT)
        if (line == null) line = Line().also { telephony.registerTelephonyCallback(mainExecutor, it) }
        placed = true
        speaker = withSpeaker && !DirectAudio.ready()
        offHook = false
        cause = "other"
        try {
            telecom.placeCall(
                // fromParts maakt van # en * gewone tekens van het nummer.
                Uri.fromParts("tel", number, null),
                Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, speaker) },
            )
        } catch (e: RuntimeException) {
            placed = false
            event("call_failed", "reason" to "Android weigert te bellen: ${e.message}")
        }
    }

    private fun play() {
        if (speaker) return playLoud()
        try {
            val wave = Wave.read(Core.message(this)!!.use { it.createInputStream().readBytes() })
            lateinit var mine: DirectAudio
            mine = DirectAudio(wave) { problem ->
                handler.post { if (direct === mine) if (problem == null) event("audio_done") else playLoud() }
            }
            direct = mine
            event("playing", "seconds" to wave.seconds, "direct" to true)
        } catch (e: Exception) {
            playLoud()
        }
    }

    /** Zonder hulpje: de microfoon moet het bericht uit de luidspreker opvangen. */
    private fun playLoud() {
        stopPlayer()
        if (!speaker) CallWatch.loud()
        speaker = true
        volumeBefore = volumeBefore ?: audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        runCatching {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        }
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            next.setOnCompletionListener { event("audio_done") }
            next.setOnErrorListener { _, _, _ -> event("audio_failed"); true }
            Core.message(this)!!.use { next.setDataSource(it) }
            next.prepare()
            next.start()
        } catch (e: Exception) {
            stopPlayer()
            return event("audio_failed")
        }
        event("playing", "seconds" to next.duration / 1000, "direct" to false)
    }

    private fun stopPlayer() {
        direct?.close()
        direct = null
        player?.release()
        player = null
        volumeBefore?.let { runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, it, 0) } }
        volumeBefore = null
    }

    private fun hangUp() {
        stopPlayer()
        val ours = CallWatch.ours
        if (ours != null) {
            ours.disconnect()
        } else if (checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
            @Suppress("DEPRECATION")
            telecom.endCall()
        }
    }

    private fun finish() {
        // Vanaf nu begint een tik op de knop een nieuwe ronde.
        if (current === this) current = null
        handler.removeCallbacksAndMessages(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(text: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Belronde", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getForegroundService(
            this, 1, Intent(this, DialService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_hoorn)
            .setContentTitle(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val NOTIFICATION = 1
        private const val CHANNEL = "belronde"
        private const val START = "start"
        private const val STOP = "stop"
        private const val SCHEDULED = "scheduled"

        /** Na zo lang zonder nieuwe oproep is er iets mis; spaar dan de batterij. */
        private const val WAKE_LIMIT = 60 * 60 * 1000L

        val PERMISSIONS = listOf(
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
        )

        /** De belronde die nu loopt. */
        var current: DialService? = null
            private set

        fun start(context: Context, scheduled: Boolean) {
            context.startForegroundService(
                Intent(context, DialService::class.java).setAction(START).putExtra(SCHEDULED, scheduled),
            )
        }
    }
}
