package com.segovia.tv.data

import android.content.Context
import com.bumptech.glide.Glide
import com.segovia.tv.model.Capitulo
import com.segovia.tv.model.KidsItem
import com.segovia.tv.model.PeliculaDrive
import com.segovia.tv.model.SerieDrive
import com.segovia.tv.model.Temporada
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

data class CatalogDownloadProgress(
    val completed: Int,
    val total: Int,
    val current: String,
    val priorityTitle: String = ""
) {
    val percent: Int get() = if (total <= 0) 100 else ((completed * 100) / total).coerceIn(0, 100)
}

class ContentRepository(
    private val context: Context,
    private val onUpdated: () -> Unit,
    private val onProgress: (CatalogDownloadProgress) -> Unit = {}
) {
    private data class MetadataTask(val url: String, val title: String, val kind: String, val season: Int = 0)
    private val queueLock = Any()
    private val pendingMetadataTasks = mutableListOf<MetadataTask>()
    @Volatile private var priorityTitleKey: String = ""
    private var metadataTotal = 0
    private var metadataCompleted = 0


    companion object {
        const val CATALOG_URL =
            "https://segovia-tv-proxy.guadianesgalaxi.workers.dev/catalog"

        const val POSTER_DEFAULT =
            "https://images.unsplash.com/photo-1489599849927-2ee91cede3ba?w=500&q=80"

        const val BANNER_DEFAULT =
            "https://images.unsplash.com/photo-1574267432553-4b4628081c31?w=1000&q=80"

        const val SYNOPSIS_DEFAULT =
            "Sinopsis no disponible."

        private const val PREFS = "segoviatv_cache"
        private const val METADATA_MANIFEST_URL = "https://raw.githubusercontent.com/GABIDAVID87/Segovia-TV-Metadata/main/manifest.json"
    }

    val peliculas = mutableListOf<PeliculaDrive>()
    val kids = mutableListOf<PeliculaDrive>()
    val kidsItems = mutableListOf<KidsItem>()
    val series = mutableListOf<SerieDrive>()

    fun loadCache(): Boolean {

        val p = context.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        )

        val cp = p.getString("cache_pelis", null)
        val ck = p.getString("cache_kids", null)
        val cs = p.getString("cache_series", null)
        val cks = p.getString("cache_kids_series", null)

        if (
            cp.isNullOrEmpty() &&
            ck.isNullOrEmpty() &&
            cs.isNullOrEmpty() &&
            cks.isNullOrEmpty()
        ) {
            return false
        }

        return try {

            peliculas.clear()
            kids.clear()
            kidsItems.clear()
            series.clear()

            if (!cp.isNullOrEmpty()) {
                peliculas.addAll(
                    parseMovies(JSONArray(cp))
                )
            }

            if (!ck.isNullOrEmpty()) {

                val list = parseMovies(
                    JSONArray(ck)
                )

                kids.addAll(list)

                kidsItems.addAll(
                    list.map {
                        KidsItem.Movie(it)
                    }
                )
            }

            if (!cks.isNullOrEmpty()) {

                val list = parseSeries(
                    JSONArray(cks),
                    null
                )

                kidsItems.addAll(
                    list.map {
                        KidsItem.Series(it)
                    }
                )
            }

            if (!cs.isNullOrEmpty()) {

                series.addAll(
                    parseSeries(
                        JSONArray(cs),
                        null
                    )
                )
            }

            peliculas.isNotEmpty() ||
                    kids.isNotEmpty() ||
                    series.isNotEmpty() ||
                    kidsItems.isNotEmpty()

        } catch (e: Exception) {

            e.printStackTrace()
            false
        }
    }

    fun refreshAsync() {
        thread(name = "segovia-catalog-refresh") {
            try {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

                // Reutilizar primero las sinopsis guardadas. Así, un catálogo nuevo no
                // borra las sinopsis de las series mientras se actualiza Google Drive.
                val cachedSynopsis = try {
                    JSONObject(prefs.getString("cache_synopsis_map", "{}") ?: "{}")
                } catch (_: Exception) {
                    JSONObject()
                }

                val catalogJson = downloadCatalog()

                // Mostrar el catálogo nuevo usando inmediatamente los metadatos guardados.
                parseCatalog(catalogJson, cachedSynopsis)
                val metadataManifest = try { downloadMetadataManifest() } catch (_: Exception) {
                    try { JSONObject(prefs.getString("cache_metadata_manifest", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
                }
                if (metadataManifest.length() > 0) applyMetadataManifest(metadataManifest)
                saveCache()
                onUpdated()

                // Descarga enriquecida en segundo plano: primero pósteres, luego
                // banners y sinopsis. Nunca descarga archivos de vídeo completos;
                // conserva intactas las URLs de reproducción del Worker.
                if (metadataManifest.length() > 0) enqueueManifestDownloads(metadataManifest)

                // Las cinco carpetas sincronizadas por el bot en GitHub son la fuente
                // única de pósteres, banners y sinopsis. No volvemos a escanear Drive.

            } catch (e: Exception) {
                e.printStackTrace()
                // Si falla la red, se conserva el último catálogo y las sinopsis guardadas.
            }
        }
    }

    /**
     * Mueve al frente la ficha seleccionada, aunque esté al final del catálogo.
     * La descarga que ya está en curso termina y luego continúa con la prioridad nueva.
     */
    fun prioritize(title: String) {
        priorityTitleKey = metadataTitleKey(title)
        synchronized(queueLock) {
            pendingMetadataTasks.sortBy { taskPriority(it) }
        }
        publishProgress("Priorizando ${title.trim()}", title)
    }

    private fun taskPriority(task: MetadataTask): Int {
        val selected = priorityTitleKey.isNotBlank() &&
            metadataTitleKey(task.title) == priorityTitleKey
        if (selected) {
            return when (task.kind) {
                "poster" -> 0
                "banner" -> 1
                else -> 2
            }
        }
        return when (task.kind) {
            "poster" -> 3
            "banner" -> 4
            else -> 5
        }
    }

    private fun enqueueManifestDownloads(manifest: JSONObject) {
        val files = manifest.optJSONArray("files") ?: JSONArray()
        val tasksByUrl = LinkedHashMap<String, MetadataTask>()

        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val path = file.optString("path")
            val url = file.optString("url").trim()
            if (url.isBlank()) continue

            val folder = path.substringBefore("/", "")
            val baseName = path.substringAfter("/", "").substringBeforeLast('.')
            var title = baseName
            var seasonNumber = 0
            val kind = when (folder) {
                "posters" -> "poster"
                "posters_temporada" -> {
                    val match = Regex("(?i)^(.*)-S(\\d{1,2})$").matchEntire(baseName) ?: continue
                    title = match.groupValues[1]
                    seasonNumber = match.groupValues[2].toIntOrNull() ?: 0
                    "poster"
                }
                "banners" -> "banner"
                "sinopsis" -> "synopsis"
                "sinopsis_temporada" -> {
                    val match = Regex("(?i)^(.*)-S(\\d{1,2})$").matchEntire(baseName) ?: continue
                    title = match.groupValues[1]
                    seasonNumber = match.groupValues[2].toIntOrNull() ?: 0
                    "synopsis"
                }
                else -> continue
            }

            if (!tasksByUrl.containsKey(url)) {
                tasksByUrl[url] = MetadataTask(url, title, kind, seasonNumber)
            }
        }

        synchronized(queueLock) {
            pendingMetadataTasks.clear()
            pendingMetadataTasks.addAll(tasksByUrl.values.sortedBy { taskPriority(it) })
            metadataTotal = pendingMetadataTasks.size
            metadataCompleted = 0
        }
        publishProgress("Preparando pósteres del catálogo", "")
        thread(name = "segovia-metadata-downloads") { runMetadataQueue(manifest) }
    }

    private fun runMetadataQueue(manifest: JSONObject) {
        while (true) {
            val task = synchronized(queueLock) {
                if (pendingMetadataTasks.isEmpty()) {
                    null
                } else pendingMetadataTasks.removeAt(0)
            } ?: break

            try {
                when (task.kind) {
                    "poster", "banner" -> {
                        // Glide guarda el recurso descargado en caché de disco.
                        // Las pantallas continúan usando las URLs originales del manifiesto.
                        val target = Glide.with(context).downloadOnly().load(task.url).submit()
                        try { target.get() } finally { Glide.with(context).clear(target) }
                    }
                    "synopsis" -> {
                        val synopsis = fetchMetadataText(task.url)
                        if (synopsis.isNotBlank()) {
                            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            val cache = try {
                                JSONObject(prefs.getString("cache_metadata_synopses", "{}") ?: "{}")
                            } catch (_: Exception) { JSONObject() }
                            cache.put(task.url, synopsis)
                            prefs.edit().putString("cache_metadata_synopses", cache.toString()).apply()
                            applyMetadataManifest(manifest)
                            saveCache()
                            onUpdated()
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("SegoviaCatalog", "No se pudo precargar ${task.kind}: ${task.url}", e)
            }

            synchronized(queueLock) { metadataCompleted++ }
            publishProgress("Descargando ${task.kind}: ${task.title}", task.title)
        }
        publishProgress("Catálogo preparado", "")
    }

    private fun publishProgress(message: String, title: String) {
        val snapshot = synchronized(queueLock) {
            CatalogDownloadProgress(metadataCompleted, metadataTotal, message, title)
        }
        try { onProgress(snapshot) } catch (_: Exception) {}
    }

    private fun downloadMetadataManifest(): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val connection = URL(METADATA_MANIFEST_URL).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 15000
        connection.readTimeout = 45000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Cache-Control", "no-cache")
        if (connection.responseCode !in 200..299) throw IllegalStateException("Metadata HTTP " + connection.responseCode)
        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        prefs.edit().putString("cache_metadata_manifest", json.toString()).apply()
        return json
    }

    private fun metadataAssetUrl(asset: JSONObject?): String =
        asset?.optString("url", "")?.trim().orEmpty()

    private fun fetchMetadataText(url: String): String {
        if (url.isBlank()) return ""
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 12000
        connection.readTimeout = 20000
        if (connection.responseCode !in 200..299) return ""
        return connection.inputStream.bufferedReader().use { it.readText() }.trim()
    }

    private fun metadataTitleKey(value: String): String {
        val clean = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .trim().removePrefix("#").trim()
            .replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "")
            .lowercase(java.util.Locale.ROOT)
        return clean.replace(Regex("[^a-z0-9]"), "")
    }

    private fun metadataFiles(manifest: JSONObject): JSONArray =
        manifest.optJSONArray("files") ?: JSONArray()

    private fun metadataFileTitle(file: JSONObject, folder: String): Pair<String, Int> {
        val path = file.optString("path")
        val base = path.substringAfter("$folder/", "").substringBeforeLast('.')
        if (folder == "posters_temporada" || folder == "sinopsis_temporada") {
            val match = Regex("(?i)^(.*)-S(\\d{1,2})$").matchEntire(base)
            if (match != null) return match.groupValues[1] to (match.groupValues[2].toIntOrNull() ?: 0)
        }
        return base to 0
    }

    private fun findMetadataFile(
        files: JSONArray,
        folder: String,
        title: String,
        season: Int = 0
    ): JSONObject? {
        val wanted = metadataTitleKey(title)
        if (wanted.isBlank()) return null
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            if (!file.optString("path").startsWith("$folder/")) continue
            val (fileTitle, fileSeason) = metadataFileTitle(file, folder)
            if (metadataTitleKey(fileTitle) == wanted && (season == 0 || fileSeason == season)) {
                return file
            }
        }
        return null
    }

    private fun metadataFileUrl(file: JSONObject?): String =
        file?.optString("url", "")?.trim().orEmpty()

    private fun cachedMetadataText(file: JSONObject?, cache: JSONObject): String {
        val url = metadataFileUrl(file)
        return if (url.isBlank()) "" else cache.optString(url, "").trim()
    }

    private fun metadataCatalogEntry(
        manifest: JSONObject,
        collection: String,
        title: String
    ): JSONObject? {
        val wanted = metadataTitleKey(title)
        if (wanted.isBlank()) return null
        val entries = manifest.optJSONArray(collection) ?: JSONArray()
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val name = entry.optString("nombre", entry.optString("titulo")).trim()
            if (metadataTitleKey(name) == wanted) return entry
        }
        return null
    }

    private fun metadataEntryAssetUrl(entry: JSONObject?, field: String): String {
        if (entry == null) return ""
        val value = entry.opt(field)
        return when (value) {
            is JSONObject -> value.optString("url", "").trim()
            is String -> value.trim()
            else -> ""
        }
    }

    private fun cachedSynopsis(url: String, cache: JSONObject): String =
        if (url.isBlank()) "" else cache.optString(url, "").trim()

    private fun episodeNumberKey(value: String): String {
        val match = Regex("(?i)(?:S\\d{1,2}E)?(\\d{1,4})$").find(value.trim())
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()?.toString().orEmpty()
    }

    private fun applyMetadataManifest(manifest: JSONObject) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val synopsisCache = try {
            JSONObject(prefs.getString("cache_metadata_synopses", "{}") ?: "{}")
        } catch (_: Exception) { JSONObject() }
        val files = metadataFiles(manifest)

        fun applyMovie(current: PeliculaDrive): PeliculaDrive {
            val entry = metadataCatalogEntry(manifest, "peliculas", current.titulo)
            val poster = metadataEntryAssetUrl(entry, "poster")
                .ifBlank { metadataFileUrl(findMetadataFile(files, "posters", current.titulo)) }
                .ifBlank { current.posterUrl }
            val banner = metadataEntryAssetUrl(entry, "banner")
                .ifBlank { metadataFileUrl(findMetadataFile(files, "banners", current.titulo)) }
                .ifBlank { current.bannerUrl }
            val synopsisUrl = metadataEntryAssetUrl(entry, "sinopsis")
                .ifBlank { metadataFileUrl(findMetadataFile(files, "sinopsis", current.titulo)) }
            val synopsis = cachedSynopsis(synopsisUrl, synopsisCache).ifBlank { current.sinopsis }
            return current.copy(posterUrl = poster, bannerUrl = banner, sinopsis = synopsis)
        }

        for (i in peliculas.indices) peliculas[i] = applyMovie(peliculas[i])
        for (i in kids.indices) kids[i] = applyMovie(kids[i])

        for (i in kidsItems.indices) {
            when (val item = kidsItems[i]) {
                is KidsItem.Movie -> kidsItems[i] = KidsItem.Movie(applyMovie(item.data))
                is KidsItem.Series -> kidsItems[i] =
                    KidsItem.Series(applySeries(item.data, manifest, files, synopsisCache))
            }
        }

        for (i in series.indices) {
            series[i] = applySeries(series[i], manifest, files, synopsisCache)
        }
        prefs.edit().putString("cache_metadata_synopses", synopsisCache.toString()).apply()
    }

    private fun applySeries(
        current: SerieDrive,
        manifest: JSONObject,
        files: JSONArray,
        synopsisCache: JSONObject
    ): SerieDrive {
        val entry = metadataCatalogEntry(manifest, "series", current.titulo)
        val poster = metadataEntryAssetUrl(entry, "poster")
            .ifBlank { metadataFileUrl(findMetadataFile(files, "posters", current.titulo)) }
            .ifBlank { current.posterUrl }
        val banner = metadataEntryAssetUrl(entry, "banner")
            .ifBlank { metadataFileUrl(findMetadataFile(files, "banners", current.titulo)) }
            .ifBlank { current.bannerUrl }
        val synopsisUrl = metadataEntryAssetUrl(entry, "sinopsis")
            .ifBlank { metadataFileUrl(findMetadataFile(files, "sinopsis", current.titulo)) }
        val synopsis = cachedSynopsis(synopsisUrl, synopsisCache).ifBlank { current.sinopsis }

        val metadataSeasons = entry?.optJSONArray("temporadas") ?: JSONArray()
        val seasons = current.temporadas.map { season ->
            var seasonEntry: JSONObject? = null
            for (i in 0 until metadataSeasons.length()) {
                val candidate = metadataSeasons.optJSONObject(i) ?: continue
                if (candidate.optInt("numero", -1) == season.numero) {
                    seasonEntry = candidate
                    break
                }
            }

            val seasonPoster = metadataEntryAssetUrl(seasonEntry, "poster")
                .ifBlank {
                    metadataFileUrl(
                        findMetadataFile(files, "posters_temporada", current.titulo, season.numero)
                    )
                }
                .ifBlank { season.posterUrl }

            val episodeEntries = seasonEntry?.optJSONArray("episodios") ?: JSONArray()
            val episodeSynopsisByNumber = HashMap<String, String>()
            for (i in 0 until episodeEntries.length()) {
                val episode = episodeEntries.optJSONObject(i) ?: continue
                val number = episodeNumberKey(episode.optString("numero"))
                val text = episode.optString("sinopsis").trim()
                if (number.isNotBlank() && text.isNotBlank()) {
                    episodeSynopsisByNumber[number] = text
                }
            }

            val updatedEpisodes = season.capitulos.mapIndexed { index, chapter ->
                val fromTitle = Regex("(?i)S\\d{1,2}E(\\d{1,4})")
                    .find(chapter.titulo)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val number = (fromTitle ?: (index + 1)).toString()
                val episodeSynopsis = episodeSynopsisByNumber[number].orEmpty()
                if (episodeSynopsis.isBlank()) chapter else chapter.copy(sinopsis = episodeSynopsis)
            }
            season.copy(posterUrl = seasonPoster, capitulos = updatedEpisodes)
        }

        return current.copy(
            posterUrl = poster,
            bannerUrl = banner,
            sinopsis = synopsis,
            temporadas = seasons
        )
    }

    private fun downloadCatalog(): JSONObject {

        val c =
            URL(CATALOG_URL)
                .openConnection() as HttpURLConnection

        c.requestMethod = "GET"
        c.connectTimeout = 15000
        c.readTimeout = 30000

        c.setRequestProperty(
            "Accept",
            "application/json"
        )

        c.setRequestProperty(
            "Cache-Control",
            "no-cache"
        )

        if (c.responseCode !in 200..299) {

            throw IllegalStateException(
                "Worker Catálogo HTTP ${c.responseCode}"
            )
        }

        return JSONObject(
            c.inputStream
                .bufferedReader()
                .use {
                    it.readText()
                }
        )
    }

    private fun downloadDirectSynopses(): JSONObject {
        return try {
            GoogleDriveSynopsisRepository().downloadSynopsisMap()
        } catch (e: Exception) {
            e.printStackTrace()
            JSONObject()
        }
    }

    private fun parseCatalog(
        o: JSONObject,
        synopsisMap: JSONObject
    ) {

        val np =
            parseMovies(
                o.optJSONArray("peliculas") ?: JSONArray(),
                synopsisMap
            )

        val nk =
            parseMovies(
                o.optJSONArray("kids") ?: JSONArray(),
                synopsisMap
            )

        val nks =
            parseSeries(
                o.optJSONArray("kidsSeries")
                    ?: JSONArray(),
                synopsisMap
            )

        val ns =
            parseSeries(
                o.optJSONArray("series")
                    ?: JSONArray(),
                synopsisMap
            )

        peliculas.clear()
        peliculas.addAll(np)

        kids.clear()
        kids.addAll(nk)

        kidsItems.clear()

        kidsItems.addAll(
            nk.map {
                KidsItem.Movie(it)
            }
        )

        kidsItems.addAll(
            nks.map {
                KidsItem.Series(it)
            }
        )

        series.clear()
        series.addAll(ns)
    }

    private fun parseMovies(
        a: JSONArray,
        synopsisMap: JSONObject? = null
    ): List<PeliculaDrive> {

        val list =
            mutableListOf<PeliculaDrive>()

        for (i in 0 until a.length()) {

            val o =
                a.optJSONObject(i)
                    ?: continue

            val titulo =
                o.optString(
                    "titulo",
                    o.optString("t")
                )

            val poster =
                o.optString(
                    "posterUrl",
                    o.optString("p")
                ).ifBlank {
                    POSTER_DEFAULT
                }

            val banner =
                o.optString(
                    "bannerUrl",
                    o.optString("b")
                ).ifBlank {
                    BANNER_DEFAULT
                }

            val catalogSynopsis = o.optString("sinopsis", o.optString("s")).trim()
            val directSynopsis = findDirectSynopsis(synopsisMap, titulo)
            val sinopsis = directSynopsis
                ?: catalogSynopsis.takeIf { it.isNotBlank() && it != SYNOPSIS_DEFAULT }
                ?: SYNOPSIS_DEFAULT

            val stream =
                o.optString(
                    "streamUrl",
                    o.optString("u")
                )

            val progreso =
                o.optInt(
                    "progreso",
                    o.optInt("pr", 0)
                )

            list.add(
                PeliculaDrive(
                    titulo,
                    poster,
                    banner,
                    sinopsis,
                    stream,
                    progreso
                )
            )
        }

        return list
    }

    private fun parseSeries(
        a: JSONArray,
        synopsisMap: JSONObject?
    ): List<SerieDrive> {

        val list =
            mutableListOf<SerieDrive>()

        for (i in 0 until a.length()) {

            val o =
                a.optJSONObject(i)
                    ?: continue

            val tituloOriginal =
                o.optString(
                    "titulo",
                    o.optString("t")
                )

            // El # identifica internamente una serie especial.
            // Nunca debe mostrarse en la interfaz.
            val titulo =
                tituloOriginal
                    .trimStart()
                    .removePrefix("#")
                    .trim()

            // Resolvemos primero el póster GENERAL de la serie.
            // La temporada puede usarlo como fallback, pero no se fija
            // permanentemente a él.
            val poster =
                o.optString(
                    "posterUrl",
                    o.optString("p")
                ).ifBlank {
                    POSTER_DEFAULT
                }

            val temporadas =
                parseTemporadas(
                    o.optJSONArray("temporadas")
                        ?: o.optJSONArray("temps")
                        ?: JSONArray(),
                    titulo,
                    poster,
                    synopsisMap
                )

            val banner =
                o.optString(
                    "bannerUrl",
                    o.optString("b")
                ).ifBlank {
                    BANNER_DEFAULT
                }

            val catalogSynopsis = o.optString("sinopsis", o.optString("s")).trim()
            val directSynopsis = findDirectSynopsis(synopsisMap, titulo)
            val sinopsis = directSynopsis
                ?: catalogSynopsis.takeIf { it.isNotBlank() && it != SYNOPSIS_DEFAULT }
                ?: SYNOPSIS_DEFAULT

            val anio =
                o.optString(
                    "anio",
                    o.optString("y", "2011")
                )

            val genero =
                o.optString(
                    "genero",
                    o.optString(
                        "g",
                        "Drama, Histórico"
                    )
                )

            val valoracion =
                o.optString(
                    "valoracion",
                    o.optString("r", "8.1")
                )

            list.add(
                SerieDrive(
                    titulo,
                    poster,
                    banner,
                    sinopsis,
                    temporadas,
                    anio,
                    genero,
                    valoracion
                )
            )
        }

        return list
    }

    private fun parseTemporadas(
        a: JSONArray,
        serieTitulo: String,
        seriePoster: String,
        synopsisMap: JSONObject?
    ): MutableList<Temporada> {

        val list = mutableListOf<Temporada>()
        val cleanSerieName = normalizeSynopsisName(serieTitulo).replace(" ", "-")

        // La serie especial se identifica por el # al comienzo del nombre del
        // JSON. El título visible del catálogo puede no incluirlo, por eso
        // buscamos tanto la clave normalizada como la variante con #.
        val specialSerieObject = if (synopsisMap == null) null else {
            synopsisMap.optJSONObject(cleanSerieName)
                ?: synopsisMap.optJSONObject("#$cleanSerieName")
                ?: run {
                    var found: JSONObject? = null
                    val keys = synopsisMap.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val normalizedKey = normalizeSynopsisName(key).replace(" ", "-")
                        if (normalizedKey == cleanSerieName && key.trimStart().startsWith("#")) {
                            found = synopsisMap.optJSONObject(key)
                            if (found != null) break
                        }
                    }
                    found
                }
        }
        val isSpecialSeries =
            specialSerieObject?.optString("modo", "") == "especial" ||
            specialSerieObject?.optJSONArray("temporadas") != null ||
            (synopsisMap?.keys()?.asSequence()?.any { key ->
                key.trimStart().startsWith("#") &&
                    normalizeSynopsisName(key.substringBeforeLast("-s")).replace(" ", "-") == cleanSerieName
            } == true)

        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val seasonNum = o.optInt("numero", o.optInt("n", i + 1))
            val seasonTitle = o.optString("titulo", o.optString("t", "Temporada ${i + 1}"))
            val seasonKey = "$cleanSerieName-s${String.format("%02d", seasonNum)}"
            val seasonKeyAlt = "$cleanSerieName-s$seasonNum"
            var seasonDataObject: JSONObject? = null
            var directPosterUrl: String? = null

            if (synopsisMap != null) {
                if (isSpecialSeries) {
                    // Los JSON especiales están separados por temporada: #Nombre-S01.json.
                    val specialSeasonKeys = listOf(
                        "#$cleanSerieName-s${String.format("%02d", seasonNum)}",
                        "#$cleanSerieName-s$seasonNum",
                        "$cleanSerieName-s${String.format("%02d", seasonNum)}",
                        "$cleanSerieName-s$seasonNum"
                    )
                    for (key in specialSeasonKeys) {
                        val obj = synopsisMap.optJSONObject(key)
                        if (obj != null) { seasonDataObject = obj; break }
                    }
                    if (seasonDataObject == null) {
                        val keys = synopsisMap.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val normalized = normalizeSynopsisName(key).replace(" ", "-")
                            if (key.trimStart().startsWith("#") &&
                                (normalized == "#$cleanSerieName-s${String.format("%02d", seasonNum)}" || normalized == "#$cleanSerieName-s$seasonNum")) {
                                seasonDataObject = synopsisMap.optJSONObject(key)
                                if (seasonDataObject != null) break
                            }
                        }
                    }
                    // Si un JSON antiguo trae el contenedor temporadas, usarlo como fallback.
                    val specialSerie = specialSerieObject
                    if (seasonDataObject == null && specialSerie != null) {
                        val especiales = specialSerie.optJSONArray("temporadas")
                        if (especiales != null) for (k in 0 until especiales.length()) {
                            val temp = especiales.optJSONObject(k) ?: continue
                            if (temp.optInt("numero", -1) == seasonNum) {
                                seasonDataObject = temp.optJSONObject("episodios")
                                directPosterUrl = temp.optString("posterUrl", "").trim().takeIf { it.isNotBlank() }
                                break
                            }
                        }
                    }
                    directPosterUrl = findDirectPoster(synopsisMap, "$cleanSerieName-s${String.format("%02d", seasonNum)}")
                        ?: findDirectPoster(synopsisMap, "#$cleanSerieName-s${String.format("%02d", seasonNum)}")
                        ?: directPosterUrl
                } else {
                    var matchedObj = synopsisMap.optJSONObject(seasonKey)
                        ?: synopsisMap.optJSONObject(seasonKeyAlt)

                    // Si el nombre del catálogo no coincide exactamente con la
                    // clave del Worker, comparamos los nombres normalizados.
                    if (matchedObj == null) {
                        val wantedPrefix = cleanSerieName
                        val wantedSuffix = "-s${String.format("%02d", seasonNum)}"
                        val wantedSuffixAlt = "-s$seasonNum"
                        val keys = synopsisMap.keys()

                        while (keys.hasNext()) {
                            val key = keys.next()
                            val keyLower = key.lowercase()

                            if (!keyLower.endsWith(wantedSuffix) &&
                                !keyLower.endsWith(wantedSuffixAlt)
                            ) {
                                continue
                            }

                            val prefix = key.substringBeforeLast("-s")
                            if (normalizeSynopsisName(prefix).replace(" ", "-") == wantedPrefix) {
                                matchedObj = synopsisMap.optJSONObject(key)
                                if (matchedObj != null) break
                            }
                        }
                    }

                    if (matchedObj != null) {
                        // En las series normales el JSON de episodios está dentro
                        // de "sinopsis". El fallback a matchedObj permite soportar
                        // también respuestas antiguas/directas del Worker.
                        seasonDataObject = matchedObj.optJSONObject("sinopsis") ?: matchedObj
                        directPosterUrl = matchedObj.optString("posterUrl", "").takeIf { it.isNotBlank() }
                    }
                }
            }

            val caps = mutableListOf<Capitulo>()
            val ca = o.optJSONArray("capitulos") ?: o.optJSONArray("caps") ?: JSONArray()
            val episodeRegex = Regex("S(\\d+)E(\\d+)", RegexOption.IGNORE_CASE)
            val specialEpisodeKeys = mutableListOf<String>()

            if (isSpecialSeries && seasonDataObject != null) {
                val keys = seasonDataObject.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    // Dragon Ball Z usa claves numéricas en temporada.json:
                    // S02 = 36..107, S03 = 108..116.
                    // También aceptamos SxxEyy por compatibilidad.
                    if (key.toIntOrNull() != null || episodeRegex.matches(key)) {
                        specialEpisodeKeys.add(key)
                    }
                }
                specialEpisodeKeys.sortWith(compareBy {
                    it.toIntOrNull()
                        ?: episodeRegex.find(it)?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: Int.MAX_VALUE
                })
            }

            for (j in 0 until ca.length()) {
                val c = ca.optJSONObject(j) ?: continue
                val tituloCatalogo = c.optString("titulo", c.optString("t"))
                val streamUrl = c.optString("streamUrl", c.optString("u"))
                var episodioReal = episodeRegex.find(streamUrl)?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: episodeRegex.find(tituloCatalogo)?.groupValues?.getOrNull(2)?.toIntOrNull()

                // En series especiales la clave del JSON manda. Los videos pueden
                // llamarse E01 dentro de cada temporada, aunque el episodio real sea 36.
                if (isSpecialSeries && j < specialEpisodeKeys.size) {
                    val key = specialEpisodeKeys[j]
                    episodioReal = key.toIntOrNull()
                        ?: episodeRegex.find(key)?.groupValues?.getOrNull(2)?.toIntOrNull()
                }
                if (episodioReal == null) episodioReal = j + 1

                val seasonEpisodeKey = "S${String.format("%02d", seasonNum)}E${String.format("%02d", episodioReal)}"
                var tituloCap = tituloCatalogo
                var resolvedSinopsis = SYNOPSIS_DEFAULT

                if (isSpecialSeries && seasonDataObject != null) {
                    val numericKey = episodioReal.toString()
                    val entry =
                        seasonDataObject.optJSONObject(seasonEpisodeKey)
                            ?: seasonDataObject.optJSONObject(numericKey)

                    if (entry != null) {
                        val tituloJson = entry.optString("titulo", "").trim()
                        if (tituloJson.isNotBlank()) tituloCap = tituloJson
                        resolvedSinopsis = entry.optString("sinopsis", "").trim()
                    } else {
                        val value = seasonDataObject.opt(seasonEpisodeKey)
                            ?: seasonDataObject.opt(numericKey)
                        if (value is String) resolvedSinopsis = value.trim()
                    }

                    // SeriesScreen extrae E36 de este identificador y lo muestra
                    // como Capítulo 36. El identificador no se muestra como texto.
                    tituloCap = "$seasonEpisodeKey - $tituloCap".trim()
                } else if (seasonDataObject != null) {
                    val entry = seasonDataObject.opt(seasonEpisodeKey)
                        ?: seasonDataObject.opt(epNumStr(episodioReal))

                    if (entry is JSONObject) {
                        val tituloJson = entry.optString("titulo", "").trim()
                        if (tituloJson.isNotBlank()) tituloCap = tituloJson
                        resolvedSinopsis = entry.optString("sinopsis", "").trim()
                    } else if (entry is String) {
                        resolvedSinopsis = entry.trim()
                    }
                }

                if (resolvedSinopsis.isBlank() || resolvedSinopsis == SYNOPSIS_DEFAULT) {
                    resolvedSinopsis = c.optString("sinopsis", c.optString("s")).ifBlank { SYNOPSIS_DEFAULT }
                }

                caps.add(Capitulo(tituloCap, streamUrl, resolvedSinopsis, c.optString("duracion", c.optString("d", "51 min"))))
            }

            val catalogSeasonPoster = o.optString("posterUrl", o.optString("p")).trim()
            // Los pósters descargados directamente de Drive están indexados como
            // poster:<nombre-base>. Buscar también la variante sin # porque el
            // nombre visible del catálogo puede omitirlo aunque el archivo no.
            val driveSeasonPoster = findDirectPoster(synopsisMap, seasonKey)
                ?: findDirectPoster(synopsisMap, "#$seasonKey")
            val poster = directPosterUrl?.trim()?.takeIf { it.isNotBlank() }
                ?: driveSeasonPoster
                ?: catalogSeasonPoster.takeIf { it.isNotBlank() }
                ?: seriePoster

            list.add(Temporada(seasonNum, seasonTitle, caps, poster))
        }
        return list
    }

    private fun findDirectPoster(map: JSONObject?, seasonKey: String): String? {
        if (map == null || seasonKey.isBlank()) return null
        fun canonical(value: String): String = value
            .removePrefix("poster:")
            .trim()
            .removePrefix("#")
            .lowercase()
            .replace(".", " ")
            .replace("_", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(" ", "-")
        val wanted = canonical(seasonKey)
        val keys = map.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!key.startsWith("poster:", ignoreCase = true)) continue
            if (canonical(key) == wanted) {
                return map.optString(key, "").trim().takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun findDirectSynopsis(map: JSONObject?, title: String): String? {
        if (map == null || title.isBlank()) return null
        val normalized = normalizeSynopsisName(title).replace(" ", "-")
        val candidates = linkedSetOf(
            normalized,
            normalized.replace("-", " "),
            normalized.replace("-", "_")
        )
        val keys = map.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val normalizedKey = normalizeSynopsisName(key).replace(" ", "-")
            if (normalizedKey in candidates) {
                val value = map.opt(key)
                val text = when (value) {
                    is String -> value.trim()
                    is JSONObject -> value.optString("sinopsis",
                        value.optString("descripcion", value.optString("description", value.optString("texto")))).trim()
                    else -> ""
                }
                if (text.isNotBlank() && text != SYNOPSIS_DEFAULT) return text
            }
        }
        return null
    }

    private fun normalizeSynopsisName(value: String): String {
        return value
            .substringBefore("(")
            .removePrefix("#")
            .trim()
            .lowercase()
            .replace(".", " ")
            .replace("_", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun epNumStr(n: Int): String = n.toString()

    private fun saveCache() {

        val p =
            context.getSharedPreferences(
                PREFS,
                Context.MODE_PRIVATE
            )

        val e =
            p.edit()

        val cp =
            JSONArray()

        peliculas.forEach {

            cp.put(
                JSONObject().apply {

                    put("t", it.titulo)
                    put("p", it.posterUrl)
                    put("b", it.bannerUrl)
                    put("s", it.sinopsis)
                    put("u", it.streamUrl)
                    put("pr", it.progreso)
                }
            )
        }

        val ck =
            JSONArray()

        kids.forEach {

            ck.put(
                JSONObject().apply {

                    put("t", it.titulo)
                    put("p", it.posterUrl)
                    put("b", it.bannerUrl)
                    put("s", it.sinopsis)
                    put("u", it.streamUrl)
                    put("pr", it.progreso)
                }
            )
        }

        val cs =
            JSONArray()

        series.forEach {

            cs.put(
                seriesJson(it)
            )
        }

        val cks =
            JSONArray()

        kidsItems
            .filterIsInstance<KidsItem.Series>()
            .forEach {

                cks.put(
                    seriesJson(it.data)
                )
            }

        e.putString(
            "cache_pelis",
            cp.toString()
        )
            .putString(
                "cache_kids",
                ck.toString()
            )
            .putString(
                "cache_series",
                cs.toString()
            )
            .putString(
                "cache_kids_series",
                cks.toString()
            )
            .apply()
    }

    private fun seriesJson(
        s: SerieDrive
    ): JSONObject {

        val ts =
            JSONArray()

        s.temporadas.forEach { t ->

            val cs =
                JSONArray()

            t.capitulos.forEach { c ->

                cs.put(
                    JSONObject().apply {

                        put("t", c.titulo)
                        put("u", c.streamUrl)
                        put("s", c.sinopsis)
                        put("d", c.duracion)
                    }
                )
            }

            ts.put(
                JSONObject().apply {

                    put("n", t.numero)
                    put("t", t.titulo)
                    put("p", t.posterUrl)
                    put("caps", cs)
                }
            )
        }

        return JSONObject().apply {

            put("t", s.titulo)
            put("p", s.posterUrl)
            put("b", s.bannerUrl)
            put("s", s.sinopsis)
            put("temps", ts)
            put("y", s.anio)
            put("g", s.genero)
            put("r", s.valoracion)
        }
    }

    fun displayName(n: String): String {

        return n
            .substringBefore("(")
            .replace("_", " ")
            .trim()
            .removePrefix("#")
            .trim()
    }
}
