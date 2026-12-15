package com.segovia.kodiplayer

import android.content.Intent
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import app.gyrolet.kodilib.KodiLib
import app.gyrolet.kodilib.player.MediaItem
import app.gyrolet.kodilib.player.MediaTarget
import app.gyrolet.kodilib.playlist.KodiPlaylist
import app.gyrolet.kodilib.ui.KodiVideoView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject
import com.segovia.tv.ui.ImageLoader
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import androidx.mediarouter.app.MediaRouteButton
import androidx.fragment.app.FragmentActivity
import androidx.activity.OnBackPressedCallback

class VideoPlayerActivity : FragmentActivity() {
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
    private var pendingSeekConfirmedAtMs = 0L
    private lateinit var video: KodiVideoView
    private var lastError = "Sin errores registrados."
    private var engineStarted = false
    private var fullScreenPlayer = false
    private lateinit var fullSeek: SeekBar
    private lateinit var fullPos: TextView
    private lateinit var fullDur: TextView
    private lateinit var pauseControl: ImageButton
    private var zoomLevel = 1
    private val overlayHandler = Handler(Looper.getMainLooper())
    private val hidePlayerOverlayRunnable = Runnable { hidePlayerOverlay() }
    private var fullScreenRoot: FrameLayout? = null
    private var fullScreenHeader: View? = null
    private var fullScreenControls: View? = null
    private var fullScreenPlaylistToggle: View? = null
    private var fullScreenPlaylistPanel: View? = null
    private var fullScreenContentTitle: TextView? = null
    private var fullScreenClock: android.widget.TextClock? = null
    private var fullScreenCastButton: MediaRouteButton? = null
    private var castContext: CastContext? = null
    private var castSessionListener: SessionManagerListener<CastSession>? = null
    private var castSourceUrl: String? = null
    private var castSourceTitle: String = "Reproduciendo"
    private var localCastServer: LocalCastHttpServer? = null

