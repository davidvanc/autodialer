package be.dhaeyer.autodialer

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.LocalTime

/** Waar de klanken naartoe gaan. */
interface Sink : Closeable {
    fun write(data: ByteArray)

    /** Wacht tot alles gespeeld is. */
    fun finish()
}

/**
 * Het hulpje. Dit draait niet in de app maar als een apart proces van adb (`shell`): dat mag
 * geluid in een telefoongesprek steken, een gewone app niet. `bouw.ps1 -Hulpje` start het; na
 * een herstart van de gsm moet dat opnieuw. Het luistert alleen naar deze app.
 */
object Injector {
    const val TAG = "Autodialer"

    /** Alleen binnen de gsm bereikbaar. Een lokale socket laat Android hier niet toe. */
    const val PORT = 47114
    private const val PACKAGE = "be.dhaeyer.autodialer"
    private const val READY = 0
    private const val PLAY = 1

    /** Bij 22050 Hz een kleine tiende seconde per keer. */
    private const val CHUNK = 4096
    private const val CHUNKS_PER_CHECK = 5

    // --- Wat de app vraagt --------------------------------------------------------------

    fun askReady(line: Connection): Boolean {
        line.output.writeByte(READY)
        line.output.flush()
        return line.input.readUTF().isEmpty()
    }

    fun askPlay(line: Connection, wave: Wave) {
        line.output.writeByte(PLAY)
        line.output.writeInt(wave.rate)
        line.output.writeInt(wave.pcm.size)
        line.output.write(wave.pcm)
        line.output.flush()
    }

    // --- Wat het hulpje doet ------------------------------------------------------------

    /** Behandelt één vraag. Het antwoord is leeg als het lukte, en anders de reden. */
    fun serve(socket: Socket, possible: () -> Boolean, sink: (rate: Int) -> Sink) {
        val line = Connection(socket.getInputStream(), socket.getOutputStream(), socket)
        val answer = try {
            when (line.input.readByte().toInt()) {
                READY -> if (possible()) "" else "deze gsm laat het niet toe"
                PLAY -> if (play(socket, line, sink)) "" else return
                else -> "onbekende vraag"
            }
        } catch (e: EOFException) {
            return // De app haakte af.
        } catch (e: Throwable) {
            reason(e).also(::say)
        }
        line.output.writeUTF(answer)
        line.output.flush()
    }

    private fun reason(e: Throwable) = ((e as? InvocationTargetException)?.targetException ?: e).toString()

    /** Naar het logboek en naar het bestand waar `bouw.ps1 -Hulpje` de uitvoer in zet. */
    private fun say(text: String) {
        Log.i(TAG, "hulpje: $text")
        println("${LocalTime.now()} $text")
    }

    /** `false` als er onderweg opgehangen is: de app sluit dan de lijn. */
    private fun play(socket: Socket, line: Connection, sink: (Int) -> Sink): Boolean {
        val rate = line.input.readInt()
        val sound = ByteArray(line.input.readInt()).also(line.input::readFully)
        sink(rate).use {
            for ((turn, at) in (sound.indices step CHUNK).withIndex()) {
                if (turn % CHUNKS_PER_CHECK == 0 && left(socket, line)) return false
                it.write(sound.copyOfRange(at, minOf(at + CHUNK, sound.size)))
            }
            it.finish()
        }
        return true
    }

