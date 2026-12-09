package com.segovia.kodiplayer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import app.gyrolet.kodilib.KodiLib
import app.gyrolet.kodilib.player.MediaItem
import app.gyrolet.kodilib.ui.KodiVideoView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class VideoPlayerActivity : Activity() {
    private val scope = MainScope()
    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var errorLog: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private var userSeeking = false
    private var pendingSeekTargetMs: Long? = null
    private var pendingSeekStartedAtMs = 0L
    private lateinit var video: KodiVideoView
    private var lastError = "Sin errores registrados."
    private var engineStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildScreen()
        try {
            KodiLib.create(applicationContext)
            engineStarted = true
            status.text = "Iniciando motor Kodi…"
            scope.launch {
                KodiLib.player.state.collect { state ->
                    val item = state.item?.title?.ifBlank { state.item?.label.orEmpty() }.orEmpty()
                    status.text = buildString {
                        append("Estado: ").append(state.status)
                        if (item.isNotBlank()) append("\nArchivo: ").append(item)
                        append("\nPosición: ").append(state.currentPositionMs() / 1000).append(" s")
                        append(" / ").append(state.durationMs / 1000).append(" s")
                        state.error?.let { append("\nError Kodi: ").append(it) }
                    }
                    state.error?.let { recordError("Kodi player: $it") }
                }
            }
            scope.launch {
                while (true) {
                    updateSeekBar()
                    delay(250)
                }
            }
            scope.launch {
                KodiLib.state.collect { engine ->
                    if (engine !is app.gyrolet.kodilib.EngineState.Ready) {
                        val message = when (engine) {
                            is app.gyrolet.kodilib.EngineState.Failed -> engine.message
                            else -> engine.toString()
                        }
                        status.text = "Motor: $message"
                    } else {
                        status.text = "Motor Kodi listo. Pegá el enlace para reproducir."
                    }
                }
            }
        } catch (t: Throwable) {
            recordError("No se pudo iniciar KodiLib: ${t.stackTraceToString()}")
        }
    }

    private fun buildScreen() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(12), dp(16), dp(20))
        }

        val header = TextView(this).apply {
            text = "SEGOVIA KODI PLAYER"
            setTextColor(Color.WHITE)
            textSize = 23f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        content.addView(header, LinearLayout.LayoutParams(-1, dp(52)))

        video = KodiVideoView(this)
        video.setBackgroundColor(Color.BLACK)
        content.addView(video, LinearLayout.LayoutParams(-1, dp(215)))

        // Barra de progreso: permite saltar a cualquier punto de la película.
        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
        }
        positionText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(2), 0, dp(6), 0)
        }
        durationText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(6), 0, dp(2), 0)
        }
        seekBar = SeekBar(this).apply {
            max = 1000
            isFocusable = true
            isFocusableInTouchMode = false
            contentDescription = "Barra para adelantar o retroceder la película"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = Unit

                override fun onStartTrackingTouch(bar: SeekBar) {
                    userSeeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    userSeeking = false
                    seekToBarPosition(bar)
                }
            })
            // En Android TV, las flechas del control remoto modifican el progreso
            // del SeekBar, pero no siempre disparan onStopTrackingTouch.
            setOnKeyListener { _, keyCode, event ->
                val seekKey = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                if (seekKey && event.action == KeyEvent.ACTION_DOWN) {
                    // Pause el refresco mientras se mueve la barra con el control remoto.
                    userSeeking = true
                    false
                } else if (seekKey && event.action == KeyEvent.ACTION_UP) {
                    seekToBarPosition(this)
                    userSeeking = false
                    true
                } else {
                    false
                }
            }
        }
        seekRow.addView(positionText)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, dp(44), 1f))
        seekRow.addView(durationText)
        content.addView(seekRow, LinearLayout.LayoutParams(-1, dp(48)))

        val urlLabel = TextView(this).apply {
            text = "ENLACE DE LA PELÍCULA"
            setTextColor(0xffdddddd.toInt())
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, dp(18), 0, dp(5))
        }
        content.addView(urlLabel)

        urlInput = EditText(this).apply {
            hint = "Pegá el enlace de Google Drive / proxy"
            setHintTextColor(0xffaaaaaa.toInt())
            setTextColor(Color.WHITE)
            textSize = 16f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSelectAllOnFocus(true)
            setPadding(dp(12), 0, dp(12), 0)
            setBackgroundColor(0xff242424.toInt())
        }
        content.addView(urlInput, LinearLayout.LayoutParams(-1, dp(56)))

        val playButton = action("▶  REPRODUCIR") { playUrl() }
        playButton.textSize = 17f
        playButton.setTextColor(Color.WHITE)
        playButton.setBackgroundColor(0xff1769aa.toInt())
        val playParams = LinearLayout.LayoutParams(-1, dp(58))
        playParams.topMargin = dp(12)
        content.addView(playButton, playParams)

        fun controlRow(first: View, second: View) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val params = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginEnd = dp(6)
            }
            row.addView(first, params)
            val secondParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginStart = dp(6)
            }
            row.addView(second, secondParams)
            val rowParams = LinearLayout.LayoutParams(-1, dp(56)).apply {
                topMargin = dp(10)
            }
            content.addView(row, rowParams)
        }

        val pauseButton = action("Ⅱ  PAUSAR") {
            runKodi("Pausa") { KodiLib.player.togglePause() }
        }
        val backButton = action("−10 SEG") {
            runKodi("Retroceder") { KodiLib.player.seekBy(-10) }
        }
        val forwardButton = action("+10 SEG") {
            runKodi("Adelantar") { KodiLib.player.seekBy(10) }
        }
        listOf(pauseButton, backButton, forwardButton).forEach {
            it.textSize = 16f
            it.setTextColor(Color.WHITE)
            it.setBackgroundColor(0xff333333.toInt())
        }
        controlRow(pauseButton, backButton)
        val stopButton = action("DETENER") {
            runKodi("Detener") { KodiLib.player.stop() }
        }.apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xff8b2525.toInt())
        }
        controlRow(forwardButton, stopButton)

        status = TextView(this).apply {
            setTextColor(0xffeeeeee.toInt())
            textSize = 14f
            text = "Esperando inicio del motor…"
            setPadding(dp(4), dp(14), dp(4), dp(10))
        }
        content.addView(status, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        val errorTitle = TextView(this).apply {
            text = "REGISTRO DE ERRORES"
            setTextColor(0xffffcc66.toInt())
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(4), dp(8), dp(4), dp(6))
        }
        content.addView(errorTitle)

        errorLog = TextView(this).apply {
            setTextColor(0xffff9999.toInt())
            textSize = 12f
            text = lastError
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(0xff202020.toInt())
            maxLines = 4
        }
        content.addView(errorLog, LinearLayout.LayoutParams(-1, dp(76)))

        val copy = action("COPIAR ERROR") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Segovia Kodi Player error", lastError))
            Toast.makeText(this, "Registro copiado", Toast.LENGTH_SHORT).show()
        }
        copy.textSize = 15f
        val copyParams = LinearLayout.LayoutParams(-1, dp(52)).apply {
            topMargin = dp(10)
        }
        content.addView(copy, copyParams)

        // Resaltado visible para navegar con las flechas del control remoto.
        applyTvFocus(playButton, 0xff1769aa.toInt())
        applyTvFocus(pauseButton, 0xff333333.toInt())
        applyTvFocus(backButton, 0xff333333.toInt())
        applyTvFocus(forwardButton, 0xff333333.toInt())
        applyTvFocus(stopButton, 0xff8b2525.toInt())
        applyTvFocus(copy, 0xff333333.toInt())
        applyTvFocus(urlInput, 0xff242424.toInt())
        seekBar.setOnFocusChangeListener { focusedView, hasFocus ->
            focusedView.background = focusOutline(hasFocus, Color.TRANSPARENT)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            setBackgroundColor(Color.BLACK)
            addView(content)
        }
        setContentView(scroll)
        playButton.requestFocus()
    }

    private fun seekToBarPosition(bar: SeekBar) {
        val duration = runCatching { KodiLib.player.currentState.durationMs }.getOrDefault(0L)
        if (duration > 0L) {
            val target = (duration * bar.progress / 1000).coerceIn(0L, duration)
            pendingSeekTargetMs = target
            pendingSeekStartedAtMs = SystemClock.elapsedRealtime()
            positionText.text = formatTime(target)
            runKodi("Buscar posición") {
                KodiLib.player.seekTo(target)
            }
        }
    }

    private fun updateSeekBar() {
        if (!::seekBar.isInitialized || userSeeking || !engineStarted) return
        runCatching {
            val playerState = KodiLib.player.currentState
            val position = playerState.currentPositionMs().coerceAtLeast(0L)
            val duration = playerState.durationMs.coerceAtLeast(0L)
            val pendingTarget = pendingSeekTargetMs
            val waitingForSeek = pendingTarget != null &&
                kotlin.math.abs(position - pendingTarget) > 2500L &&
                SystemClock.elapsedRealtime() - pendingSeekStartedAtMs < 10000L

            if (pendingTarget != null && !waitingForSeek) {
                pendingSeekTargetMs = null
            }

            val displayedPosition = if (waitingForSeek) pendingTarget!! else position
            positionText.text = formatTime(displayedPosition)
            durationText.text = formatTime(duration)
            seekBar.isEnabled = duration > 0L
            seekBar.progress = if (duration > 0L) {
                ((displayedPosition.coerceIn(0L, duration) * 1000L) / duration).toInt()
            } else {
                0
            }
        }.onFailure {
            recordError("No se pudo actualizar la barra de reproducción: ${it.message}")
        }
    }

    private fun formatTime(milliseconds: Long): String {
        val totalSeconds = milliseconds / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    private fun playUrl() {
        val value = urlInput.text.toString().trim()
        if (value.isBlank()) {
            Toast.makeText(this, "Pegá primero el enlace del video", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = runCatching { Uri.parse(value) }.getOrElse {
            recordError("URL inválida: $value\n$it")
            return
        }
        if (uri.scheme !in listOf("http", "https", "file", "content")) {
            recordError("Esquema no admitido: ${uri.scheme}")
            return
        }
        try {
            status.text = "Enviando enlace al motor Kodi…"
            KodiLib.player.open(MediaItem.fromUri(uri)).then(
                onError = { recordError("Fallo al abrir URL: ${it.stackTraceToString()}") }
            ) { status.text = "Solicitud de reproducción enviada." }
        } catch (t: Throwable) {
            recordError("Excepción al iniciar reproducción: ${t.stackTraceToString()}")
        }
    }

    private fun runKodi(label: String, operation: () -> app.gyrolet.kodilib.KodiCall<*>) {
        try {
            operation().then(onError = { recordError("$label: ${it.stackTraceToString()}") }) {
                status.text = "$label: comando enviado al motor."
            }
        } catch (t: Throwable) {
            recordError("$label: ${t.stackTraceToString()}")
        }
    }

    private fun recordError(message: String) {
        lastError = "${java.time.LocalDateTime.now()}\n$message\n\n$lastError".take(12000)
        runOnUiThread {
            errorLog.text = lastError
            status.text = "Se registró un error. Podés copiarlo."
        }
    }

    private fun action(label: String, click: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        isFocusableInTouchMode = false
        setOnClickListener { click() }
    }

    private fun applyTvFocus(view: View, normalColor: Int) {
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        view.background = focusOutline(false, normalColor)
        view.setOnFocusChangeListener { focusedView, hasFocus ->
            focusedView.background = focusOutline(hasFocus, normalColor)
            if (focusedView is TextView) focusedView.setTextColor(Color.WHITE)
        }
    }

    private fun focusOutline(focused: Boolean, normalColor: Int): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 9f * density
            setColor(if (focused) 0xff245b78.toInt() else normalColor)
            setStroke(
                if (focused) (3f * density).toInt() else (1f * density).toInt(),
                if (focused) 0xffffd54f.toInt() else 0xff666666.toInt()
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        if (engineStarted && isFinishing) runCatching { KodiLib.destroy() }
        super.onDestroy()
    }
}
