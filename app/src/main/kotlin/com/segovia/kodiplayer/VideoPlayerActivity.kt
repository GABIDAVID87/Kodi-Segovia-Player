package com.segovia.kodiplayer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(12, 10, 12, 10)
        }
        val header = TextView(this).apply {
            text = "SEGOVIA · KODI PLAYER"
            setTextColor(Color.WHITE)
            textSize = 19f
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(header, LinearLayout.LayoutParams(-1, 42))

        urlInput = EditText(this).apply {
            hint = "Pegá el enlace de Google Drive / proxy (https://...)"
            setHintTextColor(0xffaaaaaa.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSelectAllOnFocus(true)
        }
        root.addView(urlInput, LinearLayout.LayoutParams(-1, 52))

        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        buttons.addView(action("REPRODUCIR") { playUrl() })
        buttons.addView(action("PAUSA") { runKodi("Pausa") { KodiLib.player.togglePause() } })
        buttons.addView(action("-10 s") { runKodi("Retroceder") { KodiLib.player.seekBy(-10) } })
        buttons.addView(action("+10 s") { runKodi("Adelantar") { KodiLib.player.seekBy(10) } })
        buttons.addView(action("DETENER") { runKodi("Detener") { KodiLib.player.stop() } })
        root.addView(ScrollView(this).apply { isHorizontalScrollBarEnabled = true; addView(buttons) },
            LinearLayout.LayoutParams(-1, 54))

        video = KodiVideoView(this)
        root.addView(video, LinearLayout.LayoutParams(-1, 0, 1f))

        status = TextView(this).apply {
            setTextColor(0xffdddddd.toInt())
            textSize = 12f
            text = "Esperando inicio del motor…"
            setPadding(4, 6, 4, 6)
        }
        root.addView(status, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        val errorTitle = TextView(this).apply {
            text = "REGISTRO DE ERRORES"
            setTextColor(0xffffcc66.toInt())
            textSize = 13f
            setPadding(4, 6, 4, 2)
        }
        root.addView(errorTitle)
        errorLog = TextView(this).apply {
            setTextColor(0xffff9999.toInt())
            textSize = 10f
            text = lastError
            setPadding(6, 4, 6, 4)
            setBackgroundColor(0xff202020.toInt())
            maxLines = 5
        }
        root.addView(errorLog, LinearLayout.LayoutParams(-1, 76))
        val copy = action("COPIAR ERROR") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Segovia Kodi Player error", lastError))
            Toast.makeText(this, "Registro copiado", Toast.LENGTH_SHORT).show()
        }
        root.addView(copy, LinearLayout.LayoutParams(-1, 46))
        setContentView(root)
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
        setOnClickListener { click() }
    }

    override fun onDestroy() {
        scope.cancel()
        if (engineStarted && isFinishing) runCatching { KodiLib.destroy() }
        super.onDestroy()
    }
}
