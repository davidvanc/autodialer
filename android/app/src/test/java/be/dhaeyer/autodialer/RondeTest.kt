package be.dhaeyer.autodialer

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Scherm, dienst en het echte Rust-deel samen, met een nagebootste telefoon. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "nl-rBE-w411dp-h914dp-xxhdpi")
class RondeTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val telecom = app.getSystemService(TelecomManager::class.java)
    private val telephony = app.getSystemService(TelephonyManager::class.java)
    private var service: ServiceController<DialService>? = null
    private val noHelper: () -> Connection = { throw IOException("geen hulpje") }

    @Before
    fun klaarzetten() {
        shadowOf(app).grantPermissions(*DialService.PERMISSIONS.toTypedArray())
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(12_000, 0) }
        seesAnswer(false)
        DirectAudio.open = noHelper
        Core.send(app, "set_access", "value" to "080012345")
        Core.send(app, "set_code", "value" to "1234#")
    }

    @After
    fun opruimen() {
        service?.destroy()
        Core.listener = null
        DirectAudio.open = noHelper
    }

    /** Het recht dat op een echte gsm via adb gegeven wordt. */
    private fun seesAnswer(yes: Boolean) {
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(
            "android:manage_ongoing_calls", Process.myUid(), app.packageName,
            if (yes) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_DEFAULT,
        )
    }

    private fun line(state: Int) {
        shadowOf(telephony).setCallState(state)
        ShadowLooper.idleMainLooper()
    }

    private fun seconds(count: Long) = ShadowLooper.idleMainLooper(count, TimeUnit.SECONDS)

    /** Voert de dienst uit die de app aan Android gevraagd heeft. */
    private fun runService() {
        val intent = shadowOf(app).nextStartedService
        assertNotNull("de dienst is niet gestart", intent)
        service = Robolectric.buildService(DialService::class.java, intent).create().startCommand(0, 1)
    }

    private fun state() = Core.send(app, "state").state

    private fun calls() = shadowOf(telecom).allOutgoingCalls.map { it.address.schemeSpecificPart }

    @Test
    fun startknop_belt_speelt_hangt_op_en_wist() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<EditText>(R.id.number).setText("485 11 11 11")
        activity.findViewById<View>(R.id.add).performClick()
        activity.findViewById<EditText>(R.id.number).setText("485222222")
        // Zonder "Voeg toe": Start neemt het laatste nummer mee.
        activity.findViewById<View>(R.id.start).performClick()
        runService()

        assertEquals(listOf("080012345,485111111,1234#"), calls())
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        assertEquals("Stop", activity.findViewById<Button>(R.id.start).text)
        seconds(62) // zonder zicht op opnemen: 20 seconden, plus het intoetsen en 30 wachten
        assertTrue(state().getString("status"), state().getString("status").startsWith("Speelt het bericht"))
        seconds(13)
        assertEquals("Hangt op", state().getString("status"))
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(1)
        assertEquals("het eerste nummer is weg", 1, activity.findViewById<LinearLayout>(R.id.numbers).childCount)

        seconds(5)
        assertEquals(listOf("080012345,485111111,1234#", "080012345,485222222,1234#"), calls())
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(1)
        assertEquals(0, activity.findViewById<LinearLayout>(R.id.numbers).childCount)
        assertEquals(2, activity.findViewById<LinearLayout>(R.id.log).childCount)
        assertEquals("Start", activity.findViewById<Button>(R.id.start).text)
        assertTrue("de dienst stopt zichzelf", shadowOf(service!!.get()).isStoppedBySelf)
    }

    @Test
    fun met_zicht_op_opnemen_start_het_bericht_pas_dan() {
        seesAnswer(true)
        Core.send(app, "add_numbers", "text" to "485111111")
        DialService.start(app, scheduled = false)
        runService()
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        seconds(30)
        assertTrue("rinkelt nog", state().getString("status").startsWith("Belt"))
        service!!.get().event("answered") // wat CallWatch meldt
        seconds(2)
        assertTrue(state().getString("status"), state().getString("status").startsWith("Opgenomen, toetst 485111111"))
        seconds(30)
        assertTrue("nog 30 seconden stil", state().getString("status").startsWith("Opgenomen"))
        seconds(10)
        assertTrue(state().getString("status"), state().getString("status").startsWith("Speelt het bericht"))
        seconds(13)
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(1)
        assertEquals(0, state().getJSONArray("numbers").length())
        val result = state().getJSONArray("log").getJSONObject(0).getString("result")
        assertEquals("Bericht afgespeeld langs de luidspreker", result)
    }

    /** Het echte hulpje, maar met [heard] in plaats van een telefoongesprek. */
    private fun startHelper(heard: ByteArrayOutputStream, broken: Boolean = false, pace: Long = 0) {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (true) server.accept().use { socket ->
                Injector.serve(socket, { true }) {
                    check(!broken) { "stuk" }
                    object : Sink {
                        override fun write(data: ByteArray) {
                            Thread.sleep(pace)
                            heard.write(data)
                        }
                        override fun finish() = Unit
                        override fun close() = Unit
                    }
                }
            }
        }
        DirectAudio.open = {
            val socket = Socket(server.inetAddress, server.localPort)
            Connection(socket.getInputStream(), socket.getOutputStream(), socket)
        }
    }

    /** Belt één nummer tot het bericht begint, en wacht dan op [until]. */
    private fun callUntil(until: () -> Boolean) {
        seesAnswer(true)
        Core.send(app, "add_numbers", "text" to "485111111")
        DialService.start(app, scheduled = false)
        runService()
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        service!!.get().event("answered")
        seconds(43)
        repeat(100) {
            ShadowLooper.idleMainLooper()
            if (until()) return
            Thread.sleep(50)
        }
        throw AssertionError("bleef hangen op: ${state().getString("status")}")
    }

    @Test
    fun met_het_hulpje_gaat_het_bericht_rechtstreeks_in_het_gesprek() {
        val heard = ByteArrayOutputStream()
        startHelper(heard)
        callUntil { state().getString("status") == "Hangt op" }
        val extras = shadowOf(telecom).allOutgoingCalls.single().extras
        assertEquals(false, extras.getBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE))
        val wave = Wave.read(Core.message(app)!!.use { it.createInputStream().readBytes() })
        assertTrue("de hele opname kwam aan", wave.pcm.contentEquals(heard.toByteArray()))
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(1)
        assertEquals("Bericht volledig afgespeeld", state().getJSONArray("log").getJSONObject(0).getString("result"))
    }

    @Test
    fun na_ophangen_zwijgt_het_hulpje() {
        val heard = ByteArrayOutputStream()
        startHelper(heard, pace = 20)
        callUntil { heard.size() > 0 }
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(1)
        assertEquals("Opgehangen tijdens het bericht", state().getJSONArray("log").getJSONObject(0).getString("result"))
        Thread.sleep(300)
        val then = heard.size()
        Thread.sleep(300)
        assertEquals("er komt niets meer bij", then, heard.size())
        assertTrue("klaar voor het volgende nummer", DirectAudio.ready())
    }

    @Test
    fun hulpje_weigert_een_gesprek_via_wifi() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_CALL
        Injector.requireMobileCall(audio)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        val problem = runCatching { Injector.requireMobileCall(audio) }.exceptionOrNull()
        assertTrue("$problem", problem is IllegalStateException && "wifi" in problem.message!!)
    }

    @Test
    fun scherm_waarschuwt_voor_bellen_via_wifi() {
        startHelper(ByteArrayOutputStream())
        fun hint() = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            .findViewById<TextView>(R.id.hint).text.toString()
        assertTrue(hint(), "wifi" !in hint())
        val sim = SubscriptionManager.getDefaultVoiceSubscriptionId()
        shadowOf(telephony).setTelephonyManagerForSubscriptionId(sim, telephony)
        shadowOf(telephony).setVoiceNetworkType(TelephonyManager.NETWORK_TYPE_IWLAN)
        assertTrue(hint(), "Bellen via wifi staat aan" in hint())
    }

    @Test
    fun weigert_het_hulpje_dan_speelt_de_luidspreker() {
        startHelper(ByteArrayOutputStream(), broken = true)
        callUntil { service!!.get().speaker }
        assertTrue(state().getString("status").startsWith("Speelt het bericht"))
        seconds(13)
        assertEquals("Hangt op", state().getString("status"))
    }

    @Test
    fun live_bellen_speelt_niets_en_hangt_niet_op() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue("standaard met bericht", activity.findViewById<Switch>(R.id.play).isChecked)
        activity.findViewById<Switch>(R.id.play).isChecked = false
        assertEquals(View.GONE, activity.findViewById<View>(R.id.wait_row).visibility)
        activity.findViewById<EditText>(R.id.number).setText("485111111")
        activity.findViewById<View>(R.id.start).performClick()
        runService()
        val extras = shadowOf(telecom).allOutgoingCalls.single().extras
        assertEquals(false, extras.getBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE))
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        seconds(1800)
        assertEquals("Live gesprek voor 485111111", state().getString("status"))
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(1)
        assertEquals("Live gebeld", state().getJSONArray("log").getJSONObject(0).getString("result"))
        assertEquals(0, state().getJSONArray("numbers").length())
    }

    @Test
    fun deel_geeft_de_app_als_bestand_door() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.share).performClick()
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        val uri = send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals("application/vnd.android.package-archive", app.contentResolver.getType(uri))
        val apk = File(app.applicationInfo.sourceDir).readBytes()
        assertTrue(apk.isNotEmpty())
        assertTrue(apk.contentEquals(app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }))
        app.contentResolver.query(uri, null, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals("Autodialer.apk", it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(apk.size.toLong(), it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
    }

    @Test
    fun niet_opgenomen_hangt_op_na_45_seconden() {
        seesAnswer(true)
        Core.send(app, "add_numbers", "text" to "485111111")
        DialService.start(app, scheduled = false)
        runService()
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        seconds(46)
        assertEquals("Hangt op", state().getString("status"))
    }

    @Test
    fun timer_zet_een_wekker_en_belt() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        assertNull("standaard uitgeschakeld", alarms.peekNextScheduledAlarm())
        assertEquals("Uitgeschakeld", activity.findViewById<TextView>(R.id.next).text)

        activity.findViewById<Switch>(R.id.timer).isChecked = true
        val alarm = alarms.peekNextScheduledAlarm()
        assertEquals(state().getLong("next_run") * 1000, alarm!!.triggerAtMs)

        Core.send(app, "add_numbers", "text" to "485111111")
        AlarmReceiver().onReceive(app, Intent())
        runService()
        assertEquals(listOf("080012345,485111111,1234#"), calls())

        activity.findViewById<Switch>(R.id.timer).isChecked = false
        assertNull("uitgeschakeld", alarms.peekNextScheduledAlarm())
    }

    @Test
    fun zonder_toestemming_blijft_het_nummer_staan() {
        shadowOf(app).denyPermissions(*DialService.PERMISSIONS.toTypedArray())
        Core.send(app, "add_numbers", "text" to "485111111")
        DialService.start(app, scheduled = true)
        runService()
        assertEquals(emptyList<String>(), calls())
        assertEquals(1, state().getJSONArray("numbers").length())
        assertTrue(state().text("problem")!!.contains("toestemming"))
    }

    @Test
    fun schermen() {
        val folder = System.getProperty("schermen").orEmpty()
        if (folder.isEmpty()) return
        seesAnswer(true)
        Core.send(app, "add_numbers", "text" to "485111111\n485222222\n485333333")
        Core.send(app, "set_timer", "on" to true, "hour" to 14, "minute" to 0)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        photo(controller.get(), File(folder, "1-klaar.png"))
        controller.get().findViewById<View>(R.id.start).performClick()
        runService()
        line(TelephonyManager.CALL_STATE_OFFHOOK)
        line(TelephonyManager.CALL_STATE_IDLE)
        seconds(6)
        photo(controller.get(), File(folder, "2-bezig.png"))
    }

    private fun photo(activity: MainActivity, file: File) {
        ShadowLooper.idleMainLooper()
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