    private var progressUrls: List<String> = emptyList()
    private var progressTitles: List<String> = emptyList()
    private var progressPosters: List<String> = emptyList()
    private var progressSeasons: List<Int> = emptyList()
    private var progressEpisodes: List<Int> = emptyList()
    private var progressSeriesTitle: String = ""
    private var progressMovieTitle: String = ""
    private var progressBannerUrl: String = ""
    private var progressMoviePoster: String = ""
    private var progressSynopsis: String = ""
    private var progressIsSeries: Boolean = false
    private var currentPlaylistIndex: Int = 0
    private var lastProgressWriteAt: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Si la playlist lateral está abierta, ATRÁS solo la cierra.
        // El reproductor permanece activo; ATRÁS vuelve a salir únicamente
        // cuando el panel de capítulos ya está cerrado.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val panel = fullScreenPlaylistPanel
                if (fullScreenPlayer && panel?.visibility == View.VISIBLE) {
                    panel.visibility = View.GONE
                    showPlayerOverlay()
                    fullScreenPlaylistToggle?.requestFocus()
                } else {
                    finish()
                }
            }
        })
        // La Activity se abre exclusivamente desde Segovia TV.
        // Mostrar inmediatamente una pantalla de reproducción mientras Kodi
        // inicializa el motor y prepara la playlist en segundo plano.
        video = KodiVideoView(this).apply { setBackgroundColor(Color.BLACK) }
        val loadingRoot = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            val loadingText = TextView(this@VideoPlayerActivity).apply {
                text = "SEGOVIA TV\n\nPreparando reproducción…"
                setTextColor(Color.WHITE)
                textSize = 20f
                gravity = Gravity.CENTER
                setLineSpacing(dp(8).toFloat(), 1f)
                isFocusable = false
            }
            addView(
                loadingText,
                FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)
            )
        }
        setContentView(loadingRoot)
        try {
            if (isPhoneDevice()) initializeCast()
            // La creación del motor Kodi puede tardar: el usuario ya ve el
            // reproductor y el mensaje de carga desde que se abre la Activity.
            setLoadingMessage("Iniciando motor Kodi…")
            KodiLib.create(applicationContext)
            engineStarted = true
            setStatus("Iniciando motor Kodi…")
            scope.launch {
                KodiLib.player.state.collect { state ->
                    val item = state.item?.title?.ifBlank { state.item?.label.orEmpty() }.orEmpty()
                    setStatus(buildString {
                        append("Estado: ").append(state.status)
                        if (item.isNotBlank()) append("\nArchivo: ").append(item)
                        append("\nPosición: ").append(state.currentPositionMs() / 1000).append(" s")
                        append(" / ").append(state.durationMs / 1000).append(" s")
                        state.error?.let { append("\nError Kodi: ").append(it) }
                    })
                    state.error?.let { recordError("Kodi player: $it") }
                }
            }
            scope.launch {
                while (true) {
                    updateSeekBar()
                    if (fullScreenPlayer) refreshFullScreen()
                    delay(250)
                }
            }
            scope.launch {
                while (true) {
                    saveCurrentPlaybackProgress()
                    delay(2000)
                }
            }
            openIncomingIntentIfPresent()
            scope.launch {
                KodiLib.state.collect { engine ->
                    if (engine !is app.gyrolet.kodilib.EngineState.Ready) {
                        val message = when (engine) {
                            is app.gyrolet.kodilib.EngineState.Failed -> engine.message
                            else -> engine.toString()
                        }
                        setStatus("Motor: $message")
                    } else {
                        setStatus("Motor Kodi listo.")
                    }
                }
            }
        } catch (t: Throwable) {
            recordError("No se pudo iniciar KodiLib: ${t.stackTraceToString()}")
        }
    }

    private fun setLoadingMessage(message: String) {
        runOnUiThread {
            val root = findViewById<FrameLayout>(android.R.id.content)
                ?.getChildAt(0) as? FrameLayout ?: return@runOnUiThread
            val label = root.getChildAt(0) as? TextView ?: return@runOnUiThread
            label.text = "SEGOVIA TV\n\n$message"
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
        // Cuando Segovia TV abre el reproductor, no mostramos el campo de enlace:
        // la pantalla debe quedar dedicada únicamente al video y sus controles.
        if (intent.getBooleanExtra("from_external", false)) {
            urlLabel.visibility = View.GONE
            urlInput.visibility = View.GONE
        }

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


    private fun showFullScreen() {
        fullScreenPlayer = true
        window.decorView.systemUiVisibility = 5894 or 1024 or 512 or 4096
        (video.parent as? ViewGroup)?.removeView(video)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))

        // HUD inspirado en player_hud.xml de VLC: cabecera arriba, tiempos y
        // barra encima de los controles, y botones con su tamaño intrínseco.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(14), dp(72), dp(6))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xdd080808.toInt(), 0x66080808, Color.TRANSPARENT)
            )
        }
        val brand = TextView(this).apply {
            text = "SEGOVIA TV"
            setTextColor(0xffffd329.toInt())
            textSize = 21f
            letterSpacing = 0.08f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        header.addView(brand, LinearLayout.LayoutParams(-1, dp(30)))

        val seriesTitle = intent.getStringExtra("segovia_series_title")
            ?: intent.getStringExtra("series_title")
            ?: intent.getStringExtra("EXTRA_SEGOVIA_SERIE_NAME")
            ?: ""
        val movieTitle = intent.getStringExtra("title")
            ?: intent.getStringExtra(Intent.EXTRA_TITLE)
            ?: intent.getStringExtra("content_title")
            ?: intent.getStringExtra("item_title")
            ?: KodiLib.player.currentState.item?.title
            ?: "Reproduciendo"
        fun readNumber(vararg keys: String): Int {
            for (key in keys) {
                val value = intent.extras?.get(key)
                val number = when (value) {
                    is Int -> value
                    is Long -> value.toInt()
                    is String -> value.toIntOrNull()
                    else -> null
                }
                if (number != null) return number
            }
            return 0
        }
        val seasonNumber = readNumber("segovia_season", "season", "EXTRA_SEGOVIA_SEASON")
        val episodeNumber = readNumber("segovia_episode", "episode", "EXTRA_SEGOVIA_EPISODE")

        // El título recibido desde Segovia TV puede ser el nombre completo del archivo,
        // incluyendo otra vez la serie, temporada y número de capítulo.
        // En la cabecera mostramos únicamente el título real del capítulo, si existe.
        fun cleanEpisodeTitle(rawTitle: String): String {
            var cleaned = rawTitle.trim()
            if (cleaned.isBlank()) return ""
            if (seriesTitle.isNotBlank()) {
                cleaned = cleaned.replaceFirst(
                    Regex("^" + Regex.escape(seriesTitle) + "\\s*[-–—:|·]*\\s*", RegexOption.IGNORE_CASE),
                    ""
                )
            }
            if (seasonNumber > 0) {
                cleaned = cleaned.replaceFirst(
                    Regex("^(?:T|S|TEMPORADA)\\s*0*${seasonNumber}\\s*[-–—:|·]*\\s*", RegexOption.IGNORE_CASE),
                    ""
                )
            }
            if (episodeNumber > 0) {
                cleaned = cleaned.replaceFirst(
                    Regex("^(?:(?:CAP[IÍ]TULO|EPISODIO)\\s*0*${episodeNumber}|E\\s*0*${episodeNumber})\\s*[-–—:|·]*\\s*", RegexOption.IGNORE_CASE),
                    ""
                )
            }
            cleaned = cleaned.trim().trim('-', '–', '—', ':', '|', '·').trim()
            if (cleaned.equals(seriesTitle, true)) return ""
            return cleaned
        }

        val episodeTitle = sequenceOf(
            intent.getStringExtra("segovia_episode_title"),
            intent.getStringExtra("episode_title"),
            intent.getStringExtra("chapter_title")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()
            ?: cleanEpisodeTitle(movieTitle)

        val contentLine = TextView(this).apply {
            text = if (seriesTitle.isNotBlank()) buildString {
                append(seriesTitle)
                if (seasonNumber > 0) append("  ·  T").append(seasonNumber)
                if (episodeNumber > 0) append("  ·  CAPÍTULO ").append(episodeNumber)
                if (episodeTitle.isNotBlank()) append("  ·  ").append(episodeTitle)
            } else movieTitle
            setTextColor(0xffeeeeee.toInt())
            textSize = 15f
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        header.addView(contentLine, LinearLayout.LayoutParams(-1, dp(26)))
        fullScreenContentTitle = contentLine
        root.addView(header, FrameLayout.LayoutParams(-1, dp(76), Gravity.TOP or Gravity.START))

        // Botón Google Cast en el espacio del antiguo botón de captura; reloj a su lado.
        val topRightActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), dp(16), 0)
        }
        if (isPhoneDevice()) {
            val castButton = MediaRouteButton(this).apply {
                contentDescription = "Enviar video a TV o Chromecast"
                isFocusable = true
                isFocusableInTouchMode = false
                minimumWidth = dp(44)
                minimumHeight = dp(44)
                setOnFocusChangeListener { _, focused -> alpha = if (focused) 1f else 0.92f }
            }
            runCatching {
                CastButtonFactory.setUpMediaRouteButton(applicationContext, castButton)
                getDrawable(R.drawable.ic_cast_segovia)?.mutate()?.let { icon ->
                    icon.setTint(Color.WHITE)
                    castButton.setRemoteIndicatorDrawable(icon)
                }
            }.onFailure { recordError("No se pudo preparar el botón Google Cast: ${it.message}") }
            topRightActions.addView(castButton, LinearLayout.LayoutParams(dp(44), dp(44)))
            fullScreenCastButton = castButton
        }
        val clock = android.widget.TextClock(this).apply {
            format12Hour = "h:mm a"
            format24Hour = "HH:mm"
            setTextColor(Color.WHITE)
            textSize = 18f
            setShadowLayer(11f, 0f, 2f, 0x99000000.toInt())
            setPadding(dp(8), 0, 0, 0)
            contentDescription = "Hora actual"
        }
        topRightActions.addView(clock, LinearLayout.LayoutParams(-2, dp(40)))
        root.addView(topRightActions, FrameLayout.LayoutParams(-2, dp(52), Gravity.TOP or Gravity.END))
        fullScreenClock = clock

        // El icono es el vector original ic_player_playqueue de VLC (28dp).
        val playlistTitles = intent.getStringArrayListExtra("segovia_direct_titles")
            ?: intent.getStringArrayListExtra("segovia_titles")
            ?: arrayListOf()
        val playlistUrls = intent.getStringArrayListExtra("segovia_direct_urls")
            ?: intent.getStringArrayListExtra("segovia_urls")
            ?: arrayListOf()
        // Igual que STV-VLC: solo una serie con varios capítulos tiene playlist.
        val isSeries = intent.getBooleanExtra("from_external", false) &&
            intent.getStringExtra("content_type").equals("series", ignoreCase = true) &&
            playlistUrls.size > 1 && playlistTitles.size > 1
        currentPlaylistIndex = intent.getIntExtra("segovia_direct_start_index", currentPlaylistIndex)
            .coerceAtLeast(0).coerceAtMost((playlistUrls.size - 1).coerceAtLeast(0))
        var previousEpisodeButton: ImageButton? = null
        var nextEpisodeButton: ImageButton? = null

        var playlistPanel: LinearLayout? = null
        var playlistToggle: ImageButton? = null
        // STV-VLC: el icono y el panel de playlist existen únicamente en series.
        if (isSeries) {
            val playlist = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(18), dp(12), dp(14))
                background = GradientDrawable().apply {
                    setColor(0xe6101420.toInt())
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), 0x55777777)
                }
            }
            val playlistHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val playlistBanner = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(0xff252a34.toInt())
                }
            }
            playlistHeader.addView(playlistBanner, LinearLayout.LayoutParams(dp(112), dp(72)).apply {
                marginEnd = dp(12)
            })
            val metadata = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            metadata.addView(TextView(this).apply {
                text = seriesTitle.ifBlank { "LISTA DE REPRODUCCIÓN" }
                setTextColor(Color.WHITE)
                textSize = 18f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2))
            metadata.addView(TextView(this).apply {
                text = if (seasonNumber > 0) "TEMPORADA $seasonNumber" else "PELÍCULAS Y CAPÍTULOS"
                setTextColor(0xffffd329.toInt())
                textSize = 13f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
            playlistHeader.addView(metadata, LinearLayout.LayoutParams(0, -2, 1f))
            playlist.addView(playlistHeader, LinearLayout.LayoutParams(-1, dp(82)))

            // Usar el mismo cargador que las pantallas de Segovia TV.
            // Además de URLs HTTP, resuelve driveasset:// mediante la caché
            // autenticada de Google Drive; HttpURLConnection no entiende ese esquema.
            val bannerUrl = sequenceOf(
                intent.getStringExtra("segovia_banner_url"),
                intent.getStringExtra("banner_url"),
                intent.getStringExtra("bannerUrl")
            ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.firstOrNull().orEmpty()
            ImageLoader.load(this, bannerUrl, playlistBanner)

            playlist.addView(View(this).apply { setBackgroundColor(0x55777777) },
                LinearLayout.LayoutParams(-1, dp(1)))
            val listScroll = ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
            }
            val listItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val episodeRows = mutableListOf<TextView>()
            fun refreshEpisodeRows() {
                episodeRows.forEachIndexed { index, row ->
                    val active = index == currentPlaylistIndex
                    val number = String.format(java.util.Locale.ROOT, "%02d", index + 1)
                    val title = playlistTitles[index]
                    val prefix = if (active) "▶  " else "   "
                    val text = android.text.SpannableString(prefix + number + "   " + title)
                    val numberStart = prefix.length
                    val titleStart = numberStart + number.length + 3
                    text.setSpan(
                        android.text.style.RelativeSizeSpan(0.83f),
                        numberStart,
                        numberStart + number.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    text.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                        numberStart,
                        numberStart + number.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    text.setSpan(
                        android.text.style.ForegroundColorSpan(0xffffd700.toInt()),
                        numberStart,
                        numberStart + number.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    row.text = text
                    row.setTextColor(if (active) 0xffffd700.toInt() else 0xffeeeeee.toInt())
                    // El capítulo activo queda dorado; el rectángulo solo aparece
                    // cuando el mando realmente enfoca esta fila, como en STV-VLC.
                    if (!row.hasFocus()) row.background = null
                }
            }
            if (playlistTitles.isEmpty()) {
                listItems.addView(TextView(this).apply {
                    text = "No hay capítulos cargados en esta reproducción"
                    setTextColor(0xffcccccc.toInt())
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(18), dp(12), dp(18))
                }, LinearLayout.LayoutParams(-1, dp(76)))
            }
            playlistTitles.forEachIndexed { index, title ->
                val item = TextView(this).apply {
                    text = title
                    setTextColor(0xffeeeeee.toInt())
                    textSize = 18f
                    typeface = android.graphics.Typeface.create(
                        "sans-serif",
                        android.graphics.Typeface.NORMAL
                    )
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(9), dp(10), dp(9))
                    minHeight = dp(56)
                    isFocusable = index < playlistUrls.size
                    isFocusableInTouchMode = false
                    isClickable = index < playlistUrls.size
                    background = null
                    setOnFocusChangeListener { focusedView, focused ->
                        focusedView.background = if (focused) GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(4).toFloat()
                            setColor(0x22ffd700)
                            setStroke(dp(2), 0xffffd700.toInt())
                        } else null
                        setTextColor(
                            if (focused || index == currentPlaylistIndex) 0xffffd700.toInt()
                            else 0xffeeeeee.toInt()
                        )
                    }
                    if (index < playlistUrls.size) setOnClickListener {
                        currentPlaylistIndex = index
                        castSourceUrl = playlistUrls.getOrNull(index)
                        castSourceTitle = playlistTitles.getOrNull(index) ?: "Reproduciendo"
                        refreshEpisodeRows()
                        previousEpisodeButton?.isEnabled = currentPlaylistIndex > 0
                        nextEpisodeButton?.isEnabled = currentPlaylistIndex + 1 < playlistUrls.size
                        previousEpisodeButton?.alpha = if (previousEpisodeButton?.isEnabled == true) 1f else 0.35f
                        nextEpisodeButton?.alpha = if (nextEpisodeButton?.isEnabled == true) 1f else 0.35f
                        fullScreenContentTitle?.text = playlistTitles.getOrNull(index).orEmpty()
                        runKodi("Cambiar capítulo") {
                            KodiLib.player.goTo(index)
                        }
                        showPlayerOverlay()
                    }
                }
                episodeRows.add(item)
                listItems.addView(item, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(3)
                })
            }
            refreshEpisodeRows()
            listScroll.addView(listItems)
            playlist.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            playlist.addView(TextView(this).apply {
                text = "SEGOVIA TV"
                setTextColor(0xffffd329.toInt())
                textSize = 13f
                letterSpacing = 0.08f
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(-1, dp(30)))

            playlist.visibility = View.GONE
            // Panel a la derecha, entre la cabecera y la zona inferior de controles.
            // Igual que STV-VLC: panel lateral de altura completa, separado
            // 18dp de los bordes y sin reservar una franja inferior de controles.
            root.addView(playlist, FrameLayout.LayoutParams(dp(430), -1, Gravity.END).apply {
                setMargins(0, dp(18), dp(18), dp(18))
            })
            playlistPanel = playlist

            playlistToggle = ImageButton(this).apply {
                setImageResource(R.drawable.ic_player_playqueue)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = android.widget.ImageView.ScaleType.CENTER
                contentDescription = "Mostrar u ocultar capítulos"
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                setPadding(dp(6), dp(6), dp(6), dp(6))
                minimumWidth = 0
                minimumHeight = 0
                background = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
                // El foco resalta únicamente el dibujo; no dibuja un círculo alrededor del botón.
                setOnFocusChangeListener { _, focused ->
                    imageTintList = ColorStateList.valueOf(if (focused) 0xffffd329.toInt() else Color.WHITE)
                }
                setOnClickListener {
                    val opening = playlist.visibility != View.VISIBLE
                    playlist.visibility = if (opening) View.VISIBLE else View.GONE
                    if (opening) {
                        // Como en STV-VLC, al abrir la lista se ocultan la cabecera
                        // y los controles para que el panel quede limpio.
                        hidePlayerOverlay()
                    } else {
                        showPlayerOverlay()
                    }
                }
            }
            // VLC: wrap_content + padding 6dp, margen superior 8dp y final 16dp.
            root.addView(playlistToggle, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { setMargins(0, dp(8), dp(160), 0) })
        }

        val bottomHud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xee080808.toInt(), 0x99080808.toInt(), Color.TRANSPARENT)
            )
        }
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fullPos = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
        }
        fullDur = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
        }
        fullSeek = SeekBar(this).apply {
            max = 1000
            isFocusable = true
            isFocusableInTouchMode = false
            minimumHeight = dp(1)
            // Sin foco, la barra y el control se muestran en blanco como los demás botones.
            // Al recibir el foco del mando, cambian a amarillo Segovia.
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x66777777)
            setOnFocusChangeListener { _, focused ->
                val color = if (focused) 0xffffd329.toInt() else Color.WHITE
                progressTintList = ColorStateList.valueOf(color)
                thumbTintList = ColorStateList.valueOf(color)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(bar: SeekBar) { userSeeking = true }
                override fun onStopTrackingTouch(bar: SeekBar) { commitFullScreenSeek(bar) }
            })
            setOnKeyListener { _, key, event ->
                val seekKey = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
                if (seekKey && event.action == KeyEvent.ACTION_DOWN) {
                    userSeeking = true
                    false
                } else if (seekKey && event.action == KeyEvent.ACTION_UP) {
                    commitFullScreenSeek(this)
                    true
                } else false
            }
        }
        timeRow.addView(fullPos)
        timeRow.addView(fullSeek, LinearLayout.LayoutParams(0, dp(24), 1f).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        })
        timeRow.addView(fullDur)
        bottomHud.addView(timeRow, LinearLayout.LayoutParams(-1, dp(24)))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        fun addVlcButton(
            icon: Int,
            sizeDp: Int,
            description: String,
            action: () -> Unit
        ): ImageButton {
            return ImageButton(this).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = android.widget.ImageView.ScaleType.CENTER
                contentDescription = description
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                minimumWidth = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                background = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
                // El foco cambia el color del icono, sin círculo ni fondo amarillo.
                setOnFocusChangeListener { _, focused ->
                    imageTintList = ColorStateList.valueOf(if (focused) 0xffffd329.toInt() else Color.WHITE)
                }
                setOnClickListener {
                    action()
                    showPlayerOverlay()
                }
                controls.addView(this, LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)))
            }
        }
        // Distribución tomada del player_hud.xml original de Stv-vlc:
        // pistas/audio al extremo izquierdo; transporte agrupado en el centro;
        // zoom (player_resize) al extremo derecho.
        addVlcButton(R.drawable.ic_player_audiotrack, 32, "Idioma y subtítulos") {
            audioSubtitleDialog()
        }
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        // Capítulo anterior queda a la izquierda del grupo de salto de 10 segundos.
        previousEpisodeButton = if (isSeries) {
            addVlcButton(R.drawable.ic_player_previous, 32, "Capítulo anterior") {
                if (currentPlaylistIndex > 0) {
                    val previousIndex = currentPlaylistIndex - 1
                    currentPlaylistIndex = previousIndex
                    castSourceUrl = playlistUrls.getOrNull(previousIndex)
                    castSourceTitle = playlistTitles.getOrNull(previousIndex) ?: "Reproduciendo"
                    fullScreenContentTitle?.text = playlistTitles.getOrNull(previousIndex).orEmpty()
                    runKodi("Capítulo anterior") {
                        KodiLib.player.goTo(previousIndex)
                    }
                    updatePlaylistHighlight(playlistPanel, currentPlaylistIndex, playlistTitles)
                    previousEpisodeButton?.isEnabled = currentPlaylistIndex > 0
                    nextEpisodeButton?.isEnabled = currentPlaylistIndex + 1 < playlistUrls.size
                    previousEpisodeButton?.alpha = if (previousEpisodeButton?.isEnabled == true) 1f else 0.35f
                    nextEpisodeButton?.alpha = if (nextEpisodeButton?.isEnabled == true) 1f else 0.35f
                }
            }.also { it.isEnabled = currentPlaylistIndex > 0 }
        } else null

        val rewindButton = addVlcButton(R.drawable.ic_player_rewind_10, 32, "Retroceder diez segundos") {
            runKodi("Retroceder") { KodiLib.player.seekBy(-10) }
        }
        (rewindButton.layoutParams as LinearLayout.LayoutParams).also {
            it.marginEnd = dp(8)
            rewindButton.layoutParams = it
        }

        pauseControl = addVlcButton(R.drawable.ic_pause_player, 48, "Pausar o reproducir") {
            runKodi("Pausa") { KodiLib.player.togglePause() }
        }

        val forwardButton = addVlcButton(R.drawable.ic_player_forward_10, 32, "Adelantar diez segundos") {
            runKodi("Adelantar") { KodiLib.player.seekBy(10) }
        }
        (forwardButton.layoutParams as LinearLayout.LayoutParams).also {
            it.marginStart = dp(8)
            forwardButton.layoutParams = it
        }

        // Siguiente capítulo queda a la derecha del grupo de salto de 10 segundos.
        nextEpisodeButton = if (isSeries) {
            addVlcButton(R.drawable.ic_player_next, 32, "Siguiente capítulo") {
                val nextIndex = currentPlaylistIndex + 1
                if (nextIndex < playlistUrls.size) {
                    currentPlaylistIndex = nextIndex
                    castSourceUrl = playlistUrls.getOrNull(nextIndex)
                    castSourceTitle = playlistTitles.getOrNull(nextIndex) ?: "Reproduciendo"
                    fullScreenContentTitle?.text = playlistTitles.getOrNull(nextIndex).orEmpty()
                    runKodi("Siguiente capítulo") {
                        KodiLib.player.goTo(nextIndex)
                    }
                    updatePlaylistHighlight(playlistPanel, currentPlaylistIndex, playlistTitles)
                    previousEpisodeButton?.isEnabled = currentPlaylistIndex > 0
                    nextEpisodeButton?.isEnabled = currentPlaylistIndex + 1 < playlistUrls.size
                    previousEpisodeButton?.alpha = if (previousEpisodeButton?.isEnabled == true) 1f else 0.35f
                    nextEpisodeButton?.alpha = if (nextEpisodeButton?.isEnabled == true) 1f else 0.35f
                }
            }
        } else null

        previousEpisodeButton?.isEnabled = currentPlaylistIndex > 0
        nextEpisodeButton?.isEnabled = isSeries && currentPlaylistIndex + 1 < playlistUrls.size
        previousEpisodeButton?.alpha = if (previousEpisodeButton?.isEnabled == true) 1f else 0.35f
        nextEpisodeButton?.alpha = if (nextEpisodeButton?.isEnabled == true) 1f else 0.35f
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        addVlcButton(R.drawable.ic_player_ratio, 32, "Zoom de imagen") {
            zoomLevel = if (zoomLevel == 4) 1 else zoomLevel + 1
            runKodi("Zoom") { KodiLib.player.zoom(zoomLevel) }
        }
        bottomHud.addView(controls, LinearLayout.LayoutParams(-1, dp(52)))
        root.addView(bottomHud, FrameLayout.LayoutParams(-1, dp(94), Gravity.BOTTOM))

        setContentView(root)
        fullScreenRoot = root
        fullScreenHeader = header
        fullScreenControls = bottomHud
        fullScreenPlaylistToggle = playlistToggle
        fullScreenPlaylistPanel = playlistPanel

        refreshFullScreen()
        pauseControl.requestFocus()
        showPlayerOverlay()
    }

    private fun updatePlaylistHighlight(
        panel: LinearLayout?,
        currentIndex: Int,
        titles: List<String>
    ) {
        panel ?: return
        (panel.getChildAt(2) as? ScrollView)?.let { scroll ->
            (scroll.getChildAt(0) as? LinearLayout)?.let { list ->
                for (i in 0 until list.childCount) {
                    val row = list.getChildAt(i) as? TextView ?: continue
                    val selected = i == currentIndex
                    val prefix = if (selected) "▶  " else "   "
                    val number = String.format(java.util.Locale.ROOT, "%02d", i + 1)
                    val label = android.text.SpannableString(prefix + number + "   " + titles[i])
                    label.setSpan(
                        android.text.style.RelativeSizeSpan(0.83f),
                        prefix.length,
                        prefix.length + number.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    label.setSpan(
                        android.text.style.ForegroundColorSpan(0xffffd700.toInt()),
                        prefix.length,
                        prefix.length + number.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    row.text = label
                    row.setTextColor(if (selected || row.hasFocus()) 0xffffd700.toInt() else 0xffeeeeee.toInt())
                }
            }
        }
    }

    private fun showPlayerOverlay() {
        if (!fullScreenPlayer) return
        listOf(fullScreenHeader, fullScreenControls, fullScreenPlaylistToggle, fullScreenClock?.parent as? View).forEach { view ->
            view?.visibility = View.VISIBLE
            view?.animate()?.cancel()
            view?.animate()?.alpha(1f)?.setDuration(160)?.start()
        }
        overlayHandler.removeCallbacks(hidePlayerOverlayRunnable)
        overlayHandler.postDelayed(hidePlayerOverlayRunnable, 5000L)
    }

    private fun hidePlayerOverlay() {
        if (!fullScreenPlayer) return
        listOf(fullScreenHeader, fullScreenControls, fullScreenClock?.parent as? View).forEach { view ->
            view?.animate()?.cancel()
            view?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction {
                view.visibility = View.GONE
            }?.start()
        }
        // El botón de playlist permanece disponible para cerrar el panel,
        // igual que el botón de cierre de la lista en STV-VLC.
        if (fullScreenPlaylistPanel?.visibility != View.VISIBLE) {
            fullScreenPlaylistToggle?.visibility = View.GONE
        }
    }


    private fun initializeCast() {
        try {
            val context = CastContext.getSharedInstance(this)
            castContext = context
            val listener = object : SessionManagerListener<CastSession> {
                override fun onSessionStarting(session: CastSession) = Unit
                override fun onSessionStarted(session: CastSession, sessionId: String) { castCurrentMedia(session) }
                override fun onSessionStartFailed(session: CastSession, error: Int) {
                    runOnUiThread { Toast.makeText(this@VideoPlayerActivity, "No se pudo conectar con Chromecast ($error)", Toast.LENGTH_LONG).show() }
                }
                override fun onSessionEnding(session: CastSession) = Unit
                override fun onSessionEnded(session: CastSession, error: Int) = Unit
                override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
                override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) { castCurrentMedia(session) }
                override fun onSessionResumeFailed(session: CastSession, error: Int) {
                    runOnUiThread { Toast.makeText(this@VideoPlayerActivity, "No se pudo reanudar Chromecast ($error)", Toast.LENGTH_LONG).show() }
                }
                override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
            }
            castSessionListener = listener
            context.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
        } catch (t: Throwable) {
            recordError("Google Cast no está disponible en este dispositivo: ${t.message}")
        }
    }

    private fun isPhoneDevice(): Boolean {
        val pm = packageManager
        val hasPhoneHardware =
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY) &&
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)

        val hasLeanback =
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)

        val configMode = resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_TYPE_MASK
        val uiModeManager =
            getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
        val isTelevision =
            hasLeanback ||
            configMode == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            uiModeManager?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

        // El botón sólo existe en teléfonos con pantalla táctil y telefonía.
        // Los dispositivos Android TV/Google TV quedan excluidos aunque anuncien telefonía.
        return hasPhoneHardware && !isTelevision
    }

    private fun castCurrentMedia(session: CastSession? = castContext?.sessionManager?.currentCastSession) {
        val url = castSourceUrl?.trim().orEmpty()
        if (url.isBlank()) {
            Toast.makeText(this, "No se encontró el enlace del video para enviarlo a la TV", Toast.LENGTH_LONG).show()
            return
        }
        val sourceUri = runCatching { Uri.parse(url) }.getOrNull()
        if (sourceUri == null) {
            Toast.makeText(this, "No se pudo identificar el archivo que está reproduciendo Kodi", Toast.LENGTH_LONG).show()
            return
        }
        val remote = (session ?: castContext?.sessionManager?.currentCastSession)?.remoteMediaClient
        if (remote == null) {
            Toast.makeText(this, "Seleccioná primero tu TV o Chromecast", Toast.LENGTH_SHORT).show()
            return
        }

        // Drive y otros gestores pueden entregar content:// en vez de una URL pública.
        // En ese caso el servidor publica la URI por HTTP y atiende cada Range
        // directamente desde el proveedor, sin copiar la película completa a cache.
        scope.launch {
            try {
                val castUrl = if (sourceUri.scheme in listOf("http", "https")) {
                    url
                } else {
                    val server = localCastServer ?: LocalCastHttpServer(this@VideoPlayerActivity)
                        .also { localCastServer = it }
                    withContext(Dispatchers.IO) { server.start(sourceUri) }
                }
                val path = sourceUri.lastPathSegment.orEmpty().lowercase()
                val providerMime = if (sourceUri.scheme == "content") contentResolver.getType(sourceUri) else null
                val mime = providerMime ?: when {
                    path.endsWith(".m3u8") -> "application/x-mpegURL"
                    path.endsWith(".mpd") -> "application/dash+xml"
                    path.endsWith(".webm") -> "video/webm"
                    path.endsWith(".mkv") -> "video/x-matroska"
                    path.endsWith(".mov") -> "video/quicktime"
                    path.endsWith(".avi") -> "video/x-msvideo"
                    path.endsWith(".mp3") -> "audio/mpeg"
                    path.endsWith(".m4a") -> "audio/mp4"
                    else -> "video/mp4"
                }
                val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                    putString(MediaMetadata.KEY_TITLE, castSourceTitle)
                }
                val mediaInfo = MediaInfo.Builder(castUrl)
                    .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                    .setContentType(mime)
                    .setMetadata(metadata)
                    .build()
                remote.load(MediaLoadRequestData.Builder().setMediaInfo(mediaInfo).build())
                Toast.makeText(this@VideoPlayerActivity, "Enviando a la TV: $castSourceTitle", Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                recordError("No se pudo preparar/enviar el video por Google Cast: ${t.stackTraceToString()}")
                Toast.makeText(this@VideoPlayerActivity, "No se pudo preparar el video para Chromecast", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun modernButton(label: String, description: String, action: () -> Unit) = TextView(this).apply {
        text = label
        contentDescription = description
        gravity = Gravity.CENTER
        textSize = when (label) {
            "↶ 10", "10 ↷" -> 18f
            "Ⅱ" -> 25f
            else -> 23f
        }
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setTextColor(0xffeeeeee.toInt())
        isFocusable = true
        isFocusableInTouchMode = false
        setPadding(dp(9), dp(5), dp(9), dp(5))
        fun paint(focused: Boolean) {
            background = if (focused) GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(4).toFloat()
                setColor(0x22ffd329)
                setStroke(dp(1), 0xffffd329.toInt())
            } else null
            setTextColor(if (focused) 0xffffd329.toInt() else 0xffeeeeee.toInt())
            alpha = if (focused) 1f else 0.88f
            elevation = 0f
        }
        paint(false)
        setOnFocusChangeListener { _, focused -> paint(focused) }
        setOnClickListener { action() }
    }

    private fun commitFullScreenSeek(bar: SeekBar) {
        val duration = runCatching { KodiLib.player.currentState.durationMs }.getOrDefault(0L)
        userSeeking = false
        if (duration <= 0L) return
        val target = (duration * bar.progress / 1000L).coerceIn(0L, duration)
        pendingSeekTargetMs = target
        pendingSeekStartedAtMs = SystemClock.elapsedRealtime()
        pendingSeekConfirmedAtMs = 0L
        fullPos.text = formatTime(target)
        runKodi("Buscar posición") { KodiLib.player.seekTo(target) }
    }

    private fun refreshFullScreen() {
        if (!fullScreenPlayer || !::fullSeek.isInitialized) return
        val st = KodiLib.player.currentState
        val d = st.durationMs.coerceAtLeast(0)
        val p = st.currentPositionMs().coerceAtLeast(0)
        val shown = stableDisplayedPosition(p, st.isPaused)
        fullPos.text = formatTime(shown)
        fullDur.text = formatTime(d)
        if (!userSeeking && d > 0) fullSeek.progress = (shown.coerceIn(0L, d) * 1000L / d).toInt()
        pauseControl.setImageResource(if (st.isPaused) R.drawable.ic_play_player else R.drawable.ic_pause_player)
    }

    private fun audioSubtitleDialog() {
        val st = KodiLib.player.currentState
        val items = mutableListOf<Pair<String, () -> Unit>>()
        st.audioStreams.forEach { a -> items.add(("Audio: " + (a.name.ifBlank { a.language.ifBlank { "Pista " + a.index } })) to { runKodi("Audio") { KodiLib.player.selectAudioStream(a.index) } }) }
        items.add((if (st.subtitlesEnabled) "Desactivar subtítulos" else "Activar subtítulos") to { runKodi("Subtítulos") { KodiLib.player.setSubtitlesEnabled(!st.subtitlesEnabled) } })
        st.subtitles.forEach { a -> items.add(("Subtítulo: " + (a.name.ifBlank { a.language.ifBlank { "Pista " + a.index } })) to { runKodi("Subtítulo") { KodiLib.player.selectSubtitle(a.index, true) } }) }
        if (items.isEmpty()) { Toast.makeText(this, "No hay pistas informadas todavía", Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle("Idioma y subtítulos")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Cerrar", null).show()
    }

    private fun seekToBarPosition(bar: SeekBar) {
        val duration = runCatching { KodiLib.player.currentState.durationMs }.getOrDefault(0L)
        if (duration > 0L) {
            val target = (duration * bar.progress / 1000).coerceIn(0L, duration)
            pendingSeekTargetMs = target
            pendingSeekStartedAtMs = SystemClock.elapsedRealtime()
            pendingSeekConfirmedAtMs = 0L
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
            val displayedPosition = stableDisplayedPosition(position, playerState.isPaused)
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

    /**
     * Kodi puede emitir durante unos instantes posiciones antiguas después de un seek.
     * Conservamos el punto solicitado y lo hacemos avanzar suavemente hasta que la
     * posición real se mantenga cerca del destino; así la barra no vuelve a cero.
     */
    private fun stableDisplayedPosition(actualPositionMs: Long, isPaused: Boolean): Long {
        val target = pendingSeekTargetMs ?: return actualPositionMs
        val now = SystemClock.elapsedRealtime()
        val elapsed = (now - pendingSeekStartedAtMs).coerceAtLeast(0L)
        val closeToTarget = kotlin.math.abs(actualPositionMs - target) <= 2500L

        if (closeToTarget) {
            if (pendingSeekConfirmedAtMs == 0L) {
                pendingSeekConfirmedAtMs = now
            } else if (now - pendingSeekConfirmedAtMs >= 2200L) {
                pendingSeekTargetMs = null
                pendingSeekConfirmedAtMs = 0L
                return actualPositionMs
            }
        } else {
            // Una lectura antigua o un salto transitorio invalida la confirmación.
            pendingSeekConfirmedAtMs = 0L
        }

        // Evita quedar anclado para siempre si el motor no confirma el salto.
        if (elapsed >= 15000L) {
            pendingSeekTargetMs = null
            pendingSeekConfirmedAtMs = 0L
            return actualPositionMs
        }

        return if (isPaused) target else target + elapsed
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

    /**
     * Reconstruye en Kodi la playlist real que antes se cargaba con
     * PlaybackService.append(mediaList, startIndex) en VLC.
     * La lista visible y la cola interna de Kodi mantienen el mismo orden.
     */
    private fun openIncomingPlaylistIfPresent(): Boolean {
        val urls = intent.getStringArrayListExtra("segovia_direct_urls")
            ?: intent.getStringArrayListExtra("segovia_urls")
            ?: return false
        if (urls.isEmpty()) return false
        if (urls.any { it.isBlank() }) {
            recordError("La playlist de Segovia TV contiene una URL vacía.")
            return true
        }

        val startIndex = intent.getIntExtra("segovia_direct_start_index", 0)
            .coerceIn(0, urls.lastIndex)
        val safeUrls = urls.map { it.trim() }
        castSourceUrl = safeUrls[startIndex]
        castSourceTitle = intent.getStringArrayListExtra("segovia_direct_titles")?.getOrNull(startIndex)
            ?: intent.getStringExtra("title") ?: "Reproduciendo"
        setStatus("Cargando " + safeUrls.size + " capítulos en la playlist de Kodi…")

        progressUrls = safeUrls
        progressTitles = intent.getStringArrayListExtra("segovia_direct_titles")?.map { it.trim() }.orEmpty()
        progressPosters = intent.getStringArrayListExtra("segovia_direct_posters")?.map { it.trim() }.orEmpty()
        progressSeasons = intent.getIntegerArrayListExtra("segovia_episode_seasons")?.toList().orEmpty()
        progressEpisodes = intent.getIntegerArrayListExtra("segovia_episode_numbers")?.toList().orEmpty()
        progressSeriesTitle = intent.getStringExtra("segovia_series_title")
            ?: intent.getStringExtra("series_title").orEmpty()
        progressBannerUrl = intent.getStringExtra("segovia_banner_url").orEmpty()
        progressIsSeries = intent.getStringExtra("content_type").equals("series", ignoreCase = true)
        currentPlaylistIndex = startIndex

        val targets: List<MediaTarget> = safeUrls.map { MediaTarget.File(it) }
        KodiLib.playlist.clear(KodiPlaylist.VIDEO).then(
            onError = { recordError("No se pudo limpiar la playlist de Kodi: " + it.stackTraceToString()) }
        ) {
            KodiLib.playlist.add(KodiPlaylist.VIDEO, targets).then(
                onError = { recordError("No se pudieron cargar los capítulos en Kodi: " + it.stackTraceToString()) }
            ) {
                KodiLib.player.open(
                    MediaItem.fromTarget(MediaTarget.Playlist(KodiPlaylist.VIDEO, startIndex))
                ).then(
                    onError = { recordError("Kodi no pudo iniciar el capítulo seleccionado: " + it.stackTraceToString()) }
                ) {
                    runOnUiThread {
                        val title = intent.getStringArrayListExtra("segovia_direct_titles")
                            ?.getOrNull(startIndex).orEmpty()
                        setStatus("Reproduciendo: " + title)
                        showFullScreen()
                        val rawPosition = intent.extras?.get("position")
                            ?: intent.extras?.get("segovia_start_position_ms")
                        val startMs = when (rawPosition) {
                            is Long -> rawPosition
                            is Int -> rawPosition.toLong()
                            is String -> rawPosition.toLongOrNull() ?: 0L
                            else -> 0L
                        }
                        if (startMs > 0L) {
                            scope.launch {
                                delay(1200)
                                runCatching { KodiLib.player.seekTo(startMs) }
                            }
                        }
                    }
                }
            }
        }
        return true
    }

    /**
     * Acepta el contrato de reproducción que Segovia TV enviaba al VLC original.
     * La URL llega como data y los metadatos/lista llegan como extras del Intent.
     */
    private fun openIncomingIntentIfPresent() {
        // Si Segovia TV envió capítulos, primero creamos la playlist real de Kodi.
        // No abrir intent.data como archivo suelto: eso dejaba la cola vacía.
        if (openIncomingPlaylistIfPresent()) return
        val incomingUri = intent.data
            ?: intent.getStringExtra("url")?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: intent.getStringExtra("video_url")?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: intent.getStringExtra("stream_url")?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: return
        if (incomingUri.scheme !in listOf("http", "https", "file", "content")) {
            recordError("Enlace recibido con esquema no admitido: ${incomingUri.scheme}")
            return
        }
        val title = intent.getStringExtra("title")
            ?: intent.getStringExtra(Intent.EXTRA_TITLE)
            ?: intent.getStringExtra("content_title")
            ?: intent.getStringExtra("item_title")
            ?: incomingUri.lastPathSegment
            ?: "Reproduciendo"
        castSourceUrl = incomingUri.toString()
        castSourceTitle = title
        progressUrls = listOf(incomingUri.toString())
        progressTitles = listOf(title)
        progressMovieTitle = title
        progressMoviePoster = intent.getStringExtra("segovia_movie_poster").orEmpty()
        progressBannerUrl = intent.getStringExtra("segovia_banner_url").orEmpty()
        progressSynopsis = intent.getStringExtra("segovia_movie_synopsis").orEmpty()
        progressIsSeries = false
        currentPlaylistIndex = 0
        setStatus("Abriendo contenido recibido de Segovia TV: $title")
        try {
            // Mantener el orden de la versión que reproducía correctamente:
            // Kodi abre el archivo primero y recién después se muestra el video.
            KodiLib.player.open(MediaItem.fromUri(incomingUri)).then(
                onError = { recordError("No se pudo abrir el contenido recibido: ${it.stackTraceToString()}") }
            ) {
                runOnUiThread {
                    setStatus("Reproduciendo: $title")
                    showFullScreen()
                    val rawPosition = intent.extras?.get("position")
                        ?: intent.extras?.get("segovia_start_position_ms")
                    val startMs = when (rawPosition) {
                        is Long -> rawPosition
                        is Int -> rawPosition.toLong()
                        is String -> rawPosition.toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    if (startMs > 0L) {
                        scope.launch {
                            delay(1200)
                            runCatching { KodiLib.player.seekTo(startMs) }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            recordError("Excepción al abrir el contenido recibido: ${t.stackTraceToString()}")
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
        castSourceUrl = uri.toString()
        castSourceTitle = uri.lastPathSegment ?: "Reproduciendo"
        try {
            setStatus("Enviando enlace al motor Kodi…")
            KodiLib.player.open(MediaItem.fromUri(uri)).then(
                onError = { recordError("Fallo al abrir URL: ${it.stackTraceToString()}") }
            ) { setStatus("Solicitud de reproducción enviada."); runOnUiThread { showFullScreen() } }
        } catch (t: Throwable) {
            recordError("Excepción al iniciar reproducción: ${t.stackTraceToString()}")
        }
    }

    private fun saveCurrentPlaybackProgress(force: Boolean = false) {
        if (!engineStarted || progressUrls.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressWriteAt < 1700L) return

        val state = runCatching { KodiLib.player.currentState }.getOrNull() ?: return
        val durationMs = state.durationMs.coerceAtLeast(0L)
        val positionMs = state.currentPositionMs().coerceAtLeast(0L)
        if (durationMs <= 0L) return

        val playerItemTitle = state.item?.title?.ifBlank { state.item?.label.orEmpty() }.orEmpty()
        if (progressUrls.size > 1) {
            // Kodi informa el índice real de la playlist; es más fiable que comparar
            // nombres de archivo cuando el contenedor MKV tiene un título distinto.
            val kodiIndex = state.playlistPosition
            if (kodiIndex in progressUrls.indices) {
                currentPlaylistIndex = kodiIndex
            } else if (playerItemTitle.isNotBlank()) {
                val matched = progressTitles.indexOfFirst { title ->
                    title.isNotBlank() && (
                        title.equals(playerItemTitle, ignoreCase = true) ||
                        playerItemTitle.contains(title, ignoreCase = true) ||
                        title.contains(playerItemTitle, ignoreCase = true)
                    )
                }
                if (matched >= 0) currentPlaylistIndex = matched
            }
        }

        val index = currentPlaylistIndex.coerceIn(0, progressUrls.lastIndex)
        val streamUrl = progressUrls.getOrNull(index).orEmpty()
        if (streamUrl.isBlank()) return
        val title = progressTitles.getOrNull(index).orEmpty()
            .ifBlank { progressMovieTitle.ifBlank { castSourceTitle } }
        val coordinates = parseEpisodeCoordinates(title)
        val season = progressSeasons.getOrNull(index) ?: coordinates.first
        val episode = progressEpisodes.getOrNull(index) ?: coordinates.second
        val isSeries = progressIsSeries || progressSeriesTitle.isNotBlank()
        val mediaTitle = if (isSeries) progressSeriesTitle else title
        if (mediaTitle.isBlank()) return

        val prefs = getSharedPreferences("seguir_viendo", MODE_PRIVATE)
        val oldArray = runCatching { JSONArray(prefs.getString("items", "[]") ?: "[]") }
            .getOrElse { JSONArray() }
        val updated = JSONArray()
        val normalizedUrl = normalizeProgressUrlForStore(streamUrl)
        val poster = if (isSeries) progressPosters.getOrNull(index).orEmpty() else progressMoviePoster
        val subtitle = if (isSeries) {
            buildString {
                if (season > 0) append("Temporada ").append(season)
                if (episode > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("Capítulo ").append(episode)
                }
            }
        } else ""

        val record = JSONObject().apply {
            put("tipo", if (isSeries) "serie" else "pelicula")
            put("titulo", mediaTitle)
            put("subtitulo", subtitle)
            put("posterUrl", poster)
            put("bannerUrl", progressBannerUrl)
            put("sinopsis", progressSynopsis)
            put("streamUrl", streamUrl)
            put("temporada", if (isSeries) season else 0)
            put("capitulo", if (isSeries) episode else 0)
            put("progreso", positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }

        var inserted = false
        for (i in 0 until oldArray.length()) {
            val old = oldArray.optJSONObject(i) ?: continue
            val oldUrl = normalizeProgressUrlForStore(old.optString("streamUrl"))
            val sameIdentity = if (isSeries) {
                old.optString("tipo") == "serie" &&
                    (oldUrl == normalizedUrl ||
                        (old.optString("titulo").equals(mediaTitle, true) &&
                            old.optInt("temporada") == season &&
                            old.optInt("capitulo") == episode))
            } else {
                old.optString("tipo") == "pelicula" && oldUrl == normalizedUrl
            }
            if (sameIdentity) {
                if (!inserted) {
                    updated.put(record)
                    inserted = true
                }
            } else {
                updated.put(old)
            }
        }
        if (!inserted) updated.put(0, record)

        if (prefs.edit().putString("items", updated.toString()).commit()) {
            lastProgressWriteAt = now
            Log.d("SegoviaProgress", "Guardado ${if (isSeries) "S${season}E${episode}" else mediaTitle}: ${positionMs}/${durationMs} ms")
        }
    }

    private fun parseEpisodeCoordinates(title: String): Pair<Int, Int> {
        val seasonEpisode = Regex("(?i)\\bT(?:emporada)?\\s*(\\d+).*?(?:Cap[ií]tulo|E)\\s*(\\d+)").find(title)
        if (seasonEpisode != null) {
            return (seasonEpisode.groupValues[1].toIntOrNull() ?: 0) to
                (seasonEpisode.groupValues[2].toIntOrNull() ?: 0)
        }
        val compact = Regex("(?i)S(\\d{1,2})E(\\d{1,3})").find(title)
        return if (compact != null) {
            (compact.groupValues[1].toIntOrNull() ?: 0) to
                (compact.groupValues[2].toIntOrNull() ?: 0)
        } else 0 to 0
    }

    private fun normalizeProgressUrlForStore(raw: String): String = raw.trim().trimEnd('/')

    override fun onPause() {
        saveCurrentPlaybackProgress(force = true)
        super.onPause()
    }

    override fun onStop() {
        saveCurrentPlaybackProgress(force = true)
        super.onStop()
    }

    private fun runKodi(label: String, operation: () -> app.gyrolet.kodilib.KodiCall<*>) {
        try {
            operation().then(onError = { recordError("$label: ${it.stackTraceToString()}") }) {
                setStatus("$label: comando enviado al motor.")
            }
        } catch (t: Throwable) {
            recordError("$label: ${t.stackTraceToString()}")
        }
    }

    private fun setStatus(message: String) {
        if (::status.isInitialized) status.text = message
    }

    private fun recordError(message: String) {
        lastError = "${java.time.LocalDateTime.now()}\n$message\n\n$lastError".take(12000)
        runOnUiThread {
            if (::errorLog.isInitialized) errorLog.text = lastError
            setStatus("Se registró un error. Podés copiarlo.")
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

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (fullScreenPlayer) showPlayerOverlay()
    }

    override fun onDestroy() {
        saveCurrentPlaybackProgress(force = true)
        castSessionListener?.let { listener ->
            runCatching { castContext?.sessionManager?.removeSessionManagerListener(listener, CastSession::class.java) }
        }
        overlayHandler.removeCallbacks(hidePlayerOverlayRunnable)
        localCastServer?.stop()
        localCastServer = null
        scope.cancel()
        if (engineStarted && isFinishing) runCatching { KodiLib.destroy() }
        super.onDestroy()
    }
}
