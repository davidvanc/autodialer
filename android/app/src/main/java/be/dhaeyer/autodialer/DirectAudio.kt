package be.dhaeyer.autodialer

import android.util.Log
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Een opname uit een wav-bestand: 16 bits, mono. */
class Wave(val rate: Int, val pcm: ByteArray) {
    val seconds get() = pcm.size / 2 / rate

    companion object {
        fun read(file: ByteArray): Wave {
            val data = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
            var rate = 0
            var at = 12
            while (at + 8 <= file.size) {
                val size = data.getInt(at + 4)
                when (String(file, at, 4, Charsets.US_ASCII)) {
                    "fmt " -> {
                        val plain = data.getShort(at + 8).toInt() == 1
                        val mono = data.getShort(at + 10).toInt() == 1
                        require(plain && mono && data.getShort(at + 22).toInt() == 16) { "geen wav van 16 bits in mono" }
                        rate = data.getInt(at + 12)
                    }
                    "data" -> return Wave(rate, file.copyOfRange(at + 8, minOf(at + 8 + size, file.size)))
                }
                at += 8 + size + size % 2
            }
            error("geen geluid in het wav-bestand")
        }
    }
}

/** De lijn tussen de app en het hulpje. */
class Connection(input: InputStream, output: OutputStream, private val end: Closeable) : Closeable by end {
    val input = DataInputStream(input.buffered())
    val output = DataOutputStream(output.buffered())
}

/**
 * Laat het hulpje ([Injector]) een opname rechtstreeks in het gesprek steken. Langs de
 * luidspreker filtert de gsm ze weg als echo; een mens in dezelfde kamer merkt dat niet, een
 * voicemail wel.
 *
 * [done] krijgt `null` als alles gespeeld is, en anders wat er misliep. Het komt van een
 * andere thread.
 */
class DirectAudio(wave: Wave, done: (String?) -> Unit) : Closeable {
    @Volatile private var connection: Connection? = null
    @Volatile private var closed = false

    init {
        thread(name = "bericht") {
            val problem = runCatching {
                open().use {
                    connection = it
                    if (closed) return@thread
                    // Weigert het hulpje, dan breekt het schrijven af; de reden staat in het antwoord.
                    runCatching { Injector.askPlay(it, wave) }
                    it.input.readUTF().ifEmpty { null }
                }
            }.getOrElse { it.toString() }
            if (!closed) {
                problem?.let { Log.w(Injector.TAG, "rechtstreeks spelen lukt niet: $it") }
                done(problem)
            }
        }
    }

    override fun close() {
        closed = true
        connection?.close()
    }

    companion object {
        /** Zo vindt de app het hulpje. */
        var open: () -> Connection = {
            val socket = Socket(InetAddress.getLoopbackAddress(), Injector.PORT)
            Connection(socket.getInputStream(), socket.getOutputStream(), socket)
        }

        private val asker = Executors.newSingleThreadExecutor { Thread(it, "hulpje?").apply { isDaemon = true } }

        /** Draait het hulpje, en kan het op deze gsm geluid in een gesprek steken? */
        fun ready(): Boolean = runCatching {
            // Android verbiedt netwerk op de hoofdthread, ook binnen de gsm.
            asker.submit<Boolean> { open().use { Injector.askReady(it) } }.get(1, TimeUnit.SECONDS)
        }.getOrDefault(false)
    }
}
