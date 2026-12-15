package com.segovia.tv
import android.content.ComponentName
import android.content.Intent
import android.content.ContentValues
import android.media.tv.TvContract
import android.net.Uri
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.segovia.tv.ajustes.PlayerSettingsScreen
import com.segovia.tv.data.ContentRepository
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.segovia.tv.detalles.MovieDetailsScreen
import com.segovia.tv.grilla.GridScreen
import com.segovia.tv.inicio.HomeScreen
import com.segovia.tv.kids.KidsScreen
import com.segovia.tv.model.Capitulo
import com.segovia.tv.model.PeliculaDrive
import com.segovia.tv.model.SeguirViendoItem
import com.segovia.tv.model.SerieDrive
import com.segovia.tv.model.Temporada
import com.segovia.tv.peliculas.PeliculasScreen
import com.segovia.tv.playback.ExternalPlayerLauncher
import com.segovia.tv.series.SeriesScreen
import com.segovia.tv.series.SegoviaEpisodeParser
import com.segovia.tv.sagas.SagaMoviesScreen
import com.segovia.tv.ui.NavigationUi
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private val rctvServiceName = "org.videolan.vlc.PlaybackService"
    private var rctvBrowser: MediaBrowserCompat? = null
    private var rctvController: MediaControllerCompat? = null
    private var rctvConnected = false
    private val rctvHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var rctvPolling = false
    private val rctvConnectionCallback = object : MediaBrowserCompat.ConnectionCallback() {
        override fun onConnected() {
            val browser = rctvBrowser ?: return
            try {
                rctvController = MediaControllerCompat(this@MainActivity, browser.sessionToken)
                rctvController?.registerCallback(rctvControllerCallback)
                rctvConnected = true
                Log.d("SegoviaRCTV", "MediaBrowser conectado a RCTV")
                iniciarPollingRctv()
            } catch (e: Exception) { Log.e("SegoviaRCTV", "No se pudo crear MediaController: ${e.message}", e) }
        }
        override fun onConnectionSuspended() { rctvConnected = false; Log.d("SegoviaRCTV", "MediaBrowser suspendido") }
        override fun onConnectionFailed() { rctvConnected = false; Log.d("SegoviaRCTV", "MediaBrowser no pudo conectar") }
    }
    private val rctvControllerCallback = object : MediaControllerCompat.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackStateCompat?) { actualizarProgresoDesdeRctv() }
        override fun onMetadataChanged(metadata: MediaMetadataCompat?) { actualizarProgresoDesdeRctv() }
        override fun onQueueChanged(queue: MutableList<MediaSessionCompat.QueueItem>?) { actualizarProgresoDesdeRctv() }
    }
    private var currentScreen = "Inicio"
    private var previousScreen = "Inicio"
    private var peliculaSeleccionada: PeliculaDrive? = null
    private var serieSeleccionada: SerieDrive? = null
    private lateinit var repo: ContentRepository
    private lateinit var nav: NavigationUi
    private lateinit var player: ExternalPlayerLauncher
    private lateinit var grid: GridScreen
    private lateinit var home: HomeScreen
    private lateinit var peliculas: PeliculasScreen
    private lateinit var kids: KidsScreen
    private lateinit var series: SeriesScreen
    private lateinit var movieDetails: MovieDetailsScreen
    private lateinit var settings: PlayerSettingsScreen
    private lateinit var sagaMovies: SagaMoviesScreen
    private val seguir = mutableListOf<SeguirViendoItem>()
    private var touchTarget: View? = null
    private var googleTvReturnToSeries: SerieDrive? = null
    private var handledGoogleTvIntent = false

    override fun onDestroy() {
        super.onDestroy()
        detenerMediaSessionRctv()
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != ExternalPlayerLauncher.REQUEST_RCTV_PROGRESS) return
        val json = data?.getStringExtra(ExternalPlayerLauncher.EXTRA_SEGOVIA_PROGRESS_JSON).orEmpty()
        if (json.isNotBlank()) recibirProgresoRctv(json)
        if (googleTvReturnToSeries != null) {
            val serie = googleTvReturnToSeries
            googleTvReturnToSeries = null
            if (serie != null) {
                serieSeleccionada = serie
                previousScreen = "Series"
                currentScreen = "DetallesSerie"
                series.showDetail(serie)
            }
        }
    }
    private fun normalizeProgressUrl(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return ""
        val worker = "https://segovia-tv-proxy.guadianesgalaxi.workers.dev"

        if (value.startsWith("/video?", ignoreCase = true)) {
            return worker + value
        }
        if (value.startsWith("video?", ignoreCase = true)) {
            return "$worker/$value"
        }
        if (value.startsWith("undefined/video?", ignoreCase = true)) {
            return worker + "/" + value.substringAfter("undefined/")
        }
        if (value.startsWith("null/video?", ignoreCase = true)) {
            return worker + "/" + value.substringAfter("null/")
        }
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true) &&
            !value.contains("/")) {
            return "$worker/video?id=$value"
        }
        return value
    }

    private fun recibirProgresoRctv(json: String) {
        try {
            Log.d("SegoviaRCTV", "Progreso recibido desde VLC: ${json.length} caracteres")
            val a = JSONArray(json)

            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue

            // VLC devuelve toda la playlist, pero "Seguir viendo"
            // debe guardar solamente el capítulo que se está viendo.
            if (!o.optBoolean("current", false)) continue

                val rawUri = o.optString("uri").trim()
                val uri = normalizeProgressUrl(rawUri)
                val seriesTitle = o.optString("series_title").trim()
                val season = o.optInt("season", -1)
                val episode = o.optInt("episode", -1)
                val positionMs = o.optLong("position_ms", -1L)

                if (positionMs < 0L) continue

                var index = -1

                if (uri.isNotBlank()) {
                    index = seguir.indexOfFirst {
                        it.tipo == "serie" && normalizeProgressUrl(it.streamUrl) == uri
                    }
                }

                if (index == -1 && seriesTitle.isNotBlank() && season > 0 && episode > 0) {
                    index = seguir.indexOfFirst {
                        it.tipo == "serie" &&
                            it.titulo.equals(seriesTitle, ignoreCase = true) &&
                            it.temporada == season &&
                            it.capitulo == episode
                    }
                }

                val serie = if (seriesTitle.isNotBlank()) buscarSerie(seriesTitle) else null
                val info = if (serie != null) {
                    obtenerInfoCapitulo(serie, season, episode, uri)
                } else {
                    null
                }

                if (index >= 0) {
                    val viejo = seguir[index]

                    val serieReal = serie
                    val tituloSerie = serieReal?.titulo ?: viejo.titulo

                    val episodioReal = info?.third
                    val episodioTitulo = if (serieReal != null && episodioReal != null) {
                        limpiarTituloCapitulo(serieReal.titulo, episodioReal)
                    } else {
                        extraerTituloDeSubtitulo(viejo.subtitulo)
                    }

                    val temporadaMostrar = if (season > 0) season else viejo.temporada
                    val capituloInterno = if (episode > 0) episode else viejo.capitulo
                    val capituloMostrar = if (serieReal != null) {
                        numeroCapituloGlobal(serieReal, temporadaMostrar, capituloInterno)
                    } else {
                        capituloInterno
                    }
                    val subtitulo = construirSubtitulo(temporadaMostrar, capituloMostrar, episodioTitulo)

                    seguir[index] = viejo.copy(
                        titulo = tituloSerie,
                        streamUrl = if (uri.isNotBlank()) uri else viejo.streamUrl,
                        temporada = if (season > 0) season else viejo.temporada,
                        capitulo = if (episode > 0) episode else viejo.capitulo,
                        progreso = positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        posterUrl = serieReal?.posterUrl?.takeIf { it.isNotBlank() } ?: viejo.posterUrl,
                        bannerUrl = serieReal?.bannerUrl?.takeIf { it.isNotBlank() } ?: viejo.bannerUrl,
                        sinopsis = episodioReal?.let { limpiarSinopsis(it.sinopsis) } ?: limpiarSinopsis(viejo.sinopsis),
                        subtitulo = subtitulo
                    )
                } else if (serie != null && info != null && uri.isNotBlank()) {
                    val temporadaReal = info.first.numero
                    val capituloReal = info.second
                    val capitulo = info.third
                    val episodioTitulo = limpiarTituloCapitulo(serie.titulo, capitulo)

                    seguir.add(
                        0,
                        SeguirViendoItem(
                            tipo = "serie",
                            titulo = serie.titulo,
                            subtitulo = construirSubtitulo(
                                temporadaReal,
                                numeroCapituloGlobal(serie, temporadaReal, capituloReal),
                                episodioTitulo
                            ),
                            posterUrl = serie.posterUrl,
                            bannerUrl = serie.bannerUrl,
                            sinopsis = limpiarSinopsis(capitulo.sinopsis),
                            streamUrl = uri,
                            temporada = temporadaReal,
                            capitulo = capituloReal,
                            progreso = positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        )
                    )
                } else if (seriesTitle.isNotBlank() && uri.isNotBlank()) {
                    // Mantener compatibilidad con registros que VLC pueda devolver
                    // antes de que el catálogo haya terminado de cargarse.
                    seguir.add(
                        0,
                        SeguirViendoItem(
                            tipo = "serie",
                            titulo = seriesTitle,
                            subtitulo = construirSubtitulo(season, episode, ""),
                            posterUrl = "",
                            bannerUrl = "",
                            sinopsis = "",
                            streamUrl = uri,
                            temporada = if (season > 0) season else 0,
                            capitulo = if (episode > 0) episode else 0,
                            progreso = positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        )
                    )
                }
            }
repararSeguirViendo()
            guardarLista()
            runOnUiThread { refrescarPantallaActual() }
        } catch (e: Exception) {
            Log.e("SegoviaRCTV", "Error procesando progreso recibido desde VLC", e)
        }
    }

    private fun iniciarMediaSessionRctv() {
        if (rctvBrowser != null) return
        try {
            val browser = MediaBrowserCompat(
                this,
                ComponentName(packageName, rctvServiceName),
                rctvConnectionCallback,
                null
            )
            rctvBrowser = browser
            browser.connect()
            Log.d("SegoviaRCTV", "Intentando conectar con VLC integrado")
        } catch (e: Exception) {
            Log.e("SegoviaRCTV", "No se pudo iniciar conexión con VLC integrado: ${e.message}", e)
        }
    }
    private fun iniciarPollingRctv() {
        if (rctvPolling) return
        rctvPolling = true
        rctvHandler.post(rctvPollRunnable)
    }
    private val rctvPollRunnable = object : Runnable {
        override fun run() {
            if (!rctvConnected) { rctvPolling = false; return }
            actualizarProgresoDesdeRctv()
            rctvHandler.postDelayed(this, 2000L)
        }
    }
    private fun actualizarProgresoDesdeRctv() {
        val controller = rctvController ?: return
        val state = controller.playbackState ?: return
        val metadata = controller.metadata
        val queue = controller.queue ?: return
        val activeId = state.activeQueueItemId

        if (activeId < 0) return

        val item = queue.firstOrNull { it.queueId == activeId } ?: return
        val uri = normalizeProgressUrl(item.description?.mediaUri?.toString().orEmpty())

        if (uri.isBlank()) return

        val position = state.position.coerceAtLeast(0L)
        val duration = metadata?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) ?: 0L

        Log.d(
            "SegoviaRCTV",
            "Capítulo activo: ${item.description?.title} posición=$position duración=$duration uri=$uri"
        )

        var index = seguir.indexOfFirst {
            it.tipo == "serie" && normalizeProgressUrl(it.streamUrl) == uri
        }

        /*
         * VLC cambia automáticamente al siguiente elemento de la cola.
         * Si ese capítulo todavía no estaba en "Seguir viendo", lo buscamos
         * directamente en el catálogo y lo añadimos con su propio progreso.
         */
        if (index < 0 && ::repo.isInitialized) {
            val encontrado = buscarCapituloPorUri(uri)

            if (encontrado != null) {
                val serie = encontrado.first
                val temporada = encontrado.second
                val numero = encontrado.third
                val capitulo = encontrado.fourth
                val episodioTitulo = limpiarTituloCapitulo(serie.titulo, capitulo)

                seguir.add(
                    0,
                    SeguirViendoItem(
                        tipo = "serie",
                        titulo = serie.titulo,
                        subtitulo = construirSubtitulo(
                            temporada.numero,
                            numeroCapituloGlobal(serie, temporada.numero, numero),
                            episodioTitulo
                        ),
                        posterUrl = serie.posterUrl,
                        bannerUrl = serie.bannerUrl,
                        sinopsis = limpiarSinopsis(capitulo.sinopsis),
                        streamUrl = normalizeProgressUrl(capitulo.streamUrl),
                        temporada = temporada.numero,
                        capitulo = numero,
                        progreso = position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    )
                )
guardarLista()
                refrescarPantallaActual()
                return
            }
        }

        if (index >= 0) {
            val viejo = seguir[index]

            /*
             * Cuando VLC acaba de saltar al siguiente capítulo puede informar
             * posición 0. No destruimos un progreso anterior con ese cero.
             * En cuanto VLC avance, se guarda la posición real.
             */
            if (position > 0L) {
                seguir[index] = viejo.copy(
                    progreso = position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                )
                guardarLista()
                refrescarPantallaActual()
            }
        }
    }

    private fun refrescarPantallaActual() {
        runOnUiThread {
            when (currentScreen) {
                "Inicio" -> showHome()
                "DetallesSerie" -> serieSeleccionada?.let { series.showDetail(it) }
                "Series" -> showSeries()
                "DetallesPeli" -> peliculaSeleccionada?.let { movieDetails.show(it) }
            }
        }
    }
    private fun detenerMediaSessionRctv() {
        rctvPolling = false
        rctvHandler.removeCallbacks(rctvPollRunnable)
        try { rctvController?.unregisterCallback(rctvControllerCallback) } catch (_: Exception) {}
        rctvController = null
        try { rctvBrowser?.disconnect() } catch (_: Exception) {}
        rctvBrowser = null
        rctvConnected = false
    }
       override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = ExternalPlayerLauncher(this)
        cargarSeguir()
        repo = ContentRepository(this, {
            runOnUiThread {
                // La lista persistida es la fuente de verdad del progreso.
                // El refresco del catálogo nunca debe reemplazarla con progreso=0.
                cargarSeguir()
                repararSeguirViendo()
                syncWatchNext()
                when (currentScreen) { "Inicio" -> showHome(); "Peliculas" -> showMovies(); "Series" -> showSeries(); "Kids" -> showKids() }
                if (!handledGoogleTvIntent) handleGoogleTvIntent(intent)
            }
        })
        nav = NavigationUi(this, { route -> navigate(route) }, { finishAffinity() }, {
            android.widget.Toast.makeText(this, "Actualizando catálogo…", android.widget.Toast.LENGTH_SHORT).show()
            repo.refreshAsync()
        })
        grid = GridScreen(this, nav, { null }, repo::displayName, { openMovie(it) }, { openSeries(it) })
        home = HomeScreen(this, nav, { null }, repo::displayName, { repo.peliculas }, { seguir.take(12).toList() }, { openContinue(it) }, { openMovie(it) })
        peliculas = PeliculasScreen(this, nav, grid)
        kids = KidsScreen(this, nav, grid)
        series = SeriesScreen(this, nav, { null }, repo::displayName, player, { seguir.toList() }) { s, t, n, c -> guardarCapitulo(s, t, n, c) }
        movieDetails = MovieDetailsScreen(this, nav, { null }, repo::displayName, player) { guardarPelicula(it) }
        sagaMovies = SagaMoviesScreen(this, nav, { null }, repo::displayName, player) { guardarPelicula(it) }
        settings = PlayerSettingsScreen(this, nav, player) { showPrevious() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { goBack() }
        })
        val cacheDisponible = repo.loadCache()
        repararSeguirViendo()
        syncWatchNext()
        showHome()
        handleGoogleTvIntent(intent)
        // Solo consultar las fuentes remotas en la primera instalación,
        // cuando todavía no existe un catálogo local. Las actualizaciones
        // posteriores se ejecutan exclusivamente desde el botón ACTUALIZAR.
        if (!cacheDisponible || repo.needsInitialMetadataSync()) repo.refreshAsync()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handledGoogleTvIntent = false
        handleGoogleTvIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::repo.isInitialized) {
            cargarSeguir()
            repararSeguirViendo()
            refrescarPantallaActual()
        }
    }

    /** Reproduce desde la tarjeta Watch Next de Android/Google TV. */
    private fun handleGoogleTvIntent(source: Intent?) {
        if (handledGoogleTvIntent || source?.action != ACTION_GOOGLE_TV_CONTINUE) return
        val stream = source.getStringExtra(EXTRA_GOOGLE_TV_STREAM).orEmpty()
        val title = source.getStringExtra(EXTRA_GOOGLE_TV_TITLE).orEmpty()
        val type = source.getStringExtra(EXTRA_GOOGLE_TV_TYPE).orEmpty()
        val seasonNumber = source.getIntExtra(EXTRA_GOOGLE_TV_SEASON, 0)
        val episodeNumber = source.getIntExtra(EXTRA_GOOGLE_TV_EPISODE, 0)
        val item = seguir.firstOrNull { it.streamUrl == stream }
            ?: seguir.firstOrNull { it.titulo.equals(title, true) && (type != "serie" || (it.temporada == seasonNumber && it.capitulo == episodeNumber)) }
            ?: return
        handledGoogleTvIntent = true
        if (item.tipo == "serie" || type == "serie") {
            val serie = repo.series.firstOrNull { it.titulo.equals(item.titulo, true) }
                ?: repo.kidsItems.filterIsInstance<com.segovia.tv.model.KidsItem.Series>().map { it.data }.firstOrNull { it.titulo.equals(item.titulo, true) }
            if (serie != null) {
                val season = serie.temporadas.firstOrNull { it.numero == item.temporada } ?: return
                val idx = season.capitulos.indexOfFirst { normalizeProgressUrl(it.streamUrl) == normalizeProgressUrl(item.streamUrl) }.let { if (it >= 0) it else (item.capitulo - 1).coerceAtLeast(0) }
                if (idx !in season.capitulos.indices) return
                val urls = arrayListOf<String>()
                val titles = arrayListOf<String>()
                val posters = arrayListOf<String>()
                var count = 0
                for (t in serie.temporadas.sortedBy { it.numero }) {
                    if (t.numero < season.numero) continue
                    val start = if (t.numero == season.numero) idx else 0
                    for (j in start until t.capitulos.size) {
                        if (count >= 6) break
                        val cap = t.capitulos[j]
                        urls.add(cap.streamUrl)
                        titles.add("${serie.titulo} - T${t.numero} - Capítulo ${j + 1} - ${cap.titulo}")
                        posters.add(t.posterUrl.ifBlank { serie.posterUrl })
                        count++
                    }
                    if (count >= 6) break
                }
                googleTvReturnToSeries = serie
                serieSeleccionada = serie
                previousScreen = "Series"
                currentScreen = "DetallesSerie"
                player.playM3U(
                    urls, titles, posters,
                    serie.titulo, season.numero, idx + 1, serie.bannerUrl,
                    0,
                    item.progreso.toLong()
                )
                return
            }
        }
        val movie = repo.peliculas.firstOrNull { normalizeProgressUrl(it.streamUrl) == normalizeProgressUrl(item.streamUrl) }
            ?: repo.kidsItems.filterIsInstance<com.segovia.tv.model.KidsItem.Movie>().map { it.data }.firstOrNull { normalizeProgressUrl(it.streamUrl) == normalizeProgressUrl(item.streamUrl) }
        if (movie != null) {
            previousScreen = "Inicio"
            currentScreen = "DetallesPeli"
            peliculaSeleccionada = movie
        }
        player.play(
            item.streamUrl,
            item.titulo,
            item.bannerUrl,
            startPositionMs = item.progreso.toLong(),
            posterUrl = item.posterUrl,
            synopsis = item.sinopsis
        )
    }

    private fun publicarWatchNext(items: List<SeguirViendoItem>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.i("SegoviaGoogleTV", "Watch Next no disponible: Android anterior a 8.0")
            return
        }

        val resolver = contentResolver
        var insertados = 0
        var actualizados = 0
        var omitidos = 0
        val uri = TvContract.WatchNextPrograms.CONTENT_URI

        // Watch Next requiere más de un minuto de reproducción para CONTINUE.
        // No publicamos elementos con progreso inferior porque el sistema puede descartarlos.
        items.forEach { item ->
            if (item.streamUrl.isBlank() || item.progreso < 60_000) {
                omitidos++
                return@forEach
            }

            val providerId = "segovia:${item.tipo}:${item.streamUrl.hashCode()}"
            try {
                val launch = Intent(this, MainActivity::class.java).apply {
                    action = ACTION_GOOGLE_TV_CONTINUE
                    putExtra(EXTRA_GOOGLE_TV_STREAM, item.streamUrl)
                    putExtra(EXTRA_GOOGLE_TV_TITLE, item.titulo)
                    putExtra(EXTRA_GOOGLE_TV_TYPE, item.tipo)
                    putExtra(EXTRA_GOOGLE_TV_SEASON, item.temporada)
                    putExtra(EXTRA_GOOGLE_TV_EPISODE, item.capitulo)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                val values = ContentValues().apply {
                    put(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, providerId)
                    put(TvContract.WatchNextPrograms.COLUMN_TITLE, item.titulo)
                    put(TvContract.WatchNextPrograms.COLUMN_SHORT_DESCRIPTION, item.subtitulo.ifBlank { item.sinopsis })
                    put(TvContract.WatchNextPrograms.COLUMN_INTENT_URI, launch.toUri(Intent.URI_INTENT_SCHEME))
                    put(TvContract.WatchNextPrograms.COLUMN_TYPE,
                        if (item.tipo.equals("serie", true)) TvContract.WatchNextPrograms.TYPE_TV_EPISODE
                        else TvContract.WatchNextPrograms.TYPE_MOVIE)
                    put(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                    put(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, System.currentTimeMillis())
                    put(TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, item.progreso.coerceAtLeast(0))
                    if (item.bannerUrl.isNotBlank()) put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI, item.bannerUrl)
                    if (item.posterUrl.isNotBlank()) put(TvContract.WatchNextPrograms.COLUMN_THUMBNAIL_URI, item.posterUrl)
                }

                // WatchNextPrograms no admite selection SQL en query(); recorremos sus filas
                // y buscamos el internal_provider_id en memoria para evitar el rechazo del proveedor.
                var existingUri: Uri? = null
                resolver.query(uri, arrayOf("_id", TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID), null, null, null)?.use { cursor ->
                    val idColumn = cursor.getColumnIndex("_id")
                    val providerColumn = cursor.getColumnIndex(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID)
                    while (cursor.moveToNext()) {
                        if (providerColumn >= 0 && cursor.getString(providerColumn) == providerId) {
                            if (idColumn >= 0) existingUri = TvContract.buildWatchNextProgramUri(cursor.getLong(idColumn))
                            break
                        }
                    }
                }

                val result = if (existingUri != null) {
                    resolver.update(existingUri!!, values, null, null)
                    actualizados++
                    existingUri
                } else {
                    resolver.insert(uri, values).also { if (it != null) insertados++ }
                }
                if (result == null) Log.e("SegoviaGoogleTV", "Watch Next rechazó '${item.titulo}': insert/update devolvió null")
                else Log.i("SegoviaGoogleTV", "Watch Next OK: '${item.titulo}' -> $result")
            } catch (e: Exception) {
                Log.e("SegoviaGoogleTV", "Error Watch Next en '${item.titulo}': ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
        Log.i("SegoviaGoogleTV", "Resumen Watch Next: insertados=$insertados, actualizados=$actualizados, omitidos=$omitidos, recibidos=${items.size}")
    }

    private fun syncWatchNext() {
        val items = seguir.toList()
        // Watch Next contiene únicamente títulos que el usuario ya empezó.
        publicarWatchNext(items)

        // El canal propio también recomienda títulos del catálogo, aunque todavía
        // no se hayan reproducido. Se agregan hasta 6 películas y 6 episodios.
        val recomendaciones = mutableListOf<SeguirViendoItem>()
        repo.peliculas.asSequence()
            .filter { it.streamUrl.isNotBlank() }
            .take(6)
            .forEach { pelicula ->
                recomendaciones.add(
                    SeguirViendoItem(
                        tipo = "pelicula",
                        titulo = pelicula.titulo,
                        subtitulo = pelicula.sinopsis,
                        posterUrl = pelicula.posterUrl,
                        bannerUrl = pelicula.bannerUrl,
                        sinopsis = pelicula.sinopsis,
                        streamUrl = pelicula.streamUrl,
                        progreso = pelicula.progreso
                    )
                )
            }
        repo.series.asSequence().take(6).forEach { serie ->
            val temporada = serie.temporadas.firstOrNull() ?: return@forEach
            val capitulo = temporada.capitulos.firstOrNull() ?: return@forEach
            if (capitulo.streamUrl.isNotBlank()) {
                recomendaciones.add(
                    SeguirViendoItem(
                        tipo = "serie",
                        titulo = serie.titulo,
                        subtitulo = "Temporada ${temporada.numero} · ${capitulo.titulo}",
                        posterUrl = serie.posterUrl,
                        bannerUrl = serie.bannerUrl,
                        sinopsis = capitulo.sinopsis,
                        streamUrl = capitulo.streamUrl,
                        temporada = temporada.numero,
                        capitulo = 1,
                        progreso = 0
                    )
                )
            }
        }
        val paraCanal = (items.take(4) + recomendaciones)
            .distinctBy { it.streamUrl }
            .take(12)
        TvRecommendations.publish(this, paraCanal)
    }

    private companion object {
        const val ACTION_GOOGLE_TV_CONTINUE = "com.segovia.tv.action.WATCH_NEXT_CONTINUE"
        const val EXTRA_GOOGLE_TV_STREAM = "segovia_google_tv_stream"
        const val EXTRA_GOOGLE_TV_TITLE = "segovia_google_tv_title"
        const val EXTRA_GOOGLE_TV_TYPE = "segovia_google_tv_type"
        const val EXTRA_GOOGLE_TV_SEASON = "segovia_google_tv_season"
        const val EXTRA_GOOGLE_TV_EPISODE = "segovia_google_tv_episode"
    }

    fun navigate(route: String) {
        when (route) { "Inicio" -> showHome(); "Peliculas" -> showMovies(); "Series" -> showSeries(); "Kids" -> showKids(); "Ajustes" -> showSettings() }
    }
    private fun showHome() { previousScreen = currentScreen; currentScreen = "Inicio"; peliculaSeleccionada = null; serieSeleccionada = null; home.show() }
    private fun showMovies() { previousScreen = currentScreen; currentScreen = "Peliculas"; peliculas.show(repo.peliculas) }
    private fun showKids() { previousScreen = currentScreen; currentScreen = "Kids"; kids.show(repo.kidsItems) }
    private fun showSeries() { previousScreen = currentScreen; currentScreen = "Series"; series.showGrid(repo.series) { openSeries(it) } }
    private fun openMovie(p: PeliculaDrive) {
        repo.prioritize(p.titulo)
        if (isSagaMovie(p)) {
            openSaga(p)
            return
        }
        previousScreen = currentScreen
        currentScreen = "DetallesPeli"
        peliculaSeleccionada = p
        serieSeleccionada = null
        movieDetails.show(p)
    }

    private fun isSagaMovie(p: PeliculaDrive): Boolean =
        p.titulo.trim().matches(Regex(".*\\s*-\\s*saga\\s*$", RegexOption.IGNORE_CASE))

    private fun openSaga(selected: PeliculaDrive) {
        val sagaItems = repo.peliculas.filter { isSagaMovie(it) }
        val selectedBase = sagaBaseTitle(selected.titulo)
        val sameSaga = sagaItems.filter { sagaBaseTitle(it.titulo).equals(selectedBase, ignoreCase = true) }
        val movies = if (sameSaga.isNotEmpty()) sameSaga else listOf(selected)
        previousScreen = currentScreen
        currentScreen = "SagaPeli"
        peliculaSeleccionada = selected
        serieSeleccionada = null
        sagaMovies.show(selectedBase, movies, selected)
    }

    private fun sagaBaseTitle(title: String): String {
        var value = title.trim()
            .replace(Regex("\\s*-\\s*saga\\s*$", RegexOption.IGNORE_CASE), "")
            .trim()
            .replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "")
            .trim()
        value = value.replace(Regex("\\s+\\d+\\s*$"), "").trim()
        val colon = value.indexOf(':')
        if (colon > 0) value = value.substring(0, colon).trim()
        return value
    }
    private fun openSeries(s: SerieDrive) { repo.prioritize(s.titulo); previousScreen = currentScreen; currentScreen = "DetallesSerie"; serieSeleccionada = s; peliculaSeleccionada = null; series.showDetail(s) }
    private fun showSettings() { previousScreen = currentScreen; currentScreen = "Ajustes"; settings.show() }
    private fun showPrevious() {
        when (previousScreen) {
            "Peliculas" -> showMovies(); "Series" -> showSeries(); "Kids" -> showKids()
            "DetallesPeli" -> peliculaSeleccionada?.let { movieDetails.show(it) } ?: showHome()
            "DetallesSerie" -> serieSeleccionada?.let { series.showDetail(it) } ?: showHome()
            else -> showHome()
        }
    }
    private fun goBack() {
        when (currentScreen) {
            "DetallesPeli" -> if (previousScreen == "Kids") showKids() else if (previousScreen == "Peliculas") showMovies() else showHome()
            "DetallesSerie" -> if (previousScreen == "Series") showSeries() else showHome()
            "SagaPeli" -> if (previousScreen == "Peliculas") showMovies() else showHome()
            "Peliculas", "Series", "Kids", "Ajustes" -> showHome()
            "Inicio" -> finish()
            else -> showHome()
        }
    }
        private fun cargarSeguir() {
        try {
            val json = getSharedPreferences("seguir_viendo", MODE_PRIVATE).getString("items", "[]") ?: "[]"
            val a = JSONArray(json)
            seguir.clear()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                seguir.add(SeguirViendoItem(o.optString("tipo"), o.optString("titulo"), o.optString("subtitulo"), o.optString("posterUrl"), o.optString("bannerUrl"), o.optString("sinopsis"), o.optString("streamUrl"), o.optInt("temporada"), o.optInt("capitulo"), o.optInt("progreso")))
            }
        } catch (_: Exception) {}
    }
    private fun guardarLista() {
        val a = JSONArray()
        seguir.forEach {
            a.put(JSONObject().apply { put("tipo", it.tipo); put("titulo", it.titulo); put("subtitulo", it.subtitulo); put("posterUrl", it.posterUrl); put("bannerUrl", it.bannerUrl); put("sinopsis", it.sinopsis); put("streamUrl", it.streamUrl); put("temporada", it.temporada); put("capitulo", it.capitulo); put("progreso", it.progreso) })
        }
        getSharedPreferences("seguir_viendo", MODE_PRIVATE).edit().putString("items", a.toString()).apply()
        syncWatchNext()
    }
    private fun guardarPelicula(p: PeliculaDrive): Long {
        val stream = normalizeProgressUrl(p.streamUrl)
        val progresoExistente = seguir.firstOrNull {
            it.tipo == "pelicula" && normalizeProgressUrl(it.streamUrl) == stream
        }?.progreso?.toLong()?.coerceAtLeast(0L) ?: p.progreso.toLong().coerceAtLeast(0L)
        val item = SeguirViendoItem(tipo = "pelicula", titulo = p.titulo, posterUrl = p.posterUrl, bannerUrl = p.bannerUrl, sinopsis = p.sinopsis, streamUrl = stream, progreso = progresoExistente.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        seguir.removeAll { it.tipo == "pelicula" && normalizeProgressUrl(it.streamUrl) == stream }
        seguir.add(0, item)
        guardarLista()
        return progresoExistente
    }
    private fun guardarCapitulo(s: SerieDrive, t: Temporada, n: Int, c: Capitulo) {
        val episodioTitulo = limpiarTituloCapitulo(s.titulo, c)
        // n sigue siendo el número interno de la temporada (por ejemplo S02E36).
        // Solo el texto mostrado usa la numeración global.
        val capituloPersistido = numeroCapituloPersistido(t.numero, n, c)
        val subtitulo = construirSubtitulo(t.numero, capituloPersistido, episodioTitulo)
        val uri = normalizeProgressUrl(c.streamUrl)

        val progresoExistente = seguir.firstOrNull {
            coincideCapituloGuardado(s, t.numero, n, c, it)
        }?.progreso ?: 0

        val item = SeguirViendoItem(
            tipo = "serie",
            titulo = s.titulo,
            subtitulo = subtitulo,
            posterUrl = s.posterUrl,
            bannerUrl = s.bannerUrl,
            sinopsis = limpiarSinopsis(c.sinopsis),
            streamUrl = uri,
            temporada = t.numero,
            capitulo = capituloPersistido,
            progreso = progresoExistente
        )

        seguir.removeAll {
            it.tipo == "serie" &&
                (
                    normalizeProgressUrl(it.streamUrl) == uri ||
                        (
                            it.titulo.equals(s.titulo, ignoreCase = true) &&
                                it.temporada == t.numero &&
                                it.capitulo == n
                            )
                    )
        }

        seguir.add(0, item)
guardarLista()
    }

    private fun buscarSerie(titulo: String): SerieDrive? {
        if (!::repo.isInitialized || titulo.isBlank()) return null

        return repo.series.firstOrNull {
            it.titulo.equals(titulo, ignoreCase = true)
        } ?: repo.kidsItems
            .filterIsInstance<com.segovia.tv.model.KidsItem.Series>()
            .map { it.data }
            .firstOrNull {
                it.titulo.equals(titulo, ignoreCase = true)
            }
    }

    private fun obtenerInfoCapitulo(
        serie: SerieDrive,
        temporadaNumero: Int,
        capituloNumero: Int,
        uri: String
    ): Triple<Temporada, Int, Capitulo>? {
        // La URL es la identidad más precisa mientras siga disponible.
        if (uri.isNotBlank()) {
            for (temporada in serie.temporadas) {
                for ((index, capitulo) in temporada.capitulos.withIndex()) {
                    if (normalizeProgressUrl(capitulo.streamUrl) == uri) {
                        return Triple(temporada, index + 1, capitulo)
                    }
                }
            }
        }

        val temporada = serie.temporadas.firstOrNull { it.numero == temporadaNumero }
        if (temporada == null || capituloNumero <= 0) return null

        // Los registros recientes guardan el número real SxxEyy (por ejemplo E36).
        val episodioReal = temporada.capitulos.withIndex().firstOrNull { (_, capitulo) ->
            val parsed = SegoviaEpisodeParser.parse(capitulo.titulo)
                ?: SegoviaEpisodeParser.parse(capitulo.streamUrl)
            parsed?.temporada == temporadaNumero && parsed.episodio == capituloNumero
        }
        if (episodioReal != null) {
            return Triple(temporada, episodioReal.index + 1, episodioReal.value)
        }

        // Algunos builds anteriores guardaban un índice global entre temporadas.
        val episodiosAnteriores = serie.temporadas
            .filter { it.numero < temporadaNumero }
            .sumOf { it.capitulos.size }
        val indiceDesdeGlobal = capituloNumero - episodiosAnteriores
        if (episodiosAnteriores > 0 && indiceDesdeGlobal in 1..temporada.capitulos.size) {
            val capitulo = temporada.capitulos[indiceDesdeGlobal - 1]
            return Triple(temporada, indiceDesdeGlobal, capitulo)
        }

        // Compatibilidad con registros que ya guardaban el índice local.
        val capituloLocal = temporada.capitulos.getOrNull(capituloNumero - 1)
        if (capituloLocal != null) {
            return Triple(temporada, capituloNumero, capituloLocal)
        }

        return null
    }

    private fun numeroCapituloPersistido(
        temporadaNumero: Int,
        capituloLocal: Int,
        capitulo: Capitulo
    ): Int {
        val parsed = SegoviaEpisodeParser.parse(capitulo.titulo)
            ?: SegoviaEpisodeParser.parse(capitulo.streamUrl)
        return parsed
            ?.takeIf { it.temporada == temporadaNumero }
            ?.episodio
            ?: capituloLocal
    }

    private fun coincideCapituloGuardado(
        serie: SerieDrive,
        temporadaNumero: Int,
        capituloLocal: Int,
        capitulo: Capitulo,
        guardado: SeguirViendoItem
    ): Boolean {
        if (guardado.tipo != "serie" ||
            !guardado.titulo.equals(serie.titulo, ignoreCase = true) ||
            guardado.temporada != temporadaNumero
        ) return false

        val uriActual = normalizeProgressUrl(capitulo.streamUrl)
        if (uriActual.isNotBlank() &&
            normalizeProgressUrl(guardado.streamUrl) == uriActual
        ) return true

        val infoGuardada = obtenerInfoCapitulo(
            serie,
            guardado.temporada,
            guardado.capitulo,
            normalizeProgressUrl(guardado.streamUrl)
        )
        return infoGuardada != null &&
            infoGuardada.first.numero == temporadaNumero &&
            infoGuardada.second == capituloLocal
    }

    private fun buscarCapituloPorUri(
        uri: String
    ): Quadruple<SerieDrive, Temporada, Int, Capitulo>? {
        if (!::repo.isInitialized || uri.isBlank()) return null

        for (serie in repo.series) {
            for (temporada in serie.temporadas) {
                for ((index, capitulo) in temporada.capitulos.withIndex()) {
                    if (normalizeProgressUrl(capitulo.streamUrl) == uri) {
                        return Quadruple(serie, temporada, index + 1, capitulo)
                    }
                }
            }
        }

        for (kidSeries in repo.kidsItems.filterIsInstance<com.segovia.tv.model.KidsItem.Series>()) {
            val serie = kidSeries.data
            for (temporada in serie.temporadas) {
                for ((index, capitulo) in temporada.capitulos.withIndex()) {
                    if (normalizeProgressUrl(capitulo.streamUrl) == uri) {
                        return Quadruple(serie, temporada, index + 1, capitulo)
                    }
                }
            }
        }

        return null
    }

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )

    // Número global para MOSTRAR. El capítulo almacenado sigue siendo el índice
    // interno de la temporada, para que búsqueda, sinopsis y reproducción sigan
    // apuntando a S02E36, S02E37, etc.
    private fun numeroCapituloGlobal(serie: SerieDrive, temporadaNumero: Int, capituloLocal: Int): Int {
        if (capituloLocal <= 0) return capituloLocal
        var total = 0
        for (temporada in serie.temporadas.sortedBy { it.numero }) {
            if (temporada.numero < temporadaNumero) {
                total += temporada.capitulos.size
            } else if (temporada.numero == temporadaNumero) {
                return total + capituloLocal
            }
        }
        return capituloLocal
    }

    private fun construirSubtitulo(
        temporada: Int,
        capitulo: Int,
        tituloEpisodio: String
    ): String {
        if (temporada <= 0 && capitulo <= 0) return tituloEpisodio

        val base = buildString {
            if (temporada > 0) append("T$temporada")
            if (capitulo > 0) {
                if (isNotEmpty()) append(" - ")
                append("Capítulo $capitulo")
            }
        }

        return if (tituloEpisodio.isNotBlank()) {
            "$base - $tituloEpisodio"
        } else {
            base
        }
    }

    private fun extraerTituloDeSubtitulo(subtitulo: String): String {
        val raw = subtitulo.trim()
        if (raw.isBlank()) return ""

        return raw
            .replace(Regex("""^T\d+\s*-\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^Temporada\s+\d+\s*-\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^Cap[ií]tulo\s+\d+\s*-\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun limpiarTituloCapitulo(serieTitle: String, capitulo: Capitulo): String {
        var title = capitulo.titulo.trim()
        val rawJson = capitulo.sinopsis.trim()

        if (rawJson.startsWith("{")) {
            try {
                val json = JSONObject(rawJson)
                val tituloJson = json.optString("titulo").trim()
                if (tituloJson.isNotBlank()) title = tituloJson
            } catch (_: Exception) {
                // Si no es JSON válido, seguimos con capitulo.titulo.
            }
        }

        title = title
            .replace(serieTitle, "", ignoreCase = true)
            .replace(
                Regex("""(?i)^cap[ií]tulo\s*\d+\s*[:.\-–—]?\s*"""),
                ""
            )
            .replace(Regex("""(?i)^s\d{1,2}e\d{1,3}\s*[-_.:]*\s*"""), "")
            .replace(Regex("""(?i)^s\d{1,2}\s*[-_.:]*\s*"""), "")
            .replace(
                Regex("""(?i)\b(1080p|720p|480p|WEB-DL|WEBRip|HDRip|HDTV|x264|x265|AAC|AC3|AMZN|GDRIVELatinoHD)\b"""),
                ""
            )
            .replace(Regex("""^[\s._\-–—:]+|[\s._\-–—:]+$"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()

        return title
    }

    private fun limpiarSinopsis(valor: String): String {
        val raw = valor.trim()
        if (raw.isBlank()) return ""

        if (raw.startsWith("{")) {
            try {
                val json = JSONObject(raw)
                val sinopsis = json.optString("sinopsis").trim()
                if (sinopsis.isNotBlank()) return sinopsis

                val descripcion = json.optString("descripcion").trim()
                if (descripcion.isNotBlank()) return descripcion
            } catch (_: Exception) {
                // No es JSON válido; seguimos limpiando el texto normal.
            }
        }

        return raw
            .replace(Regex("""^\s*["']|["']\s*$"""), "")
            .trim()
    }

    private fun repararSeguirViendo() {
        if (!::repo.isInitialized) return

        var cambiado = false

        seguir.forEachIndexed { index, item ->
            if (item.tipo != "serie") return@forEachIndexed

            val serie = buscarSerie(item.titulo) ?: return@forEachIndexed

            val info = obtenerInfoCapitulo(
                serie,
                item.temporada,
                item.capitulo,
                normalizeProgressUrl(item.streamUrl)
            )

            val poster = serie.posterUrl
            val banner = serie.bannerUrl

            val nuevoSubtitulo = if (info != null) {
                val episodioTitulo = limpiarTituloCapitulo(serie.titulo, info.third)
                construirSubtitulo(
                    info.first.numero,
                    numeroCapituloPersistido(info.first.numero, info.second, info.third),
                    episodioTitulo
                )
            } else {
                val capituloMostrar = numeroCapituloGlobal(serie, item.temporada, item.capitulo)
                construirSubtitulo(
                    item.temporada,
                    capituloMostrar,
                    extraerTituloDeSubtitulo(item.subtitulo)
                )
            }

            val nuevaSinopsis = info?.third?.sinopsis?.let { limpiarSinopsis(it) }
                ?: limpiarSinopsis(item.sinopsis)

            val nuevoStream = if (info != null) {
                normalizeProgressUrl(info.third.streamUrl)
            } else {
                normalizeProgressUrl(item.streamUrl)
            }

            val nuevo = item.copy(
                titulo = serie.titulo,
                subtitulo = nuevoSubtitulo,
                posterUrl = poster,
                bannerUrl = banner,
                sinopsis = nuevaSinopsis,
                streamUrl = nuevoStream,
                temporada = info?.first?.numero ?: item.temporada,
                capitulo = info?.let { numeroCapituloPersistido(it.first.numero, it.second, it.third) } ?: item.capitulo
                // IMPORTANTE: no modificamos "progreso".
            )

            if (nuevo != item) {
                seguir[index] = nuevo
                cambiado = true
            }
        }

        if (cambiado) guardarLista()
    }

    private fun openContinue(item: SeguirViendoItem) {
        if (item.tipo == "serie") {
            val s = repo.series.firstOrNull { it.titulo == item.titulo } ?: repo.kidsItems.filterIsInstance<com.segovia.tv.model.KidsItem.Series>().map { it.data }.firstOrNull { it.titulo == item.titulo }
            if (s != null) { serieSeleccionada = s; previousScreen = "Inicio"; currentScreen = "DetallesSerie"; series.showDetail(s); return }
        }
        val p = repo.peliculas.firstOrNull { it.streamUrl == item.streamUrl } ?: repo.kidsItems.filterIsInstance<com.segovia.tv.model.KidsItem.Movie>().map { it.data }.firstOrNull { it.streamUrl == item.streamUrl }
        if (p != null) { previousScreen = "Inicio"; currentScreen = "DetallesPeli"; peliculaSeleccionada = p.copy(progreso = item.progreso); movieDetails.show(peliculaSeleccionada!!); return }
        player.play(item.streamUrl, item.titulo, bannerUrl = item.bannerUrl, startPositionMs = item.progreso.toLong(), posterUrl = item.posterUrl, synopsis = item.sinopsis)
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchTarget = null
                val root = window.decorView as? ViewGroup
                val titles = arrayOf("INICIO", "PELICULAS", "SERIES", "KIDS", "AJUSTES", "SALIR")
                if (root != null) {
                    for (t in titles) {
                        val v = findTabByTitle(root, t) ?: continue
                        val r = Rect()
                        if (v.getGlobalVisibleRect(r) && event.rawX >= r.left && event.rawX < r.right && event.rawY >= r.top && event.rawY < r.bottom && v.isShown && v.isEnabled) { touchTarget = v; return true }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val v = touchTarget; touchTarget = null
                if (v != null && v.isShown && v.isEnabled) { v.performClick(); return true }
            }
            MotionEvent.ACTION_CANCEL -> { touchTarget = null; return true }
        }
        return super.dispatchTouchEvent(event)
    }
    private fun findTabByTitle(parent: ViewGroup, title: String): View? {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child is ViewGroup) {
                for (j in 0 until child.childCount) {
                    val sub = child.getChildAt(j)
                    if (sub is android.widget.TextView && sub.text?.toString() == title) return child
                }
                findTabByTitle(child, title)?.let { return it }
            }
        }
        return null
    }
}
