package com.segovia.tv.data

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.text.Normalizer
import java.util.Locale

/**
 * Reutiliza el acceso autenticado de GoogleDriveSynopsisRepository sin duplicar
 * ni mover las credenciales. Lee las tres carpetas reales de metadatos.
 */
internal class GoogleDriveMetadataBridge {
    companion object {
        private const val TAG = "SegoviaMetadata"
        private const val SYNOPSIS_FOLDER_ID = "1u7KhNp1wLtXlnw3wEbMRIM3S4TYDKDxN"
        private const val POSTERS_FOLDER_ID = "1DERKj60FecuHH7olLPhCd05hA8UuRYNX"
        private const val BANNERS_FOLDER_ID = "1Jmiy0pS0KFTimmJHSUKWNRnG6z8fYKRw"
        private const val DRIVE_IMAGE = "https://drive.google.com/uc?export=view&id="
    }

    fun downloadMetadataMap(): JSONObject {
        val drive = GoogleDriveSynopsisRepository()
        val result = JSONObject()
        val synopsisFiles = listFiles(drive, SYNOPSIS_FOLDER_ID)
        val posterFiles = listFiles(drive, POSTERS_FOLDER_ID)
        val bannerFiles = listFiles(drive, BANNERS_FOLDER_ID)

        for (file in synopsisFiles) {
            val rawName = file.optString("name")
            val baseName = rawName.substringBeforeLast('.', rawName)
            val content = invokeString(drive, "downloadFile",
                arrayOf(String::class.java, String::class.java),
                arrayOf(file.optString("id"), file.optString("mimeType")))
                .removePrefix("\uFEFF").trim()
            if (content.isBlank()) continue
            val key = normalize(baseName)
            try {
                result.put(key, JSONObject(content))
            } catch (_: Exception) {
                result.put(key, content)
            }
        }

        indexImages(result, posterFiles, "poster:")
        indexImages(result, bannerFiles, "banner:")
        Log.i(TAG, "Metadatos Drive: ${synopsisFiles.size} JSON, ${posterFiles.size} pósters, ${bannerFiles.size} banners")
        return result
    }

    private fun listFiles(drive: GoogleDriveSynopsisRepository, folderId: String): MutableList<JSONObject> {
        val output = mutableListOf<JSONObject>()
        invoke(drive, "listRecursively",
            arrayOf(String::class.java, String::class.java, MutableList::class.java),
            arrayOf(folderId, "", output))
        return output
    }

    private fun indexImages(result: JSONObject, files: List<JSONObject>, prefix: String) {
        for (file in files) {
            val id = file.optString("id").trim()
            if (id.isBlank()) continue
            val baseName = file.optString("name").substringBeforeLast('.', file.optString("name"))
            result.put(prefix + normalize(baseName), DRIVE_IMAGE + id)
        }
    }

    private fun invokeString(
        target: Any,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        args: Array<Any>
    ): String = invoke(target, methodName, parameterTypes, args) as? String
        ?: throw IllegalStateException("$methodName no devolvió texto")

    private fun invoke(
        target: Any,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        args: Array<Any>
    ): Any? {
        try {
            val method = target.javaClass.getDeclaredMethod(methodName, *parameterTypes)
            method.isAccessible = true
            return method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw (e.targetException ?: e)
        }
    }

    private fun normalize(value: String): String {
        val noAccents = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
        return noAccents.substringBefore("(")
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\.(mp4|mkv|avi|mov|webm|m4v|ts|m2ts|jpg|jpeg|png|webp)$", RegexOption.IGNORE_CASE), "")
            .replace("_", " ")
            .replace("-", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(" ", "-")
    }
}
