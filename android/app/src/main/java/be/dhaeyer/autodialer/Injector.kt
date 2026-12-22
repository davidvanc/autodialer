package be.dhaeyer.autodialer

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Waar de klanken naartoe gaan. */
interface Sink : Closeable {
    fun write(data: ByteArray, count: Int)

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
    fun serve(line: Connection, possible: () -> Boolean, sink: (rate: Int) -> Sink) {
        val answer = try {
            when (line.input.readByte().toInt()) {
                READY -> if (possible()) "" else "deze gsm laat het niet toe"
                PLAY -> "".also { play(line, sink) }
                else -> "onbekende vraag"
            }
        } catch (e: EOFException) {
            return // De app haakte af: er is opgehangen.
        } catch (e: Throwable) {
            ((e as? InvocationTargetException)?.targetException ?: e).toString()
        }
        line.output.writeUTF(answer)
        line.output.flush()
    }

    private fun play(line: Connection, sink: (Int) -> Sink) {
        val rate = line.input.readInt()
        var left = line.input.readInt()
        sink(rate).use {
            val data = ByteArray(4096)
            while (left > 0) {
                val count = minOf(left, data.size)
                line.input.readFully(data, 0, count)
                it.write(data, count)
                left -= count
            }
            it.finish()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val context = shellContext()
        val audio = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        val owner = context.packageManager.getPackageUid(PACKAGE, 0)
        val server = ServerSocket(PORT, 5, InetAddress.getLoopbackAddress())
        Log.i(TAG, "hulpje klaar, geluid insteken mogelijk: ${possible(audio)}")
        while (true) {
            runCatching {
                server.accept().use { socket ->
                    if (appOf(socket) != owner) return@use
                    serve(
                        Connection(socket.getInputStream(), socket.getOutputStream(), socket),
                        { possible(audio) }, { rate -> Uplink(audio, rate) },
                    )
                }
            }.onFailure { Log.w(TAG, "hulpje", it) }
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

    /** De kant van het gesprek die de ander hoort. */
    private class Uplink(audio: AudioManager, private val rate: Int) : Sink {
        private var frames = 0
        private val track = AudioManager::class.java
            .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
            .invoke(
                audio,
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            ) as AudioTrack

        init {
            check(track.state == AudioTrack.STATE_INITIALIZED) { "geen geluidskanaal naar het gesprek" }
            track.play()
            Log.i(TAG, "hulpje speelt, $rate Hz")
        }

        override fun write(data: ByteArray, count: Int) {
            var at = 0
            while (at < count) {
                val written = track.write(data, at, count - at)
                check(written > 0) { "het geluidskanaal weigert klanken ($written)" }
                at += written
            }
            frames += count / 2
        }

        override fun finish() {
            val end = frames
            // Wat stilte erachter, anders blijft het laatste stukje in de buffer steken.
            write(ByteArray(rate), rate)
            var last = -1
            while (track.playbackHeadPosition < end) {
                check(track.playbackHeadPosition != last) { "het geluid bleef steken op $last van $end" }
                last = track.playbackHeadPosition
                Thread.sleep(500)
            }
            Log.i(TAG, "hulpje klaar met spelen: $end klanken")
        }

        override fun close() {
            Log.i(TAG, "hulpje sluit af op ${track.playbackHeadPosition} van $frames klanken")
            track.release()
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
