package com.segovia.kodiplayer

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
import app.gyrolet.kodilib.ui.KodiVideoView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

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
    private var fullScreenPlayer = false
    private lateinit var fullSeek: SeekBar
    private lateinit var fullPos: TextView
    private lateinit var fullDur: TextView
    private lateinit var pauseControl: ImageButton
    private var zoomLevel = 1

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
                    if (fullScreenPlayer) refreshFullScreen()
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


    private fun showFullScreen() {
        fullScreenPlayer = true
        window.decorView.systemUiVisibility = 5894 or 1024 or 512 or 4096
        (video.parent as? ViewGroup)?.removeView(video)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(18))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xee080808.toInt(), 0x99080808.toInt(), Color.TRANSPARENT))
        }
        // El encabezado SEGOVIA TV se muestra una sola vez, arriba del reproductor.\n        panel.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        val times = LinearLayout(this).apply { orientation = 0; gravity = Gravity.CENTER_VERTICAL }
        fullPos = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        fullDur = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        fullSeek = SeekBar(this).apply {
            max = 1000
            isFocusable = true
            isFocusableInTouchMode = false
            minimumHeight = dp(24)
            progressTintList = ColorStateList.valueOf(0xffffd329.toInt())
            thumbTintList = ColorStateList.valueOf(0xffffd329.toInt())
            progressBackgroundTintList = ColorStateList.valueOf(0x66777777)
            setOnFocusChangeListener { _, focus ->
                val c = if (focus) 0xffffd329.toInt() else 0xff888888.toInt()
                progressTintList = ColorStateList.valueOf(c)
                thumbTintList = ColorStateList.valueOf(c)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) = Unit
                override fun onStartTrackingTouch(b: SeekBar) { userSeeking = true }
                override fun onStopTrackingTouch(b: SeekBar) { commitFullScreenSeek(b) }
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
        times.addView(fullPos)
        times.addView(fullSeek, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(12); marginEnd = dp(12) })
        times.addView(fullDur)
        panel.addView(times, LinearLayout.LayoutParams(-1, dp(48)))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun addVlcButton(icon: Int, description: String, action: () -> Unit): ImageButton {
            return ImageButton(this).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                contentDescription = description
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                setPadding(dp(7), dp(7), dp(7), dp(7))
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) }
                setOnFocusChangeListener { view, focused ->
                    imageTintList = ColorStateList.valueOf(if (focused) 0xffffd329.toInt() else Color.WHITE)
                    view.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (focused) 0x33ffd329 else Color.TRANSPARENT)
                        if (focused) setStroke(dp(2), 0xffffd329.toInt())
                    }
                }
                setOnClickListener { action() }
                row.addView(this, LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                })
            }
        }
        addVlcButton(R.drawable.ic_player_ratio, "Zoom de imagen") {
            zoomLevel = if (zoomLevel == 4) 1 else zoomLevel + 1
            runKodi("Zoom") { KodiLib.player.zoom(zoomLevel) }
        }
        addVlcButton(R.drawable.ic_player_rewind_10, "Retroceder diez segundos") {
            runKodi("Retroceder") { KodiLib.player.seekBy(-10) }
        }
        pauseControl = addVlcButton(R.drawable.ic_pause_player, "Pausar o reproducir") {
            runKodi("Pausa") { KodiLib.player.togglePause() }
        }
        addVlcButton(R.drawable.ic_player_forward_10, "Adelantar diez segundos") {
            runKodi("Adelantar") { KodiLib.player.seekBy(10) }
        }
        addVlcButton(R.drawable.ic_player_audiotrack, "Idioma y subtítulos") {
            audioSubtitleDialog()
        }
        panel.addView(row, LinearLayout.LayoutParams(-1, dp(70)))

        // Interfaz Segovia TV trasladada desde el reproductor VLC personalizado.
        // Solo se reutiliza la presentación: Kodi continúa siendo el motor de video.
        val segoviaHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(18), dp(28), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xdd080808.toInt(), 0x66080808, Color.TRANSPARENT)
            )
        }
        val brand = TextView(this).apply {
            text = "SEGOVIA TV"
            setTextColor(0xffffd329.toInt())
            textSize = 22f
            letterSpacing = 0.08f
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD
            )
        }
        segoviaHeader.addView(brand, LinearLayout.LayoutParams(-1, dp(34)))
        val seriesTitle = intent.getStringExtra("segovia_series_title")
            ?: intent.getStringExtra("series_title")
            ?: intent.getStringExtra("EXTRA_SEGOVIA_SERIE_NAME")
            ?: ""
        val movieTitle = intent.getStringExtra("title")
            ?: intent.getStringExtra("content_title")
            ?: KodiLib.player.currentState.item?.title
            ?: "Reproduciendo"
        val seasonNumber = intent.getIntExtra("segovia_season",
            intent.getIntExtra("season", intent.getIntExtra("EXTRA_SEGOVIA_SEASON", 0)))
        val episodeNumber = intent.getIntExtra("segovia_episode",
            intent.getIntExtra("episode", intent.getIntExtra("EXTRA_SEGOVIA_EPISODE", 0)))
        val contentLine = TextView(this).apply {
            text = if (seriesTitle.isNotBlank()) {
                buildString {
                    append(seriesTitle)
                    if (seasonNumber > 0) append("  ·  TEMPORADA ").append(seasonNumber)
                    if (episodeNumber > 0) append("  ·  CAPÍTULO ").append(episodeNumber)
                    if (episodeNumber == 0 && movieTitle.isNotBlank()) append("  ·  ").append(movieTitle)
                }
            } else movieTitle
            setTextColor(0xffeeeeee.toInt())
            textSize = 16f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        segoviaHeader.addView(contentLine, LinearLayout.LayoutParams(-1, dp(30)))
        root.addView(segoviaHeader, FrameLayout.LayoutParams(-1, dp(86), Gravity.TOP))

        // Playlist lateral: los extras son compatibles con los nombres que ya envía Segovia TV.
        val playlistTitles = intent.getStringArrayListExtra("segovia_direct_titles")
            ?: intent.getStringArrayListExtra("segovia_titles")
            ?: arrayListOf()
        val playlistUrls = intent.getStringArrayListExtra("segovia_direct_urls")
            ?: intent.getStringArrayListExtra("segovia_urls")
            ?: arrayListOf()
        if (playlistTitles.isNotEmpty()) {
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
                background = GradientDrawable().apply { cornerRadius = dp(6).toFloat(); setColor(0xff252a34.toInt()) }
            }
            playlistHeader.addView(playlistBanner, LinearLayout.LayoutParams(dp(112), dp(72)).apply {
                marginEnd = dp(12)
            })
            val playlistMetadata = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val playlistHeading = TextView(this).apply {
                text = if (seriesTitle.isNotBlank()) seriesTitle else "LISTA DE REPRODUCCIÓN"
                setTextColor(Color.WHITE)
                textSize = 18f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            playlistMetadata.addView(playlistHeading, LinearLayout.LayoutParams(-1, -2))
            val seasonLabel = TextView(this).apply {
                text = if (seasonNumber > 0) "TEMPORADA $seasonNumber" else "PELÍCULAS Y CAPÍTULOS"
                setTextColor(0xffffd329.toInt())
                textSize = 13f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            playlistMetadata.addView(seasonLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
            playlistHeader.addView(playlistMetadata, LinearLayout.LayoutParams(0, -2, 1f))
            playlist.addView(playlistHeader, LinearLayout.LayoutParams(-1, dp(82)))
            val bannerUrl = intent.getStringExtra("segovia_banner_url")?.trim().orEmpty()
            if (bannerUrl.isNotBlank()) {
                Thread {
                    val bitmap = try {
                        val connection = URL(bannerUrl).openConnection() as HttpURLConnection
                        connection.connectTimeout = 8000
                        connection.readTimeout = 10000
                        connection.instanceFollowRedirects = true
                        connection.inputStream.use { BitmapFactory.decodeStream(it) }.also { connection.disconnect() }
                    } catch (_: Exception) { null }
                    if (bitmap != null) runOnUiThread {
                        if (!isFinishing) playlistBanner.setImageBitmap(bitmap)
                    }
                }.start()
            }
            val divider = View(this).apply { setBackgroundColor(0x55777777) }
            playlist.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
            val listScroll = ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
            }
            val listItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val selectedIndex = intent.getIntExtra("segovia_direct_start_index", 0)
                .coerceIn(0, playlistTitles.lastIndex)
            playlistTitles.forEachIndexed { index, title ->
                val selected = index == selectedIndex
                val item = TextView(this).apply {
                    text = (if (selected) "▶  " else "     ") + title
                    setTextColor(if (selected) 0xffffd329.toInt() else 0xffeeeeee.toInt())
                    textSize = 14f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(7), dp(8), dp(7))
                    isFocusable = index < playlistUrls.size
                    isClickable = index < playlistUrls.size
                    background = if (selected) GradientDrawable().apply {
                        setColor(0x3322aaff)
                        cornerRadius = dp(5).toFloat()
                        setStroke(dp(1), 0x99ffd329.toInt())
                    } else null
                    if (index < playlistUrls.size) {
                        setOnClickListener {
                            val nextUri = runCatching { Uri.parse(playlistUrls[index]) }.getOrNull()
                            if (nextUri != null) {
                                runKodi("Cambiar capítulo") {
                                    KodiLib.player.open(MediaItem.fromUri(nextUri))
                                }
                            }
                        }
                    }
                }
                listItems.addView(item, LinearLayout.LayoutParams(-1, dp(54)).apply {
                    bottomMargin = dp(4)
                })
            }
            listScroll.addView(listItems)
            playlist.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            val footer = TextView(this).apply {
                text = "SEGOVIA TV"
                setTextColor(0xffffd329.toInt())
                textSize = 13f
                letterSpacing = 0.08f
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            playlist.addView(footer, LinearLayout.LayoutParams(-1, dp(30)))
            // El panel comienza cerrado y se despliega desde el icono original de VLC.
            playlist.visibility = View.GONE
            root.addView(playlist, FrameLayout.LayoutParams(dp(330), -1, Gravity.END).apply {
                setMargins(0, dp(96), dp(18), dp(238))
            })
            val playlistToggle = ImageButton(this).apply {
                setImageResource(R.drawable.ic_player_playqueue)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                contentDescription = "Mostrar u ocultar capítulos"
                isFocusable = true
                isClickable = true
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x66080808)
                }
                setOnFocusChangeListener { view, focused ->
                    imageTintList = ColorStateList.valueOf(if (focused) 0xffffd329.toInt() else Color.WHITE)
                    view.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (focused) 0x33ffd329 else 0x66080808)
                        if (focused) setStroke(dp(2), 0xffffd329.toInt())
                    }
                }
                setOnClickListener {
                    playlist.visibility = if (playlist.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            }
            root.addView(playlistToggle, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(18), dp(24), 0)
            })
        }

        root.addView(panel, FrameLayout.LayoutParams(-1, dp(220), Gravity.BOTTOM))
        setContentView(root)
        refreshFullScreen()
        pauseControl.requestFocus()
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
        fullPos.text = formatTime(target)
        runKodi("Buscar posición") { KodiLib.player.seekTo(target) }
    }

    private fun refreshFullScreen() {
        if (!fullScreenPlayer || !::fullSeek.isInitialized) return
        val st = KodiLib.player.currentState
        val d = st.durationMs.coerceAtLeast(0)
        val p = st.currentPositionMs().coerceAtLeast(0)
        val pending = pendingSeekTargetMs
        val waiting = pending != null &&
            kotlin.math.abs(p - pending) > 2500L &&
            SystemClock.elapsedRealtime() - pendingSeekStartedAtMs < 10000L
        if (pending != null && !waiting) pendingSeekTargetMs = null
        val shown = if (waiting) pending!! else p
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
            ) { status.text = "Solicitud de reproducción enviada."; runOnUiThread { showFullScreen() } }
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
