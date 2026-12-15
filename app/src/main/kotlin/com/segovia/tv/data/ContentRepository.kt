package com.segovia.tv.data

import android.content.Context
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

class ContentRepository(
    private val context: Context,
    private val onUpdated: () -> Unit
) {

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
    }

    val peliculas = mutableListOf<PeliculaDrive>()
    val kids = mutableListOf<PeliculaDrive>()
    val kidsItems = mutableListOf<KidsItem>()
    val series = mutableListOf<SerieDrive>()

    // Compatibilidad con la navegación de la aplicación Kodi.
    fun prioritize(title: String) { }

    fun loadCache(): Boolean {

        val p = context.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        )

        if (!p.getBoolean("cache_metadata_ready", false)) {
            return false
        }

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

    /**
     * Una caché del catálogo de vídeos no significa que los metadatos de Drive
     * estén descargados. Antes se marcaba la caché como lista incluso cuando
     * faltaban pósteres/banners y eso impedía el primer intento de sincronización.
     */
    fun needsInitialMetadataSync(): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("cache_synopsis_map", null)
        if (raw.isNullOrBlank()) return true
        return try {
            val map = JSONObject(raw)
            val keys = map.keys().asSequence().toList()
            map.length() == 0 ||
                keys.none { it.startsWith("poster:", true) } ||
                keys.none { it.startsWith("banner:", true) }
        } catch (_: Exception) {
            true
        }
    }

    fun refreshAsync() {
        thread(name = "segovia-catalog-refresh") {
            try {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

                val cachedSynopsis = try {
                    JSONObject(prefs.getString("cache_synopsis_map", "{}") ?: "{}")
                } catch (_: Exception) {
                    JSONObject()
                }
                val cacheWasComplete = !needsInitialMetadataSync()

                // El catálogo de vídeos sigue viniendo del Worker. Los cinco directorios
                // de metadatos se sincronizan directamente desde Drive mediante las
                // cuentas principal/secundaria. El bridge solo devuelve datos si una
                // cuenta completó toda la sincronización.
                val catalogJson = downloadCatalog()
                val freshMetadata = downloadDirectSynopses()

                val mergedMetadata = JSONObject(cachedSynopsis.toString())
                val keys = freshMetadata.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    mergedMetadata.put(key, freshMetadata.get(key))
                }

                // No bloquear el catálogo de películas/series si Drive no entrega
                // metadatos. El catálogo de vídeo viene del Worker y debe mostrarse
                // igualmente; pósteres, banners y sinopsis se completan cuando Drive
                // vuelva a estar disponible. Así evitamos que un fallo de credenciales
                // deje la pantalla completamente vacía.
                if (freshMetadata.length() == 0) {
                    android.util.Log.w(
                        "SegoviaMetadata",
                        "Google Drive no entregó metadatos nuevos. Se publica el catálogo con la última caché disponible."
                    )
                }

                // Guardar el mapa completo antes de crear/publicar las listas.
                prefs.edit()
                    .putString("cache_synopsis_map", mergedMetadata.toString())
                    .putBoolean("cache_metadata_ready", true)
                    .apply()

                parseCatalog(catalogJson, mergedMetadata)
                saveCache()
                onUpdated()

                android.util.Log.i(
                    "SegoviaMetadata",
                    "Catálogo unido y publicado: ${peliculas.size} películas, " +
                        "${series.size} series, ${mergedMetadata.length()} claves de metadatos."
                )
            } catch (e: Exception) {
                android.util.Log.e(
                    "SegoviaMetadata",
                    "No se pudo unir el catálogo con los metadatos; se conserva la última versión válida.",
                    e
                )
            }
        }
    }

    private fun catalogStreamUrl(rawUrl: String, driveId: String): String {
        val value = rawUrl.trim()
        if (value.startsWith("https://") || value.startsWith("http://")) return value
        val id = driveId.trim().ifBlank {
            when {
                value.startsWith("/video?") -> return "https://segovia-tv-proxy.guadianesgalaxi.workers.dev$value"
                value.startsWith("video?") -> return "https://segovia-tv-proxy.guadianesgalaxi.workers.dev/$value"
                else -> value
            }
        }
        if (id.isBlank()) return ""
        return "https://segovia-tv-proxy.guadianesgalaxi.workers.dev/video?id=" +
            android.net.Uri.encode(id)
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
            // Sincronización directa desde Google Drive. El bridge intenta primero
            // la cuenta principal y, ante cualquier fallo, la secundaria. Cada intento
            // es completo y aislado; nunca mezcla resultados parciales de ambas cuentas.
            val metadata = GoogleDriveMetadataBridge(context).downloadMetadataMap(forceRefresh = true)
            if (metadata.length() == 0) {
                throw IllegalStateException("Google Drive devolvió un catálogo de metadatos vacío")
            }
            metadata
        } catch (e: Exception) {
            android.util.Log.e(
                "SegoviaMetadata",
                "No se pudieron descargar los metadatos de Google Drive; se conserva la caché anterior.",
                e
            )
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

        // El Worker entrega Kids como un objeto independiente:
        // kids.peliculas y kids.series. Se procesa con los mismos
        // parsers y el mismo mapa de pósteres, banners y sinopsis.
        val kidsObject = o.optJSONObject("kids") ?: JSONObject()

        val nk =
            parseMovies(
                kidsObject.optJSONArray("peliculas") ?: JSONArray(),
                synopsisMap
            )

        val nks =
            parseSeries(
                kidsObject.optJSONArray("series") ?: JSONArray(),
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

            // El Worker nuevo entrega "nombre"; se mantienen alias antiguos.
            val titulo = o.optString(
                "nombre",
                o.optString("titulo", o.optString("t"))
            ).trim()

            val poster =
                findDirectAsset(synopsisMap, "poster:", titulo)
                    ?: o.optString("posterUrl", o.optString("p"))
                        .takeIf { it.isNotBlank() }
                    ?: POSTER_DEFAULT

            val banner =
                findDirectAsset(synopsisMap, "banner:", titulo)
                    ?: o.optString("bannerUrl", o.optString("b"))
                        .takeIf { it.isNotBlank() }
                    ?: BANNER_DEFAULT

            val catalogSynopsis = o.optString("sinopsis", o.optString("s")).trim()
            val directSynopsis = findDirectSynopsis(synopsisMap, titulo)
            val sinopsis = directSynopsis
                ?: catalogSynopsis.takeIf { it.isNotBlank() && it != SYNOPSIS_DEFAULT }
                ?: SYNOPSIS_DEFAULT

            val stream = catalogStreamUrl(
                o.optString("url", o.optString("streamUrl", o.optString("u"))),
                o.optString("id")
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

            // El catálogo liviano identifica la serie mediante "nombre".
            val tituloOriginal = o.optString(
                "nombre",
                o.optString("titulo", o.optString("t"))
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
                findDirectAsset(synopsisMap, "poster:", titulo)
                    ?: o.optString("posterUrl", o.optString("p"))
                        .takeIf { it.isNotBlank() }
                    ?: POSTER_DEFAULT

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
                findDirectAsset(synopsisMap, "banner:", titulo)
                    ?: o.optString("bannerUrl", o.optString("b"))
                        .takeIf { it.isNotBlank() }
                    ?: BANNER_DEFAULT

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
            val seasonTitle = o.optString("nombre", o.optString("titulo", o.optString("t", "Temporada ${i + 1}")))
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
            // El Worker nuevo usa "episodios"; se aceptan también los nombres anteriores.
            val ca = o.optJSONArray("episodios")
                ?: o.optJSONArray("capitulos")
                ?: o.optJSONArray("caps")
                ?: JSONArray()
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
                // El Worker entrega nombre visible, archivo original y código SxxExx.
                val codigoCatalogo = c.optString("codigo").trim()
                val tituloCatalogo = c.optString(
                    "nombre",
                    c.optString("titulo", c.optString("archivo", c.optString("t")))
                ).trim()
                val streamUrl = catalogStreamUrl(
                    c.optString("url", c.optString("streamUrl", c.optString("u"))),
                    c.optString("id")
                )
                var episodioReal = episodeRegex.find(codigoCatalogo)?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: c.optInt("numero", 0).takeIf { it > 0 }
                    ?: episodeRegex.find(tituloCatalogo)?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: episodeRegex.find(c.optString("archivo"))?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: episodeRegex.find(streamUrl)?.groupValues?.getOrNull(2)?.toIntOrNull()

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

    private fun findDirectPoster(map: JSONObject?, seasonKey: String): String? =
        findDirectAsset(map, "poster:", seasonKey)

    private fun findDirectAsset(map: JSONObject?, prefix: String, title: String): String? {
        if (map == null || title.isBlank()) return null
        val wanted = normalizeSynopsisName(title).replace(" ", "-")
        // Comparación tolerante para diferencias de puntuación entre Drive y el catálogo.
        val wantedCompact = wanted.filter { it.isLetterOrDigit() }
        val keys = map.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!key.startsWith(prefix, ignoreCase = true)) continue
            val candidate = normalizeSynopsisName(key.removePrefix(prefix)).replace(" ", "-")
            val candidateCompact = candidate.filter { it.isLetterOrDigit() }
            if (candidate == wanted || (wantedCompact.isNotBlank() && candidateCompact == wantedCompact)) {
                val value = map.optString(key, "").trim()
                if (value.isNotBlank()) {
                    android.util.Log.d("SegoviaMetadata", "Asset asociado: " + title + " -> " + key)
                    return value
                }
            }
        }
        android.util.Log.w("SegoviaMetadata", "No se encontró " + prefix + " para '" + title + "'. Claves disponibles=" + map.length())
        return null
    }

    private fun findDirectSynopsis(map: JSONObject?, title: String): String? {
        if (map == null || title.isBlank()) return null
        val normalized = normalizeSynopsisName(title).replace(" ", "-")
        val compact = normalized.filter { it.isLetterOrDigit() }
        val keys = map.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.startsWith("poster:", true) || key.startsWith("banner:", true)) continue
            val normalizedKey = normalizeSynopsisName(key).replace(" ", "-")
            val exact = normalizedKey == normalized ||
                normalizedKey == normalized.replace("-", " ") ||
                normalizedKey == normalized.replace("-", "_")
            val tolerant = compact.isNotBlank() &&
                normalizedKey.filter { it.isLetterOrDigit() } == compact
            if (exact || tolerant) {
                val value = map.opt(key)
                val text = when (value) {
                    is String -> value.trim()
                    is JSONObject -> value.optString("sinopsis",
                        value.optString("descripcion", value.optString("description", value.optString("texto")))).trim()
                    else -> ""
                }
                if (text.isNotBlank() && text != SYNOPSIS_DEFAULT) {
                    android.util.Log.d("SegoviaMetadata", "Sinopsis asociada: " + title + " -> " + key)
                    return text
                }
            }
        }
        android.util.Log.w("SegoviaMetadata", "No se encontró sinopsis para '" + title + "'. Claves=" + map.length())
        return null
    }

    private fun normalizeSynopsisName(value: String): String {
        val noAccents = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
        return noAccents
            .substringBefore("(")
            .removePrefix("#")
            .trim()
            .lowercase(java.util.Locale.ROOT)
            .replace(Regex("\\.(mp4|mkv|avi|mov|webm|m4v|ts|m2ts|jpg|jpeg|png|webp)$", RegexOption.IGNORE_CASE), "")
            .replace(".", " ")
            .replace("_", " ")
            .replace("-", " ")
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
            .putBoolean("cache_metadata_ready", true)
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
