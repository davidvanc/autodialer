package be.dhaeyer.autodialer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Zet de volgende belronde bij Android klaar. Er staat er altijd hoogstens één. */
object Timer {
    fun set(context: Context) {
        val state = Core.send(context, "state").state
        val manager = context.getSystemService(AlarmManager::class.java)
        val ring = PendingIntent.getBroadcast(
            context, 0, Intent(context, AlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (state.isNull("next_run")) return manager.cancel(ring)
        val at = state.getLong("next_run") * 1000
        val show = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            // Als wekker: dan schuift Android hem niet op om de batterij te sparen.
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), ring)
        } catch (e: SecurityException) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, ring)
        }
    }
}

/** Het is tijd: morgen alvast klaarzetten en beginnen te bellen. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Timer.set(context)
        DialService.start(context, scheduled = true)
    }
}

/** Na een herstart, een update of een andere klok: de timer opnieuw zetten. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Timer.set(context)
}
