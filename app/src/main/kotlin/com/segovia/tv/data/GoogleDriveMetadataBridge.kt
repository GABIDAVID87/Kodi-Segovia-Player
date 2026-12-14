package com.segovia.tv.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Combina el catálogo de vídeo del Worker con el manifiesto público de metadatos.
 *
 * Segovia-TV-Metadata ya sincroniza desde Google Drive con la cuenta de servicio
 * y publica las URLs públicas de posters, banners y los JSON de temporadas.
 * La app consume ese manifiesto: no necesita consultar Drive ni llevar una
 * clave privada dentro del APK.
 */
internal class GoogleDriveMetadataBridge(private val context: Context) {
    companion object {
        private const val TAG = "SegoviaMetadata"
        private const val MANIFEST_URL =
            "https://raw.githubusercontent.com/GABIDAVID87/Segovia-TV-Metadata/main/manifest.json"
        private const val CONNECT_TIMEOUT = 15000
        private const val READ_TIMEOUT = 25000
    }

    fun downloadMetadataMap(): JSONObject {
        val manifest = downloadJson(MANIFEST_URL)
        val result = JSONObject()
        val synopsisJobs = mutableListOf<Callable<Pair<String, String>?>>()

        indexEntries(
            manifest.optJSONArray("peliculas") ?: JSONArray(),
            result,
            synopsisJobs,
            isSeries = false
        )
        indexEntries(
            manifest.optJSONArray("series") ?: JSONArray(),
            result,
            synopsisJobs,
            isSeries = true
        )

        // Las sinopsis generales son archivos TXT separados. Se descargan en
        // paralelo con un límite pequeño para no saturar la red ni GitHub.
        val executor = Executors.newFixedThreadPool(6)
        try {
            for (future in executor.invokeAll(synopsisJobs)) {
                try {
                    val item = future.get() ?: continue
                    if (item.second.isNotBlank()) result.put(item.first, item.second)
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo descargar una sinopsis del manifiesto", e)
                }
            }
        } finally {
            executor.shutdown()
        }

        val fileCount = manifest.optInt("filesCount")
        val movieCount = manifest.optJSONArray("peliculas")?.length() ?: 0
        val seriesCount = manifest.optJSONArray("series")?.length() ?: 0
        Log.i(
            TAG,
            "Manifiesto cargado: $fileCount archivos, $movieCount películas, " +
                "$seriesCount series, ${result.length()} claves de metadatos"
        )
        return result
    }

    private fun indexEntries(
        entries: JSONArray,
        result: JSONObject,
        synopsisJobs: MutableList<Callable<Pair<String, String>?>>,
        isSeries: Boolean
    ) {
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val title = entry.optString("nombre").trim()
            if (title.isBlank()) continue

            val baseKey = normalizeName(title)
            putAsset(result, "poster:", baseKey, entry.optJSONObject("poster"))
            putAsset(result, "banner:", baseKey, entry.optJSONObject("banner"))

            val synopsisUrl = entry.optJSONObject("sinopsis")?.optString("url").orEmpty()
            if (synopsisUrl.startsWith("https://")) {
                synopsisJobs.add(Callable {
                    try {
                        val text = downloadText(synopsisUrl).removePrefix("\uFEFF").trim()
                        baseKey to text
                    } catch (e: Exception) {
                        Log.w(TAG, "Sinopsis no disponible para $title", e)
                        null
                    }
                })
            }

            if (!isSeries) continue

            val seasons = entry.optJSONArray("temporadas") ?: JSONArray()
            val isSpecial = title.trimStart().startsWith("#")
            for (seasonIndex in 0 until seasons.length()) {
                val season = seasons.optJSONObject(seasonIndex) ?: continue
                val number = season.optInt("numero", seasonIndex + 1)
                if (number <= 0) continue

                val seasonKey = "$baseKey-s${number.toString().padStart(2, '0')}"
                putAsset(result, "poster:", seasonKey, season.optJSONObject("poster"))

                // ContentRepository espera un JSONObject cuyas claves son los
                // números reales de episodio (por ejemplo 36, 37... en series
                // especiales) y cuyos valores contienen titulo/sinopsis.
                val episodeMap = JSONObject()
                val episodes = season.optJSONArray("episodios") ?: JSONArray()
                for (episodeIndex in 0 until episodes.length()) {
                    val episode = episodes.optJSONObject(episodeIndex) ?: continue
                    val episodeNumber = episode.optString("numero")
                        .ifBlank { (episodeIndex + 1).toString() }
                    val episodeTitle = episode.optString("titulo").trim()
                    val episodeSynopsis = episode.optString("sinopsis").trim()
                    episodeMap.put(
                        episodeNumber,
                        JSONObject()
                            .put("titulo", episodeTitle)
                            .put("sinopsis", episodeSynopsis)
                    )
                }

                val synopsisKey = if (isSpecial) "#$seasonKey" else seasonKey
                result.put(synopsisKey, episodeMap)
            }
        }
    }

    private fun putAsset(
        result: JSONObject,
        prefix: String,
        normalizedTitle: String,
        asset: JSONObject?
    ) {
        val url = asset?.optString("url")?.trim().orEmpty()
        if (url.startsWith("https://")) {
            result.put(prefix + normalizedTitle, url)
        }
    }

    private fun downloadJson(url: String): JSONObject {
        return JSONObject(downloadText(url))
    }

    private fun downloadText(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            connection.setRequestProperty("Cache-Control", "no-cache")

            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Metadatos HTTP $code: $url")
            }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun normalizeName(value: String): String {
        val noAccents = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
        return noAccents
            .substringBefore("(")
            .removePrefix("#")
            .trim()
            .lowercase(Locale.ROOT)
            .replace(
                Regex("\\.(mp4|mkv|avi|mov|webm|m4v|ts|m2ts|jpg|jpeg|png|webp|txt|json)$", RegexOption.IGNORE_CASE),
                ""
            )
            .replace(".", " ")
            .replace("_", " ")
            .replace("-", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(" ", "-")
    }
}
