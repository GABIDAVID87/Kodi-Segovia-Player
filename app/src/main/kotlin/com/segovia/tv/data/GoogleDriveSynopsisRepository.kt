package com.segovia.tv.data

import android.content.Context
import org.json.JSONObject

/**
 * Compatibilidad temporal con llamadas antiguas.
 *
 * La sincronización autenticada de Google Drive se ejecuta en GitHub Actions.
 * La aplicación consume el manifiesto público generado por esa sincronización;
 * no debe contener claves privadas ni credenciales de la cuenta de servicio.
 */
@Deprecated("Los metadatos se obtienen mediante GoogleDriveMetadataBridge.")
internal class GoogleDriveSynopsisRepository(context: Context) {
    private val metadataBridge = GoogleDriveMetadataBridge(context)

    fun downloadSynopsisMap(): JSONObject =
        metadataBridge.downloadMetadataMap()
}
