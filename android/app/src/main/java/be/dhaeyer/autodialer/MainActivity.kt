package be.dhaeyer.autodialer

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/** Het enige scherm: nummers, de drie instellingen, het bericht en de startknop. */
class MainActivity : Activity() {

    private val number by lazy { findViewById<EditText>(R.id.number) }
    private val timer by lazy { findViewById<Switch>(R.id.timer) }
    private val play by lazy { findViewById<Switch>(R.id.play) }
    private val listen by lazy { findViewById<Button>(R.id.listen) }
    private var preview: MediaPlayer? = null
    private var showing = false
    private var direct = false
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
        setting(R.id.access, "set_access", state.getString("access"))
        setting(R.id.code, "set_code", state.getString("code"))
        setting(R.id.wait, "set_wait", state.getString("wait"), "seconds") { it.toLongOrNull() ?: 0L }

        findViewById<View>(R.id.add).setOnClickListener { addNumber() }
        number.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_DONE).also { if (it) addNumber() }
        }
        play.setOnCheckedChangeListener { _, on -> if (!showing) send("set_play", "on" to on) }
        listen.setOnClickListener { togglePreview() }
        timer.setOnCheckedChangeListener { _, on -> if (!showing) setTimer(on = on) }
        findViewById<View>(R.id.time).setOnClickListener { pickTime() }
        findViewById<View>(R.id.clear).setOnClickListener { send("clear_log") }
        findViewById<View>(R.id.share).setOnClickListener { AppFile.share(this) }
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

    /** Deze velden bewaren zichzelf bij elke toets. */
    private fun setting(
        id: Int, op: String, value: String, name: String = "value", convert: (String) -> Any = { it },
    ) {
        val field = findViewById<EditText>(id)
        field.setText(value)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable) {
                field.error = Core.send(this@MainActivity, op, name to convert(s.toString())).error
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

    // --- Het bericht ---------------------------------------------------------------------

    private fun togglePreview() {
        if (preview != null) return stopPreview()
        val player = MediaPlayer()
        val started = runCatching {
            Core.message(this)!!.use { player.setDataSource(it) }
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

        fill(R.id.numbers, state.getJSONArray("numbers").objects()) { row, entry ->
            val calling = entry.getBoolean("calling")
            row.title.text = entry.getString("number")
            row.detail.text = "Nu bezig"
            row.detail.setTextColor(getColor(R.color.groen))
            row.detail.visible = calling
            row.action.text = "Wis"
            row.action.visible = !calling
            row.action.setOnClickListener { send("remove_number", "id" to entry.getLong("id")) }
        }

        val playing = state.getBoolean("play")
        val present = Core.message(this)?.use { true } ?: false
        play.isChecked = playing
        text(
            R.id.audio,
            when {
                !playing -> "Uit: je praat zelf met de klant en hangt zelf op. De timer belt dan niet."
                present -> "In het Nederlands, Frans en Engels. Daarna hangt de app op."
                else -> "Er zit geen bericht in deze versie van de app."
            },
        )
        listen.visible = playing && present
        findViewById<View>(R.id.wait_row).visible = playing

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
        // Tijdens een ronde is het hulpje bezig.
        if (!running) direct = DirectAudio.ready()
        text(
            R.id.hint,
            listOfNotNull(
                "De app ziet nog niet wanneer er opgenomen wordt. Het bericht start nu na een vaste tijd."
                    .takeUnless { CallWatch.allowed(this) },
                "Het bericht gaat langs de luidspreker. Een voicemail hoort het dan niet."
                    .takeIf { playing && !direct },
                "Bellen via wifi staat aan. Zet het uit, anders hoort een voicemail het bericht niet."
                    .takeIf { playing && direct && callsOverWifi() },
            ).joinToString("\n"),
        )
        findViewById<Button>(R.id.start).apply {
            text = if (running) "Stop" else "Start"
            setBackgroundResource(if (running) R.drawable.stop else R.drawable.start)
        }
        showing = false
    }

    /** Zegt de gsm dat gesprekken nu via wifi gaan? */
    private fun callsOverWifi(): Boolean = runCatching {
        val phone = getSystemService(TelephonyManager::class.java)
            .createForSubscriptionId(SubscriptionManager.getDefaultVoiceSubscriptionId())
        TelephonyManager.NETWORK_TYPE_IWLAN in listOf(phone.voiceNetworkType, phone.dataNetworkType)
    }.getOrDefault(false)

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

    private companion object {
        const val PERMISSIONS = 1
    }
}