    /** De app zegt niets meer tot het bericht gespeeld is; valt er toch iets te lezen, dan is ze weg. */
    private fun left(socket: Socket, line: Connection): Boolean {
        socket.soTimeout = 1
        return try {
            line.input.read() < 0
        } catch (e: SocketTimeoutException) {
            false
        } catch (e: IOException) {
            true
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val context = shellContext()
        val audio = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        val owner = context.packageManager.getPackageUid(PACKAGE, 0)
        val server = ServerSocket(PORT, 5, InetAddress.getLoopbackAddress())
        say("klaar, geluid insteken mogelijk: ${possible(audio)}")
        while (true) {
            runCatching {
                server.accept().use { socket ->
                    if (appOf(socket) != owner) return@use
                    serve(socket, { possible(audio) }, { rate -> requireMobileCall(audio); Uplink(audio, rate) })
                }
            }.onFailure { say("mislukt: $it") }
        }
    }

    /** Welke app zit aan de andere kant? Zo kan een andere app geen geluid insteken. */
    private fun appOf(socket: Socket): Int? {
        fun port(address: String) = address.substringAfter(':').toInt(16)
        return listOf("/proc/net/tcp", "/proc/net/tcp6")
            .flatMap { File(it).readLines().drop(1) }
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { port(it[1]) == socket.port && port(it[2]) == socket.localPort }
            ?.get(7)?.toInt()
    }

    private fun possible(audio: AudioManager): Boolean =
        AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(audio) as Boolean

    /**
     * Bij bellen via wifi loopt het gesprek niet langs het gsm-gedeelte. Geluid daarheen gaat
     * dan verloren, terwijl alles gelukt lijkt (gezien op een Galaxy Z Flip).
     */
    fun requireMobileCall(audio: AudioManager) = check(audio.mode == AudioManager.MODE_IN_CALL) {
        "het gesprek loopt niet via het gsm-netwerk (bellen via wifi?), modus ${audio.mode}"
    }

    /**
     * De kant van het gesprek die de ander hoort.
     *
     * De gsm kan het kanaal onderweg afbreken: een OPPO deed dat bij "insteken" zodra er geluid
     * in kwam. Dan gaat het verder op een nieuw kanaal, zo nodig langs een andere weg.
     */
    private class Uplink(private val audio: AudioManager, private val rate: Int) : Sink {
        private val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        private val ways = listOf(
            "media" to { toCall(AudioAttributes.USAGE_MEDIA) },
            "spraak" to { toCall(AudioAttributes.USAGE_VOICE_COMMUNICATION) },
            "insteken" to {
                AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                    .invoke(audio, format) as AudioTrack
            },
        )
        private var failures = 0
        private var frames = 0
        private var track = open()

        /** Een gewoon geluidskanaal, met het gesprek als uitgang. */
        private fun toCall(usage: Int): AudioTrack {
            val call = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .first { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            val made = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                )
                .setAudioFormat(format).build()
            check(made.setPreferredDevice(call)) { "het gesprek is geen toegelaten uitgang" }
            return made
        }

        private fun open(): AudioTrack {
            while (true) {
                val (name, make) = ways[failures / TRIES]
                var made: AudioTrack? = null
                try {
                    made = make()
                    check(made.state == AudioTrack.STATE_INITIALIZED) { "geen geluidskanaal" }
                    made.play()
                    // Eerst stilte: pas als die echt naar het gesprek loopt, volgt het bericht.
                    val quiet = ByteArray(rate)
                    var at = 0
                    while (at < quiet.size) {
                        val written = made.write(quiet, at, quiet.size - at)
                        check(written > 0) { "schrijven gaf $written" }
                        at += written
                    }
                    val device = made.routedDevice?.type
                    check(device == AudioDeviceInfo.TYPE_TELEPHONY) { "geluid ging naar toestel $device" }
                    say("speelt langs $name, $rate Hz")
                    frames = quiet.size / 2
                    return made
                } catch (e: Exception) {
                    made?.release()
                    failed("$name: ${reason(e)}")
                }
            }
        }

        private fun failed(why: String) {
            say(why)
            failures++
            check(failures < ways.size * TRIES) { "geen enkele weg naar het gesprek werkt; laatst $why" }
            Thread.sleep(150)
        }

        override fun write(data: ByteArray) {
            var at = 0
            while (at < data.size) {
                val written = track.write(data, at, data.size - at)
                if (written > 0) {
                    at += written
                    frames += written / 2
                } else {
                    track.release()
                    failed("viel weg na $frames klanken ($written)")
                    track = open()
                }
            }
        }

        override fun finish() {
            // Wat stilte erachter, anders blijft het laatste stukje in de buffer steken.
            write(ByteArray(rate))
            val end = frames - rate / 2
            var last = -1
            while (track.playbackHeadPosition in (last + 1) until end) {
                last = track.playbackHeadPosition
                Thread.sleep(300)
            }
            say("klaar met spelen, ${track.playbackHeadPosition} van $frames klanken")
        }

        override fun close() {
            say("sluit af, ${track.playbackHeadPosition} van $frames klanken")
            track.release()
        }

        private companion object {
            /** Zo vaak krijgt elke weg een kans. */
            const val TRIES = 3
        }
    }

    /** Een proces van adb is geen app en heeft dus zelf geen [Context]. */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun shellContext(): Context {
        Looper.prepareMainLooper()
        val type = Class.forName("android.app.ActivityThread")
        val thread = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        type.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        type.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        // Zonder dit loopt het op een Samsung vast.
        runCatching {
            val controller = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"))
                .apply { isAccessible = true }.newInstance(thread)
            type.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, controller)
        }
        val system = type.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        return object : ContextWrapper(system) {
            override fun getPackageName() = "com.android.shell"
            override fun getOpPackageName() = packageName
            override fun getAttributionSource() =
                AttributionSource.Builder(Process.myUid()).setPackageName(packageName).build()
            override fun getApplicationContext() = this
        }
    }
}
