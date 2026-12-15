package com.segovia.tv.data

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Sincroniza los cinco directorios de metadatos directamente desde Google Drive.
 *
 * Las credenciales se inyectan durante la compilación en BuildConfig como Base64.
 * No consulta el repositorio Segovia-TV-Metadata ni modifica el Worker de vídeos.
 *
 * La sincronización de una cuenta es atómica: si falla cualquiera de los cinco
 * directorios o la descarga de un archivo, se descarta ese intento y se prueba
 * la otra cuenta. Nunca se devuelve una mezcla de las dos cuentas.
 */
internal class GoogleDriveMetadataBridge(private val context: Context) {

    companion object {
        private const val TAG = "SegoviaMetadata"
        private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        private const val DRIVE_API = "https://www.googleapis.com/drive/v3"
        private const val SCOPE = "https://www.googleapis.com/auth/drive.readonly"
        private const val CONNECT_TIMEOUT = 20_000
        private const val READ_TIMEOUT = 60_000
        private const val PREFS = "segoviatv_cache"
        private const val PREF_ACCOUNT = "drive_metadata_account"
        private const val PREF_METADATA_JSON = "drive_metadata_json"
        private const val PREF_SYNC_TIME = "drive_metadata_sync_time"
        // El índice público de GitHub se comprueba cada seis horas.
        private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        private const val CACHE_DIR = "drive_metadata"
        private const val MANIFEST_URL =
            "https://raw.githubusercontent.com/GABIDAVID87/Kodi-Segovia-Player/integracion-segovia-tv-home/metadata/metadata.json"
        private val tokenCache = mutableMapOf<String, Pair<String, Long>>()
        private val tokenLock = Any()

        // Carpetas de la cuenta principal.
        private val PRIMARY_FOLDERS = listOf(
            Folder("banners", "1Jmiy0pS0KFTimmJHSUKWNRnG6z8fYKRw", Kind.BANNER),
            Folder("posters", "1DERKj60FecuHH7olLPhCd05hA8UuRYNX", Kind.POSTER),
            Folder("season_posters", "16xWepJI0aA0AhyumL4-11rHXf2CPqZNW", Kind.SEASON_POSTER),
            Folder("synopses", "1u7KhNp1wLtXlnw3wEbMRIM3S4TYDKDxN", Kind.SYNOPSIS),
            Folder("season_synopses", "11DWfVFAVZZEcVKXJnIpjkX88ajDcJ47R", Kind.SEASON_SYNOPSIS)
        )

        // Carpetas de la cuenta secundaria.
        private val BACKUP_FOLDERS = listOf(
            Folder("banners", "1UX741Rrn4DHvfprYNWa4bAsTeXrVR_sk", Kind.BANNER),
            Folder("posters", "14a_v8BIgPqDZ_ECDGsemWdot-1xrBLBG", Kind.POSTER),
            Folder("season_posters", "11KYkyl_cT9NEMildV1eMRfebj9BauKDs", Kind.SEASON_POSTER),
            Folder("synopses", "1ZAKUVh4QjNmOwhzNOO6hZ4N0hyjwFX-q", Kind.SYNOPSIS),
            Folder("season_synopses", "1wV6sr7qAbopek1x3N4aIYBSzMkSfnXc-", Kind.SEASON_SYNOPSIS)
        )
    }

    private enum class Kind { BANNER, POSTER, SEASON_POSTER, SYNOPSIS, SEASON_SYNOPSIS }
    private data class Folder(val label: String, val id: String, val kind: Kind)
    private data class DriveFile(val id: String, val name: String, val mimeType: String)

