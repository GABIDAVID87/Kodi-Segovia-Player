package com.segovia.tv.series

import com.segovia.tv.grilla.GridScreen

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.segovia.tv.model.Capitulo
import com.segovia.tv.model.SerieDrive
import com.segovia.tv.model.Temporada
import com.segovia.tv.model.SeguirViendoItem
import com.segovia.tv.playback.ExternalPlayerLauncher
import com.segovia.tv.ui.ImageLoader
import com.segovia.tv.ui.NavigationUi
import com.segovia.tv.ui.UiUtils
import com.segovia.tv.series.SegoviaEpisodeParser

class SeriesScreen(
    private val activity: AppCompatActivity,
    private val nav: NavigationUi,
    private val token: () -> String?,
    private val name: (String) -> String,
    private val player: ExternalPlayerLauncher,
    private val getSeguirViendo: () -> List<SeguirViendoItem> = { emptyList() },
    private val onChapterPlayed: (SerieDrive, Temporada, Int, Capitulo) -> Unit = { _, _, _, _ -> }
) {
    private val d get() = activity.resources.displayMetrics.density
    private fun dp(v: Int) = UiUtils.dp(v, d)

    // Conserva la temporada abierta para volver directamente a sus capítulos al salir de VLC.
    private var seasonToRestore: Int? = null
    private var seasonToRestoreSeriesTitle: String? = null

    private fun forgetSeasonRestore(serie: SerieDrive) {
        if (seasonToRestoreSeriesTitle == serie.titulo) {
            seasonToRestore = null
            seasonToRestoreSeriesTitle = null
        }
    }

    // ============================================================
    // BLOQUE — NORMALIZACIÓN DE URL PARA PROGRESO RCTV
    // ============================================================
    private fun normalizeProgressUrl(raw: String): String {
        val s = raw.trim()
        if (s.isBlank()) return ""
        if (s.startsWith("http://") || s.startsWith("https://")) return s
        return "https://segovia-tv-proxy.guadianesgalaxi.workers.dev/video?id=${android.net.Uri.encode(s)}"
    }

    private fun durationToMs(value: String): Long {
        val s = value.trim().lowercase()
        if (s.isBlank()) return 0L

        try {
            val minMatch = Regex("""([0-9]+(?:[.,][0-9]+)?)\s*(min|mins|minuto|minutos)""").find(s)
            if (minMatch != null) {
                val minutes = minMatch.groupValues[1].replace(",", ".").toDouble()
                return (minutes * 60_000L).toLong()
            }

            val parts = s.split(":").map { it.trim().toLongOrNull() ?: 0L }
            return when (parts.size) {
                3 -> parts[0] * 3_600_000L + parts[1] * 60_000L + parts[2] * 1_000L
                2 -> parts[0] * 60_000L + parts[1] * 1_000L
                1 -> parts[0] * 1_000L
                else -> 0L
            }
        } catch (_: Exception) {
            return 0L
        }
    }

    // ============================================================
    // BLOQUE — IDENTIFICACIÓN DEL EPISODIO DESDE EL NOMBRE DEL VIDEO
    // S02E36 -> temporada 2 / episodio 36
    // ============================================================
    private fun episodeInfo(cap: Capitulo): SegoviaEpisodeInfo? {
        val candidates = listOf(
            cap.titulo,
            cap.streamUrl
        )

        for (value in candidates) {
            if (value.isBlank()) continue
            val info = SegoviaEpisodeParser.parse(value)
            if (info != null) return info
        }

        return null
    }

    // Número REAL del episodio.
    // S02E36 siempre significa episodio 36, nunca 71 ni posición 1.
    private fun numeroEpisodioMostrar(
        serie: SerieDrive,
        temporadaNumero: Int,
        capituloLocal: Int,
        cap: Capitulo
    ): Int {
        // Si el propio capítulo trae SxxEyy, ese es siempre el número real.
        episodeInfo(cap)?.episodio?.let { return it }

        // Si el catálogo no conserva SxxEyy en todos los capítulos,
        // usamos el primer capítulo de ESA temporada como referencia.
        // Ejemplo Dragon Ball Z: S02E36 -> los siguientes son 37, 38...
        // No se aplica ningún desplazamiento global entre temporadas.
        val temporada =
            serie.temporadas.firstOrNull { it.numero == temporadaNumero }

        val primerCapitulo =
            temporada?.capitulos?.firstOrNull()

        val primerNumeroReal =
            primerCapitulo?.let { episodeInfo(it)?.episodio }

        if (primerNumeroReal != null) {
            return primerNumeroReal + capituloLocal - 1
        }

        // Series normales que no traen SxxEyy siguen usando 1, 2, 3...
        return capituloLocal
    }

    private fun extractJsonField(block: String, field: String): String {
        val regex = Regex(
            """\"$field\"\s*:\s*\"((?:\\.|[^\"\\])*)\"""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        return regex.find(block)?.groupValues?.get(1)
            ?.replace("\\\"", "\"")
            ?.replace("\\n", "\n")
            ?.trim()
            .orEmpty()
    }

    /**
     * Busca una entrada dentro de un JSON de sinopsis usando directamente
     * el número E del nombre del archivo.
     *
     * Ejemplo:
     *   S02E36 -> busca la clave "36"
     */
    private fun synopsisFromEpisodeNumber(raw: String, episodeNumber: Int): Pair<String, String>? {
        val source = raw.trim()
        if (source.isBlank() || episodeNumber <= 0) return null

        val numericKey = Regex.escape(episodeNumber.toString())

        // Caso 1: JSON nuevo por temporada:
        // { "S02E36": { "titulo": "...", "sinopsis": "..." } }
        // y compatibilidad con JSON antiguo: { "36": { ... } }
        val keys = listOf(
            "S${episodeNumber.toString().padStart(2, '0')}E${episodeNumber.toString().padStart(2, '0')}",
            episodeNumber.toString()
        )

        var entry: String? = null
        for (k in keys) {
            val escaped = Regex.escape(k)
            val entryRegex = Regex(
                """\"$escaped\"\s*:\s*\{(.*?)\}""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            entry = entryRegex.find(source)?.groupValues?.get(1)
            if (entry != null) break
        }

        if (entry != null) {
            val title = extractJsonField(entry, "titulo")
            val synopsis = extractJsonField(entry, "sinopsis")
            if (title.isNotBlank() || synopsis.isNotBlank()) {
                return title to synopsis
            }
        }

        // Caso 2: ya recibimos directamente el objeto de un episodio.
        if (source.startsWith("{") && source.contains("\"sinopsis\"", ignoreCase = true)) {
            val title = extractJsonField(source, "titulo")
            val synopsis = extractJsonField(source, "sinopsis")
            if (title.isNotBlank() || synopsis.isNotBlank()) {
                return title to synopsis
            }
        }

        return null
    }

    private fun episodeData(
        cap: Capitulo,
        fallbackTitle: String,
        fallbackSynopsis: String
    ): Triple<Int?, String, String> {
        val info = episodeInfo(cap)

        if (info != null) {
            val fromJson = synopsisFromEpisodeNumber(cap.sinopsis, info.episodio)

            if (fromJson != null) {
                val title = fromJson.first.ifBlank { fallbackTitle }
                val synopsis = fromJson.second.ifBlank { fallbackSynopsis }
                return Triple(info.episodio, title, synopsis)
            }
        }

        // Mantener compatibilidad con capítulos que ya traen su objeto JSON
        // individual o texto normal en cap.sinopsis.
        var title = fallbackTitle
        var synopsis = fallbackSynopsis

        if (synopsis.trim().startsWith("{") && synopsis.contains("sinopsis")) {
            val tMatch = Regex("\"titulo\"\\s*:\\s*\"([^\"]+)\"").find(synopsis)
            val sMatch = Regex("\"sinopsis\"\\s*:\\s*\"([^\"]+)\"").find(synopsis)
            if (tMatch != null) title = tMatch.groupValues[1]
            if (sMatch != null) synopsis = sMatch.groupValues[1]
        }

        return Triple(info?.episodio, title, synopsis)
    }

    fun showGrid(items: List<SerieDrive>, open: (SerieDrive) -> Unit) {
        GridScreen(activity, nav, token, name, {}, { s -> open(s) }).showSeries(items, "Series")
    }

    fun showDetail(serie: SerieDrive) {
        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor(UiUtils.BG))
            clipChildren = false
            clipToPadding = false
        }

        val banner = ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = .94f
        }
        ImageLoader.load(activity, serie.bannerUrl, banner, token())
        root.addView(banner)

        root.addView(View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.parseColor("#F5080C14"),
                    Color.parseColor("#E8080C14"),
                    Color.parseColor("#85080C14"),
                    Color.TRANSPARENT
                )
            )
        })

        root.addView(View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.parseColor("#12080C14"),
                    Color.parseColor("#DD080C14"),
                    Color.parseColor("#FF080C14")
                )
            )
        })

        val bar = nav.homeBar()
        root.addView(bar, FrameLayout.LayoutParams(-1, dp(66)))

        val scroll = ScrollView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                (activity.resources.displayMetrics.widthPixels * .58f).toInt(),
                -1
            ).apply {
                topMargin = dp(78)
                leftMargin = dp(48)
                bottomMargin = dp(20)
            }
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(18), dp(30), dp(30))
            clipChildren = false
        }

        // Título adaptable para TV: hasta dos líneas y reducción automática.
        content.addView(TextView(activity).apply {
            text = name(serie.titulo).trim()
            textSize = 34f
            setAutoSizeTextTypeUniformWithConfiguration(
                18, 34, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            breakStrategy = android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        })

        // Información de año, temporadas, género y estrellas
        content.addView(TextView(activity).apply {
            text = "${serie.anio}  •  ${serie.temporadas.size} Temporadas  •  ${serie.genero}  •  ★ ${serie.valoracion}"
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(12))
        })

        // Sinopsis
        val synopsis = TextView(activity).apply {
            text = serie.sinopsis
            textSize = 16f
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2).toFloat(), 1.08f)
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(12))
        }
        content.addView(synopsis)

        // Selector de temporada: un solo botón que despliega las temporadas hacia abajo.
        val seasonSelector = TextView(activity).apply {
            text = "TEMPORADA  ▼"
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(dp(16), 0, dp(16), 0)
            background = UiUtils.focusable(Color.parseColor(UiUtils.CARD), dp(8).toFloat(), 2)
            layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply {
                bottomMargin = dp(8)
            }
        }
        content.addView(seasonSelector)

        // Menú desplegable. Arranca cerrado y aparece justo debajo del botón.
        val seasons = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#CC121622"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(10)
            }
            clipChildren = false
        }
        content.addView(seasons)

        // Función para mostrar el desplegable de capítulos estilo modal
        fun showSeasonDialog(t: Temporada) {
            seasonToRestore = t.numero
            seasonToRestoreSeriesTitle = serie.titulo
            val overlay = FrameLayout(activity).apply {
                layoutParams = FrameLayout.LayoutParams(-1, -1)
                setBackgroundColor(Color.parseColor("#E6000000"))
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = true
            }

            val displayMetrics = activity.resources.displayMetrics
            val cardW = (displayMetrics.widthPixels * 0.88f).toInt()
            val cardH = (displayMetrics.heightPixels * 0.82f).toInt()

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(cardW, cardH).apply {
                    gravity = Gravity.CENTER
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.parseColor("#121622"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#334155"))
                }
                setPadding(dp(16), dp(12), dp(16), dp(16))
                clipChildren = false
            }

            // Top Bar
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, dp(40)).apply {
                    bottomMargin = dp(12)
                }
            }

            val closeBtn = TextView(activity).apply {
                text = " ✕ "
                textSize = 18f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = UiUtils.focusable(Color.parseColor("#27272A"), dp(6).toFloat())
                setOnClickListener {
                    root.removeView(overlay)
                    forgetSeasonRestore(serie)
                }
            }

            val seasonTitle = TextView(activity).apply {
                text = if (t.titulo.isNotBlank()) t.titulo else "Temporada ${t.numero}"
                textSize = 18f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply {
                    leftMargin = dp(12)
                }
                gravity = Gravity.CENTER_VERTICAL
            }

            val appLogo = TextView(activity).apply {
                text = "SEGOVIA TV"
                textSize = 18f
                setTextColor(Color.parseColor("#E8AA3B"))
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
            }

            topBar.addView(closeBtn)
            topBar.addView(seasonTitle)
            topBar.addView(appLogo)
            card.addView(topBar)

            // Body con 3 columnas
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            }

            // Columna 1: Lista de Capítulos
            val epScroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, -1, 1.1f).apply {
                    rightMargin = dp(12)
                }
                isVerticalScrollBarEnabled = false
            }

            val epList = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            epScroll.addView(epList)

            // Columna 2: Póster Vertical de la Temporada
            val posterContainer = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, -1, 0.85f).apply {
                    rightMargin = dp(12)
                }
            }

            val epPoster = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -1)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            ImageLoader.load(activity, t.posterUrl, epPoster, token())
            posterContainer.addView(epPoster)

            // Columna 3: Detalle del Capítulo
            val epDetails = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -1, 0.9f)
                setPadding(dp(4), 0, 0, 0)
            }

            val detailTitle = TextView(activity).apply {
                textSize = 18f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dp(4))
            }

            val detailDuration = TextView(activity).apply {
                textSize = 12f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 0, 0, dp(8))
            }

            val detailSynopsis = TextView(activity).apply {
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setLineSpacing(dp(2).toFloat(), 1.05f)
                maxLines = 8
                ellipsize = TextUtils.TruncateAt.END
            }

            epDetails.addView(detailTitle)
            epDetails.addView(detailDuration)
            epDetails.addView(detailSynopsis)

            body.addView(epScroll)
            body.addView(posterContainer)
            body.addView(epDetails)
            card.addView(body)

            overlay.addView(card)

            // Cargar capítulos
            if (t.capitulos.isEmpty()) {
                epList.addView(TextView(activity).apply {
                    text = "Sin capítulos disponibles"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                })
            } else {
                val cleanSerieTitle = name(serie.titulo)
                val listaSeguir = getSeguirViendo()

                t.capitulos.forEachIndexed { idx, cap ->
                    val row = FrameLayout(activity).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        isClickable = true
                        background = UiUtils.focusable(Color.parseColor("#1E293B"), dp(6).toFloat())
                        layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply {
                            bottomMargin = dp(6)
                        }
                    }

                    // Margen interno optimizado para centrar letras
                    val innerLayout = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(-1, -1).apply {
                            setMargins(dp(14), dp(2), dp(10), dp(6))
                        }
                    }

                    val nameView = TextView(activity).apply {
                        text = "$cleanSerieTitle Capítulo ${numeroEpisodioMostrar(serie, t.numero, idx + 1, cap)}"
                        textSize = 13.5f
                        setTextColor(Color.WHITE)
                        setTypeface(null, Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply {
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    }

                    // Botón de Play (triángulo grande, color gris fijo)
                    val playIconContainer = FrameLayout(activity).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(Color.parseColor("#334155"))
                            cornerRadius = dp(4).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(32), dp(24)).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            rightMargin = dp(4)
                        }
                    }

                    val playIcon = TextView(activity).apply {
                        text = "▶"
                        textSize = 13f
                        setTextColor(Color.parseColor("#94A3B8"))
                        gravity = Gravity.CENTER
                        layoutParams = FrameLayout.LayoutParams(-1, -1).apply {
                            gravity = Gravity.CENTER
                        }
                    }
                    playIconContainer.addView(playIcon)

                    innerLayout.addView(nameView)
                    innerLayout.addView(playIconContainer)
                    row.addView(innerLayout)

                    // 1. BARRA DE PROGRESO EN GRIS MÁS LARGA
                    val progressBarBg = View(activity).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(210), dp(3)).apply {
                            gravity = Gravity.BOTTOM or Gravity.START
                            leftMargin = dp(14)
                            bottomMargin = dp(6)
                        }
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(Color.parseColor("#334155"))
                        }
                    }
                    row.addView(progressBarBg)

                    // 2. PROGRESO AMARILLO: usa la posición real guardada por RCTV
                    val capUrlNormalizada = normalizeProgressUrl(cap.streamUrl)

                    val itemGuardado = listaSeguir.firstOrNull {
                        it.tipo == "serie" &&
                        it.titulo.equals(serie.titulo, ignoreCase = true) &&
                        normalizeProgressUrl(it.streamUrl) == capUrlNormalizada
                    } ?: listaSeguir.firstOrNull {
                        it.tipo == "serie" &&
                        it.titulo.equals(serie.titulo, ignoreCase = true) &&
                        it.temporada == t.numero &&
                        it.capitulo == (episodeInfo(cap)?.episodio ?: (idx + 1))
                    }

                    val progresoMs = itemGuardado?.progreso?.toLong()?.coerceAtLeast(0L) ?: 0L
                    // Preferir duración real informada por el reproductor; la duración del catálogo puede ser incorrecta.
                    val duracionGuardadaMs = itemGuardado?.duracionMs ?: 0L
                    val duracionMs = if (duracionGuardadaMs > 0L) duracionGuardadaMs else durationToMs(cap.duracion)

                    val progressPercent: Float =
                        if (progresoMs > 0L && duracionMs > 0L) {
                            (progresoMs.toFloat() / duracionMs.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }

                    if (progressPercent > 0f) {
                        val safePercent = progressPercent.coerceIn(0f, 1f)
                        val barWidth = (210f * safePercent).toInt()
                        val progressBarFill = View(activity).apply {
                            layoutParams = FrameLayout.LayoutParams(dp(barWidth), dp(3)).apply {
                                gravity = Gravity.BOTTOM or Gravity.START
                                leftMargin = dp(14)
                                bottomMargin = dp(6)
                            }
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                setColor(Color.parseColor("#E8AA3B"))
                            }
                        }
                        row.addView(progressBarFill)
                    }

                    // 3. PALOMITA VERDE (Solo si está visto casi completo >= 95%)
                    val isWatched = progressPercent >= 0.95f
                    if (isWatched) {
                        val checkView = TextView(activity).apply {
                            text = "✔"
                            textSize = 10f
                            setTextColor(Color.parseColor("#22C55E"))
                            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                                gravity = Gravity.BOTTOM or Gravity.START
                                leftMargin = dp(228)
                                bottomMargin = dp(3)
                            }
                        }
                        row.addView(checkView)
                    }

                    row.setOnFocusChangeListener { _, has ->
                        if (has) {
                            row.background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                setColor(Color.parseColor(UiUtils.YELLOW))
                                cornerRadius = dp(6).toFloat()
                            }
                            nameView.setTextColor(Color.BLACK)
                            playIconContainer.background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                setColor(Color.parseColor("#1E293B"))
                                cornerRadius = dp(4).toFloat()
                            }
                            playIcon.setTextColor(Color.BLACK)

                            // Identificar el episodio por el nombre SxxExx.
                            // Si es S02E36, la búsqueda de sinopsis usa directamente la clave "36".
                            val resolvedEpisode = episodeData(
                                cap = cap,
                                fallbackTitle = name(cap.titulo),
                                fallbackSynopsis = cap.sinopsis
                            )

                            var parsedTitle = resolvedEpisode.second
                            var parsedSynopsis = resolvedEpisode.third

                            // Limpiar restos de nombres de archivo del título.
                            parsedTitle = parsedTitle
                                .replace(cleanSerieTitle, "", ignoreCase = true)
                                .replace(Regex("(?i)s\\d+e\\d+"), "")
                                .replace(Regex("(?i)\\b(1080p|720p|480p|WEB-DL|HDRip|HDTV|x264|x265|AAC|AC3|AMZN|GDRIVELatinoHD)\\b"), "")
                                .trim()

                            // IMPORTANTE: el número mostrado sale de E## cuando el nombre
                            // contiene S##E##. No se convierte a número global.
                            val numeroEpisodio = resolvedEpisode.first ?: numeroEpisodioMostrar(serie, t.numero, idx + 1, cap)
                            detailTitle.text =
                                if (parsedTitle.isNotBlank()) "Capítulo $numeroEpisodio: $parsedTitle"
                                else "Capítulo $numeroEpisodio"
                            detailDuration.text = if (cap.duracion.isNotBlank()) "⏱ ${cap.duracion}" else ""
                            detailSynopsis.text = if (parsedSynopsis.isNotBlank()) parsedSynopsis else "Sin sinopsis disponible."

                        } else {
                            row.background = UiUtils.focusable(Color.parseColor("#1E293B"), dp(6).toFloat())
                            nameView.setTextColor(Color.WHITE)
                            playIconContainer.background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                setColor(Color.parseColor("#334155"))
                                cornerRadius = dp(4).toFloat()
                            }
                            playIcon.setTextColor(Color.parseColor("#94A3B8"))
                        }
                    }

                    // En el último capítulo, abajo no debe sacar el foco del panel de temporada.
                    row.setOnKeyListener { v, keyCode, event ->
                        if (idx == t.capitulos.lastIndex &&
                            keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                            event.action == KeyEvent.ACTION_DOWN
                        ) {
                            v.requestFocus()
                            true
                        } else {
                            false
                        }
                    }

                    row.setOnClickListener {
                        onChapterPlayed(serie, t, episodeInfo(cap)?.episodio ?: (idx + 1), cap)
                        val serieTitle = name(serie.titulo).trim()

                        fun cleanEpisodeTitle(chapter: Capitulo): String {
                            val data = episodeData(
                                cap = chapter,
                                fallbackTitle = name(chapter.titulo).trim(),
                                fallbackSynopsis = chapter.sinopsis
                            )
                            var title = data.second.trim()
                            title = title
                                .replace(serieTitle, "", ignoreCase = true)
                                .replace(Regex("(?i)^cap[ií]tulo\\s*\\d+\\s*[:.\\-–—]?\\s*"), "")
                                .replace(Regex("(?i)s\\d{1,2}e\\d{1,3}"), "")
                                .replace(Regex("(?i)s\\d{1,2}"), "")
                                .replace(Regex("(?i)\\b(1080p|720p|480p|WEB-DL|WEBRip|HDRip|HDTV|x264|x265|AAC|AC3|AMZN|GDRIVELatinoHD)\\b"), "")
                                .replace(Regex("^[\\s._\\-–—:]+|[\\s._\\-–—:]+$"), "")
                                .replace(Regex("\\s{2,}"), " ")
                                .trim()
                            if (title.matches(Regex("^[\\s._\\-–—:]+$"))) title = ""
                            return title
                        }

                        fun playerTitle(seasonNumber: Int, episodeNumber: Int, episodeTitle: String): String {
                            return if (seasonNumber > 0) {
                                if (episodeTitle.isNotBlank()) "$serieTitle - T$seasonNumber - Capítulo $episodeNumber - $episodeTitle"
                                else "$serieTitle - T$seasonNumber - Capítulo $episodeNumber"
                            } else {
                                if (episodeTitle.isNotBlank()) "$serieTitle - Capítulo $episodeNumber - $episodeTitle"
                                else "$serieTitle - Capítulo $episodeNumber"
                            }
                        }

                        // Playlist de hasta 6 capítulos: incluye el capítulo anterior
                        // cuando existe, el seleccionado y los siguientes.
                        val playlistUrls = ArrayList<String>()
                        val playlistTitles = ArrayList<String>()
                        val playlistPosters = ArrayList<String>()
                        val playlistSeasons = ArrayList<Int>()
                        val playlistEpisodes = ArrayList<Int>()
                        val playlistStartIndex = if (idx > 0) 1 else 0
                        var added = 0

                        for (season in serie.temporadas.sortedBy { it.numero }) {
                            if (season.numero < t.numero) continue
                            val firstEpisodeIndex = if (season.numero == t.numero) {
                                (idx - 1).coerceAtLeast(0)
                            } else 0
                            for (j in firstEpisodeIndex until season.capitulos.size) {
                                if (added >= 6) break
                                val episode = season.capitulos[j]
                                val episodeTitle = cleanEpisodeTitle(episode)
                                playlistUrls.add(episode.streamUrl)
                                val parsedEpisode = numeroEpisodioMostrar(serie, season.numero, j + 1, episode)
                                playlistTitles.add(playerTitle(season.numero, parsedEpisode, episodeTitle))
                                playlistPosters.add(season.posterUrl)
                                playlistSeasons.add(season.numero)
                                playlistEpisodes.add(parsedEpisode)
                                added++
                            }
                            if (added >= 6) break
                        }

                        if (playlistUrls.isNotEmpty()) {
                            player.playM3U(
                                playlistUrls,
                                playlistTitles,
                                playlistPosters,
                                // Guardar el título canónico del catálogo; el texto visible puede estar traducido.
                                seriesTitle = serie.titulo,
                                season = t.numero,
                                episode = numeroEpisodioMostrar(serie, t.numero, idx + 1, cap),
                                bannerUrl = serie.bannerUrl,
                                startIndex = playlistStartIndex,
                                startPositionMs = listaSeguir.firstOrNull {
                                    it.tipo == "serie" &&
                                        normalizeProgressUrl(it.streamUrl) == normalizeProgressUrl(cap.streamUrl)
                                }?.progreso?.toLong()?.coerceAtLeast(0L) ?: 0L,
                                seasonNumbers = playlistSeasons,
                                episodeNumbers = playlistEpisodes
                            )
                        }
                    }
                    epList.addView(row)
                }
            }

            // Tecla atrás
            overlay.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_BACK) {
                    root.removeView(overlay)
                    forgetSeasonRestore(serie)
                    true
                } else false
            }

            // Tocar fuera cierra
            overlay.setOnClickListener {
                root.removeView(overlay)
                forgetSeasonRestore(serie)
            }
            card.setOnClickListener { }

            root.addView(overlay)
            epList.getChildAt(0)?.requestFocus()
        }

        // Crear las temporadas dentro del desplegable: 01, 02, 03...
        var seasonRow: LinearLayout? = null
        serie.temporadas.sortedBy { it.numero }.forEachIndexed { index, t ->
            if (index % 5 == 0) {
                seasonRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply {
                        bottomMargin = dp(8)
                    }
                }
                seasons.addView(seasonRow)
            }

            val b = TextView(activity).apply {
                text = "%02d".format(t.numero)
                textSize = 14f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                background = UiUtils.focusable(Color.parseColor(UiUtils.CARD), dp(8).toFloat(), 2)
                layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply {
                    rightMargin = if (index % 5 == 4) 0 else dp(8)
                }
                setOnFocusChangeListener { v, has ->
                    if (has) {
                        setTextColor(Color.BLACK)
                        v.background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(Color.parseColor(UiUtils.YELLOW))
                            cornerRadius = dp(8).toFloat()
                        }
                    } else {
                        setTextColor(Color.WHITE)
                        v.background = UiUtils.focusable(Color.parseColor(UiUtils.CARD), dp(8).toFloat(), 2)
                    }
                }
                setOnClickListener {
                    seasons.visibility = View.GONE
                    seasonSelector.text = "TEMPORADA  ▼"
                    showSeasonDialog(t)
                }
            }
            seasonRow?.addView(b)
        }

        seasonSelector.setOnFocusChangeListener { v, has ->
            if (has) {
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.parseColor(UiUtils.YELLOW))
                    cornerRadius = dp(8).toFloat()
                }
                seasonSelector.setTextColor(Color.BLACK)
            } else {
                v.background = UiUtils.focusable(Color.parseColor(UiUtils.CARD), dp(8).toFloat(), 2)
                seasonSelector.setTextColor(Color.WHITE)
            }
        }

        seasonSelector.setOnClickListener {
            val opening = seasons.visibility != View.VISIBLE
            seasons.visibility = if (opening) View.VISIBLE else View.GONE
            seasonSelector.text = if (opening) "TEMPORADA  ▲" else "TEMPORADA  ▼"
            if (opening) {
                seasons.getChildAt(0)?.let { firstRow ->
                    (firstRow as? LinearLayout)?.getChildAt(0)?.requestFocus()
                }
            }
        }

        scroll.addView(content)
        root.addView(scroll)
        activity.setContentView(root)
        bar.bringToFront()

        seasonSelector.requestFocus()
        // Si VLC provocó una actualización de pantalla, reabre la misma temporada.
        seasonToRestore
            ?.takeIf { seasonToRestoreSeriesTitle == serie.titulo }
            ?.let { numero -> serie.temporadas.firstOrNull { it.numero == numero } }
            ?.let { showSeasonDialog(it) }
    }
}
