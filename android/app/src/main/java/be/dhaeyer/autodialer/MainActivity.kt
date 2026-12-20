package be.dhaeyer.autodialer

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** Het enige scherm: nummers, de drie instellingen, de mp3 en de startknop. */
class MainActivity : Activity() {

    private val number by lazy { findViewById<EditText>(R.id.number) }
    private val timer by lazy { findViewById<Switch>(R.id.timer) }
    private val listen by lazy { findViewById<Button>(R.id.listen) }
    private var preview: MediaPlayer? = null
    private var showing = false
    private var startAfterPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        val state = Core.send(this, "state").state
        affix(R.id.prefix, "set_prefix", state.getString("prefix"))
        affix(R.id.suffix, "set_suffix", state.getString("suffix"))

        findViewById<View>(R.id.add).setOnClickListener { addNumber() }
        number.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_DONE).also { if (it) addNumber() }
        }
        findViewById<View>(R.id.pick).setOnClickListener { pickAudio() }
        listen.setOnClickListener { togglePreview() }
        timer.setOnCheckedChangeListener { _, on -> if (!showing) setTimer(on = on) }
        findViewById<View>(R.id.time).setOnClickListener { pickTime() }
        findViewById<View>(R.id.clear).setOnClickListener { send("clear_log") }
        findViewById<View>(R.id.start).setOnClickListener { startOrStop() }
    }

    override fun onStart() {
        super.onStart()
        Core.listener = ::show
        show(Core.send(this, "state").state)
        Timer.set(this)
    }

    override fun onStop() {
        Core.listener = null
        stopPreview()
        super.onStop()
    }

    private fun send(op: String, vararg values: Pair<String, Any>): String? {
        val error = Core.send(this, op, *values).error
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        return error
    }

    /** Een voor- of achtervoegsel bewaart zichzelf bij elke toets. */
    private fun affix(id: Int, op: String, value: String) {
        val field = findViewById<EditText>(id)
        field.setText(value)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable) {
                field.error = Core.send(this@MainActivity, op, "value" to s.toString()).error
            }
        })
    }

    private fun addNumber() {
        if (number.text.isBlank()) return
        if (send("add_numbers", "text" to number.text.toString()) == null) number.text.clear()
    }

    // --- Starten --------------------------------------------------------------------

    private fun startOrStop() {
        val running = DialService.current
        if (running != null) return running.event("stop")
        // Een nummer dat nog in het veld staat, hoort er ook bij.
        if (number.text.isNotBlank()) {
            addNumber()
            if (number.text.isNotBlank()) return
        }
        startAfterPermission = !askPermissions()
        if (!startAfterPermission) start()
    }

    private fun start() {
        stopPreview()
        DialService.start(this, scheduled = false)
    }

    /** `true` als alles er al is; anders vraagt Android het nu. */
    private fun askPermissions(): Boolean {
        val wanted = DialService.PERMISSIONS.toMutableList()
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (DialService.PERMISSIONS.none { it in missing }) return true
        requestPermissions(missing.toTypedArray(), PERMISSIONS)
        return false
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val allowed = DialService.PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (!allowed) {
            Toast.makeText(this, "Zonder die toestemming kan de app niet bellen.", Toast.LENGTH_LONG).show()
        } else if (startAfterPermission) {
            start()
        }
        startAfterPermission = false
    }

    // --- De timer -------------------------------------------------------------------

    private fun timerNow(): JSONObject = Core.send(this, "state").state.getJSONObject("timer")

    private fun setTimer(
        on: Boolean = timerNow().getBoolean("on"),
        hour: Int = timerNow().getInt("hour"),
        minute: Int = timerNow().getInt("minute"),
    ) {
        send("set_timer", "on" to on, "hour" to hour, "minute" to minute)
        Timer.set(this)
        // Om 14u kan niemand nog op "Toestaan" tikken.
        if (on) askPermissions()
    }

    private fun pickTime() {
        val now = timerNow()
        TimePickerDialog(
            this, { _, hour, minute -> setTimer(hour = hour, minute = minute) },
            now.getInt("hour"), now.getInt("minute"), true,
        ).show()
    }

    // --- De mp3 ---------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun pickAudio() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).setType("audio/*").addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(Intent.createChooser(intent, "Kies een mp3"), AUDIO)
    }

    @Deprecated("Volstaat hier")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val uri = data?.data
        if (code == AUDIO && result == RESULT_OK && uri != null) copyAudio(uri)
    }

    private fun copyAudio(uri: Uri) {
        stopPreview()
        val target = Core.audioFile(this)
        val fresh = target.resolveSibling("boodschap.nieuw")
        thread {
            val seconds = runCatching {
                contentResolver.openInputStream(uri)!!.use { from -> fresh.outputStream().use(from::copyTo) }
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(fresh.path)
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() / 1000 + 1
                } finally {
                    reader.release()
                }
            }.getOrNull()
            val name = runCatching { nameOf(uri) }.getOrNull() ?: "gekozen mp3"
            runOnUiThread {
                if (seconds != null && fresh.renameTo(target)) {
                    send("set_audio", "name" to name, "seconds" to seconds)
                } else {
                    Toast.makeText(this, "Dat bestand kan niet afgespeeld worden.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun nameOf(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun togglePreview() {
        if (preview != null) return stopPreview()
        val player = MediaPlayer()
        val started = runCatching {
            player.setDataSource(Core.audioFile(this).path)
            player.setOnCompletionListener { stopPreview() }
            player.prepare()
            player.start()
        }.isSuccess
        if (!started) return player.release()
        preview = player
        listen.text = "Stop"
    }

    private fun stopPreview() {
        preview?.release()
        preview = null
        listen.text = "Beluister"
    }

    // --- Tonen ----------------------------------------------------------------------

    private fun show(state: JSONObject) {
        showing = true
        val running = state.getBoolean("running")
        val affixed = state.getString("prefix").isNotEmpty() || state.getString("suffix").isNotEmpty()

        fill(R.id.numbers, state.getJSONArray("numbers").objects()) { row, entry ->
            val error = entry.text("error")
            val calling = entry.getBoolean("calling")
            row.title.text = entry.getString("number")
            row.detail.text = when {
                error != null -> error
                calling -> "Wordt nu gebeld"
                else -> "Belt ${entry.getString("dial")}"
            }
            row.detail.setTextColor(
                getColor(if (error != null) R.color.rood else if (calling) R.color.groen else R.color.zacht),
            )
            row.detail.visible = affixed || calling || error != null
            row.action.text = "Wis"
            row.action.visible = !calling
            row.action.setOnClickListener { send("remove_number", "id" to entry.getLong("id")) }
        }

        val audio = state.optJSONObject("audio")
        text(
            R.id.audio,
            audio?.let { "${it.getString("name")} (${length(it.getLong("seconds"))})" } ?: "Nog geen mp3 gekozen.",
        )
        listen.visible = audio != null

        val time = state.getJSONObject("timer")
        timer.isChecked = time.getBoolean("on")
        findViewById<Button>(R.id.time).text =
            String.format(Locale.ROOT, "%02d:%02d", time.getInt("hour"), time.getInt("minute"))
        text(
            R.id.next,
            if (state.isNull("next_run")) "Uitgeschakeld" else "Volgende keer: ${moment(state.getLong("next_run"))}",
        )

        val log = state.getJSONArray("log").objects()
        findViewById<View>(R.id.log_panel).visible = log.isNotEmpty()
        fill(R.id.log, log) { row, line ->
            row.title.text = line.getString("number")
            row.detail.text = "${moment(line.getLong("at"))}: ${line.getString("result")}"
            row.action.text = "Opnieuw"
            row.action.setOnClickListener { send("add_numbers", "text" to line.getString("number")) }
        }

        text(R.id.status, state.getString("status"))
        text(R.id.problem, state.text("problem").orEmpty())
        text(
            R.id.hint,
            if (CallWatch.allowed(this)) "" else
                "De app ziet nog niet wanneer er opgenomen wordt. De mp3 start nu 20 seconden na het bellen.",
        )
        findViewById<Button>(R.id.start).apply {
            text = if (running) "Stop" else "Start"
            setBackgroundResource(if (running) R.drawable.stop else R.drawable.start)
        }
        showing = false
    }

    private class Row(view: View) {
        val title: TextView = view.findViewById(R.id.title)
        val detail: TextView = view.findViewById(R.id.detail)
        val action: Button = view.findViewById(R.id.action)
    }

    private fun fill(id: Int, items: List<JSONObject>, bind: (Row, JSONObject) -> Unit) {
        val list = findViewById<LinearLayout>(id)
        while (list.childCount > items.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < items.size) layoutInflater.inflate(R.layout.row, list, true)
        items.forEachIndexed { index, item -> bind(Row(list.getChildAt(index)), item) }
    }

    /** Zet een tekst; zonder tekst neemt de regel geen plaats in. */
    private fun text(id: Int, value: String) {
        findViewById<TextView>(id).apply {
            text = value
            visible = value.isNotEmpty()
        }
    }

    private var View.visible: Boolean
        get() = visibility == View.VISIBLE
        set(value) {
            visibility = if (value) View.VISIBLE else View.GONE
        }

    private fun moment(seconds: Long): String =
        SimpleDateFormat("EEEE d MMMM 'om' HH:mm", Locale("nl", "BE")).format(Date(seconds * 1000))

    private fun length(seconds: Long): String = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)

    private companion object {
        const val PERMISSIONS = 1
        const val AUDIO = 2
    }
}