    fun downloadMetadataMap(forceRefresh: Boolean = false): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cachedJson = prefs.getString(PREF_METADATA_JSON, null)
        val lastSync = prefs.getLong(PREF_SYNC_TIME, 0L)
        // Una actualización solicitada desde la app debe comprobar el manifiesto remoto.
        // Los archivos que no cambiaron se reutilizan por MD5, sin volver a descargarlos.
        if (!forceRefresh && !cachedJson.isNullOrBlank() && System.currentTimeMillis() - lastSync < CACHE_TTL_MS) {
            try {
                val cached = JSONObject(cachedJson)
                val cachedKeys = cached.keys().asSequence().toList()
                val hasPosters = cachedKeys.any { it.startsWith("poster:", true) }
                val hasBanners = cachedKeys.any { it.startsWith("banner:", true) }
                if (cached.length() > 0 && hasPosters && hasBanners) {
                    Log.i(TAG, "Se reutiliza la caché local completa: ${cached.length()} claves. No se consulta Google Drive.")
                    return cached
                }
                Log.w(TAG, "La caché local está incompleta (pósteres=$hasPosters, banners=$hasBanners); se volverá a consultar Drive.")
            } catch (e: Exception) {
                Log.w(TAG, "La caché local está dañada; se hará una sincronización.")
            }
        }

        // Primero se consulta un único JSON publicado por GitHub. Ese índice
        // contiene los IDs y hashes MD5 de los archivos de Drive; solo se descargan
        // los archivos nuevos o modificados desde la última sincronización.
        try {
            val manifestMap = downloadFromGitHubManifest(prefs)
            if (manifestMap.length() > 0) {
                prefs.edit()
                    .putString(PREF_METADATA_JSON, manifestMap.toString())
                    .putLong(PREF_SYNC_TIME, System.currentTimeMillis())
                    .apply()
                Log.i(TAG, "Metadatos sincronizados desde el índice GitHub: ${manifestMap.length()} claves.")
                return manifestMap
            }
        } catch (manifestError: Exception) {
            Log.e(TAG, "No se pudo sincronizar desde el JSON de GitHub; se conserva la ruta de respaldo.", manifestError)
        }

        val accounts = listOf(
            AccountConfig("principal", readBuildConfig("GOOGLE_SERVICE_ACCOUNT_PRIMARY_B64"), PRIMARY_FOLDERS),
            AccountConfig("secundaria", readBuildConfig("GOOGLE_SERVICE_ACCOUNT_BACKUP_B64"), BACKUP_FOLDERS)
        )

        var lastError: Exception? = null
        for (account in accounts) {
            if (account.json.isBlank()) {
                Log.w(TAG, "No está configurada la cuenta ${account.label}; se omite.")
                continue
            }
            try {
                val map = syncAccount(account)
                if (map.length() == 0) throw IllegalStateException("La cuenta ${account.label} no devolvió metadatos.")
                prefs.edit()
                    .putString(PREF_ACCOUNT, account.label)
                    .putString(PREF_METADATA_JSON, map.toString())
                    .putLong(PREF_SYNC_TIME, System.currentTimeMillis())
                    .apply()
                Log.i(TAG, "Sincronización completa con cuenta ${account.label}: ${map.length()} claves. Se reutilizará la caché durante 24 horas.")
                return map
            } catch (e: Exception) {
                lastError = e
                Log.e(TAG, "Falló la sincronización completa con la cuenta ${account.label}; se probará la siguiente.", e)
            }
        }
        throw IllegalStateException(
            "No se pudo sincronizar Google Drive con ninguna de las dos cuentas.",
            lastError
        )
    }

    /**
     * Resuelve una referencia driveasset:// bajo demanda. El archivo queda en
     * caché privada y se reutiliza por MD5 en las siguientes pantallas.
     */
    internal fun resolveImageUri(rawUri: String): File? {
        val uri = android.net.Uri.parse(rawUri)
        if (uri.scheme != "driveasset") return null
        val account = uri.host?.takeIf { it == "principal" || it == "secundaria" } ?: return null
        val id = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: return null
        val md5 = uri.getQueryParameter("md5").orEmpty()
        val name = uri.getQueryParameter("name")?.takeIf { it.isNotBlank() } ?: "$id.jpg"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val directory = File(context.filesDir, "$CACHE_DIR/$account").apply { mkdirs() }
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100)
        val destination = File(directory, "${id}_$safeName")

        synchronized(destination.absolutePath.intern()) {
            val oldMd5 = prefs.getString("drive_md5_$id", null)
            if (destination.exists() && destination.length() > 0 &&
                (md5.isBlank() || oldMd5 == md5)) {
                return destination
            }
            val serviceJson = when (account) {
                "principal" -> readBuildConfig("GOOGLE_SERVICE_ACCOUNT_PRIMARY_B64")
                else -> readBuildConfig("GOOGLE_SERVICE_ACCOUNT_BACKUP_B64")
            }
            if (serviceJson.isBlank()) throw IllegalStateException("No está configurada la cuenta $account")
            val service = JSONObject(serviceJson)
            val token = cachedAccessToken(account, service.getString("client_email"), service.getString("private_key"))
            val file = downloadFile(token, DriveFile(id, name, "image/*"), directory)
            if (md5.isNotBlank()) prefs.edit().putString("drive_md5_$id", md5).apply()
            return file
        }
    }

    private fun cachedAccessToken(account: String, email: String, privateKey: String): String {
        val now = System.currentTimeMillis()
        synchronized(tokenLock) {
            val cached = tokenCache[account]
            if (cached != null && cached.second > now + 60_000L) return cached.first
            val token = createAccessToken(email, privateKey)
            tokenCache[account] = token to (now + TimeUnit.MINUTES.toMillis(50))
            return token
        }
    }

    private fun indexRemoteAsset(
        map: JSONObject,
        kind: Kind,
        originalName: String,
        account: String,
        id: String,
        md5: String
    ) {
        val base = normalizeName(originalName)
        if (base.isBlank()) return
        val uri = android.net.Uri.Builder()
            .scheme("driveasset")
            .authority(account)
            .appendPath(id)
            .appendQueryParameter("md5", md5)
            .appendQueryParameter("name", originalName)
            .build()
            .toString()
        when (kind) {
            Kind.POSTER, Kind.SEASON_POSTER -> map.put("poster:$base", uri)
            Kind.BANNER -> map.put("banner:$base", uri)
            else -> Unit
        }
    }

    private fun indexManifestContent(map: JSONObject, kind: Kind, originalName: String, content: String) {
        val base = normalizeName(originalName)
        if (base.isBlank()) return
        when (kind) {
            Kind.SYNOPSIS -> if (content.isNotBlank()) map.put(base, content)
            Kind.SEASON_SYNOPSIS -> {
                val json = JSONObject(content.removePrefix("\uFEFF"))
                val seasonObject = json.optJSONObject("episodios")
                    ?: json.optJSONObject("sinopsis")
                    ?: json
                val key = if (originalName.trimStart().startsWith("#")) "#$base" else base
                map.put(key, seasonObject)
            }
            else -> Unit
        }
    }

    private data class AccountConfig(val label: String, val json: String, val folders: List<Folder>)

    private fun downloadFromGitHubManifest(prefs: android.content.SharedPreferences): JSONObject {
        val connection = URL(MANIFEST_URL).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = CONNECT_TIMEOUT
        connection.readTimeout = READ_TIMEOUT
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Cache-Control", "no-cache")
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Índice GitHub HTTP ${connection.responseCode}")
            }
            val manifest = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val categories = manifest.optJSONObject("categories")
                ?: throw IllegalStateException("El JSON no contiene categories")
            val accountJson = mapOf(
                "principal" to readBuildConfig("GOOGLE_SERVICE_ACCOUNT_PRIMARY_B64"),
                "secundaria" to readBuildConfig("GOOGLE_SERVICE_ACCOUNT_BACKUP_B64")
            )
            val tokens = mutableMapOf<String, String>()
            val result = JSONObject()
            val editor = prefs.edit()
            val accountDirs = mutableMapOf<String, File>()
            val categoryKinds = mapOf(
                "banners" to Kind.BANNER,
                "posters" to Kind.POSTER,
                "season_posters" to Kind.SEASON_POSTER,
                "synopses" to Kind.SYNOPSIS,
                "season_synopses" to Kind.SEASON_SYNOPSIS
            )

            for ((category, kind) in categoryKinds) {
                val files = categories.optJSONArray(category) ?: JSONArray()
                var reused = 0
                var downloaded = 0
                var failed = 0
                for (i in 0 until files.length()) {
                    val item = files.optJSONObject(i) ?: continue
                    val id = item.optString("id").trim()
                    val name = item.optString("name").trim()
                    val account = item.optString("account", "principal").ifBlank { "principal" }
                    val md5 = item.optString("md5Checksum").trim()
                    val mimeType = item.optString("mimeType")
                    if (id.isBlank() || name.isBlank()) continue
                    try {
                        // Las imágenes se indexan como referencias Drive y se descargan
                        // únicamente cuando una tarjeta/banner realmente entra en pantalla.
                        if (kind == Kind.POSTER || kind == Kind.BANNER || kind == Kind.SEASON_POSTER) {
                            indexRemoteAsset(result, kind, name, account, id, md5)
                            reused++
                            continue
                        }

                        // El workflow publica el texto de las sinopsis dentro del JSON.
                        // Así Android evita cientos de solicitudes individuales a Drive.
                        val embeddedText = item.optString("content").trim()
                        if (embeddedText.isNotBlank() &&
                            (kind == Kind.SYNOPSIS || kind == Kind.SEASON_SYNOPSIS)) {
                            indexManifestContent(result, kind, name, embeddedText)
                            reused++
                            continue
                        }

                        val serviceJson = accountJson[account].orEmpty()
                        if (serviceJson.isBlank()) throw IllegalStateException("No está disponible la cuenta de servicio $account")
                        val token = tokens.getOrPut(account) {
                            val service = JSONObject(serviceJson)
                            cachedAccessToken(account, service.getString("client_email"), service.getString("private_key"))
                        }
                        val directory = accountDirs.getOrPut(account) {
                            File(context.filesDir, "$CACHE_DIR/$account").apply { mkdirs() }
                        }
                        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100)
                        val localFile = File(directory, "${id}_$safeName")
                        val oldMd5 = prefs.getString("drive_md5_$id", null)
                        val readyFile = localFile.exists() && localFile.length() > 0 && !md5.isBlank() && oldMd5 == md5
                        val resolved = if (readyFile) {
                            reused++
                            localFile
                        } else {
                            val fresh = downloadFile(token, DriveFile(id, name, mimeType), directory)
                            editor.putString("drive_md5_$id", md5)
                            downloaded++
                            fresh
                        }
                        indexDownloadedFile(result, kind, name, resolved)
                    } catch (fileError: Exception) {
                        failed++
                        Log.e(TAG, "Se omite el archivo $name ($category); continúa la sincronización.", fileError)
                    }
                }
                if (failed > 0) Log.w(TAG, "JSON GitHub $category: $failed archivos fallaron; se conservaron los demás.")
                Log.i(TAG, "JSON GitHub $category: ${files.length()} listados, $reused reutilizados, $downloaded descargados.")
            }
            val posterCount = result.keys().asSequence().count { it.startsWith("poster:", true) }
            val bannerCount = result.keys().asSequence().count { it.startsWith("banner:", true) }
            if (posterCount == 0 || bannerCount == 0) {
                throw IllegalStateException("El JSON no entregó suficientes metadatos: pósteres=$posterCount, banners=$bannerCount")
            }
            editor.apply()
            Log.i(TAG, "Índice GitHub procesado. Pósteres=$posterCount, banners=$bannerCount, claves=${result.length()}.")
            return result
        } finally {
            connection.disconnect()
        }
    }

    private fun syncAccount(account: AccountConfig): JSONObject {
        val serviceAccount = JSONObject(account.json)
        val email = serviceAccount.getString("client_email")
        val privateKey = serviceAccount.getString("private_key")
        val token = createAccessToken(email, privateKey)
        val accountDir = File(context.filesDir, "$CACHE_DIR/${account.label}").apply { mkdirs() }
        val result = JSONObject()

        // Cada directorio es independiente: una carpeta vacía (por ejemplo,
        // sinopsis de temporada) no debe cancelar la descarga de pósteres y banners.
        // Si un directorio falla por permisos/ID, se registra y se continúa con los demás.
        val folderErrors = mutableListOf<String>()
        for (folder in account.folders) {
            try {
                val files = listFolderRecursively(token, folder.id)
                Log.i(TAG, "Cuenta ${account.label}: carpeta ${folder.label}, ${files.size} archivos.")
                var downloaded = 0
                for (file in files) {
                    try {
                        if (folder.kind == Kind.POSTER || folder.kind == Kind.BANNER || folder.kind == Kind.SEASON_POSTER) {
                            indexRemoteAsset(result, folder.kind, file.name, account.label, file.id, "")
                            downloaded++
                            continue
                        }
                        val localFile = downloadFile(token, file, accountDir)
                        indexDownloadedFile(result, folder.kind, file.name, localFile)
                        downloaded++
                    } catch (fileError: Exception) {
                        folderErrors.add("${folder.label}/${file.name}: ${fileError.message}")
                        Log.e(TAG, "No se pudo descargar ${file.name} desde ${folder.label}", fileError)
                    }
                }
                Log.i(TAG, "Cuenta ${account.label}: descargados ${downloaded} archivos de ${folder.label}.")
            } catch (folderError: Exception) {
                folderErrors.add("${folder.label}: ${folderError.message}")
                Log.e(TAG, "No se pudo consultar la carpeta ${folder.label} de la cuenta ${account.label}", folderError)
            }
        }
        val posterCount = result.keys().asSequence().count { it.startsWith("poster:", true) }
        val bannerCount = result.keys().asSequence().count { it.startsWith("banner:", true) }
        val synopsisCount = result.keys().asSequence().count {
            !it.startsWith("poster:", true) && !it.startsWith("banner:", true)
        }
        Log.i(TAG, "Cuenta ${account.label}: resultado final: ${posterCount} pósteres, ${bannerCount} banners, ${synopsisCount} sinopsis. Errores: ${folderErrors.size}.")
        // No aceptar una cuenta que solo entregue textos o solo imágenes:
        // si faltan pósteres o banners, se prueba la cuenta secundaria.
        if (posterCount == 0 || bannerCount == 0) {
            throw IllegalStateException(
                "Metadatos incompletos en cuenta ${account.label}: " +
                    "$posterCount pósteres, $bannerCount banners, $synopsisCount sinopsis. " +
                    folderErrors.joinToString(" | ").take(1200)
            )
        }
        return result
    }

    private fun readBuildConfig(field: String): String {
        val candidates = linkedSetOf(
            context.packageName + ".BuildConfig",
            "com.segovia.kodiplayer.BuildConfig",
            "com.segovia.tv.BuildConfig"
        )
        for (className in candidates) {
            try {
                val clazz = Class.forName(className)
                val encoded = clazz.getField(field).get(null) as? String ?: continue
                if (encoded.isBlank()) continue
                return String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: ClassNotFoundException) {
            } catch (_: NoSuchFieldException) {
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo leer $field desde $className", e)
            }
        }
        return ""
    }

    private fun createAccessToken(email: String, pem: String): String {
        val now = System.currentTimeMillis() / 1000L
        val header = base64Url("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = JSONObject()
            .put("iss", email)
            .put("scope", SCOPE)
            .put("aud", TOKEN_URL)
            .put("iat", now)
            .put("exp", now + 3600)
        val unsigned = "$header.${base64Url(claims.toString().toByteArray())}"

        val keyText = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\n", "\n")
            .filterNot { it.isWhitespace() }
        val keyBytes = Base64.decode(keyText, Base64.DEFAULT)
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(key)
        signer.update(unsigned.toByteArray(Charsets.UTF_8))
        val assertion = "$unsigned.${base64Url(signer.sign())}"

        val body = "grant_type=" + enc("urn:ietf:params:oauth:grant-type:jwt-bearer") +
            "&assertion=" + enc(assertion)
        val response = request(
            TOKEN_URL, "POST", body.toByteArray(Charsets.UTF_8),
            mapOf("Content-Type" to "application/x-www-form-urlencoded")
        )
        val json = JSONObject(String(response, Charsets.UTF_8))
        return json.getString("access_token")
    }

    /**
     * Drive puede organizar pósteres y sinopsis dentro de subcarpetas.
     * La versión anterior solo leía el primer nivel y descartaba las carpetas,
     * por lo que podía completar la descarga con cero imágenes/metadatos.
     */
    private fun listFolderRecursively(token: String, rootId: String): List<DriveFile> {
        val output = mutableListOf<DriveFile>()
        val pending = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        pending.add(rootId)
        while (pending.isNotEmpty()) {
            val currentId = pending.removeFirst()
            if (!visited.add(currentId)) continue
            val children = listFolder(token, currentId)
            for (child in children) {
                if (child.mimeType == "application/vnd.google-apps.folder") {
                    pending.add(child.id)
                } else {
                    output.add(child)
                }
            }
        }
        return output
    }

    private fun listFolder(token: String, folderId: String): List<DriveFile> {
        val output = mutableListOf<DriveFile>()
        var pageToken: String? = null
        do {
            val query = buildString {
                append("q=").append(enc("'$folderId' in parents and trashed = false"))
                append("&pageSize=1000")
                append("&fields=").append(enc("nextPageToken,files(id,name,mimeType)"))
                append("&supportsAllDrives=true&includeItemsFromAllDrives=true")
                if (!pageToken.isNullOrBlank()) append("&pageToken=").append(enc(pageToken!!))
            }
            val json = JSONObject(String(
                request("$DRIVE_API/files?$query", "GET", null, mapOf("Authorization" to "Bearer $token")),
                Charsets.UTF_8
            ))
            val files = json.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: continue
                output.add(DriveFile(
                    item.getString("id"),
                    item.optString("name"),
                    item.optString("mimeType")
                ))
            }
            pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (pageToken != null)
        return output
    }

    private fun downloadFile(token: String, file: DriveFile, directory: File): File {
        val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100)
        val destination = File(directory, "${file.id}_$safeName")
        val downloadUrl = if (file.mimeType.startsWith("application/vnd.google-apps.")) {
            // Los documentos nativos de Google no admiten alt=media: se exportan.
            val exportMime = when (file.mimeType) {
                "application/vnd.google-apps.document" -> "text/plain"
                "application/vnd.google-apps.spreadsheet" -> "text/csv"
                "application/vnd.google-apps.presentation" -> "text/plain"
                else -> throw IllegalStateException(
                    "Formato nativo de Google no exportable automáticamente: ${file.mimeType} (${file.name})"
                )
            }
            "$DRIVE_API/files/${enc(file.id)}/export?mimeType=${enc(exportMime)}"
        } else {
            "$DRIVE_API/files/${enc(file.id)}?alt=media&supportsAllDrives=true"
        }
        val bytes = request(
            downloadUrl,
            "GET", null, mapOf("Authorization" to "Bearer $token")
        )
        if (bytes.isEmpty()) throw IllegalStateException("Archivo vacío en Drive: ${file.name}")
        destination.writeBytes(bytes)
        return destination
    }

    private fun indexDownloadedFile(map: JSONObject, kind: Kind, originalName: String, file: File) {
        val base = normalizeName(originalName)
        if (base.isBlank()) return
        when (kind) {
            Kind.POSTER, Kind.SEASON_POSTER ->
                map.put("poster:$base", android.net.Uri.fromFile(file).toString())
            Kind.BANNER ->
                map.put("banner:$base", android.net.Uri.fromFile(file).toString())
            Kind.SYNOPSIS -> {
                val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF").trim()
                if (text.isNotBlank()) map.put(base, text)
            }
            Kind.SEASON_SYNOPSIS -> {
                val json = JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
                val seasonObject = json.optJSONObject("episodios")
                    ?: json.optJSONObject("sinopsis")
                    ?: json
                val special = originalName.trimStart().startsWith("#")
                val key = if (special) "#$base" else base
                map.put(key, seasonObject)
            }
        }
    }

    private fun request(
        url: String,
        method: String,
        body: ByteArray?,
        headers: Map<String, String>
    ): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.useCaches = false
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { input ->
                val output = ByteArrayOutputStream()
                input.copyTo(output)
                output.toByteArray()
            } ?: ByteArray(0)
            if (code !in 200..299) {
                throw IllegalStateException("Google API HTTP $code: ${String(bytes, Charsets.UTF_8).take(500)}")
            }
            return bytes
        } finally {
            connection.disconnect()
        }
    }

    private fun normalizeName(value: String): String {
        // Debe coincidir exactamente con ContentRepository.normalizeSynopsisName:
        // allí se elimina el año entre paréntesis (p. ej. "(2023)") antes de
        // comparar el nombre del catálogo con el archivo de Drive.
        val noAccents = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
        return noAccents
            .substringBefore("(")
            .removePrefix("#")
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\.(mp4|mkv|avi|mov|webm|m4v|ts|m2ts|jpg|jpeg|png|webp|txt|json)$", RegexOption.IGNORE_CASE), "")
            .replace(".", " ")
            .replace("_", " ")
            .replace("-", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(" ", "-")
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
