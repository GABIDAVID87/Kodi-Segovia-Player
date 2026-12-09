package com.segovia.kodiplayer

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle

/**
 * Recibe videos desde gestores de archivos y los entrega al reproductor Kodi integrado.
 * Esta Activity no es la pantalla de inicio de la aplicación.
 */
class IncomingVideoActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val source = intent
        val uri = source.data
            ?: source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            ?: source.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            ?: source.getStringExtra(Intent.EXTRA_STREAM)?.let {
                runCatching { Uri.parse(it) }.getOrNull()
            }

        if (uri == null || uri.scheme !in listOf("content", "file", "http", "https")) {
            finish()
            return
        }

        val title = source.getStringExtra(Intent.EXTRA_TITLE)
            ?: source.getStringExtra(Intent.EXTRA_SUBJECT)
            ?: uri.lastPathSegment
            ?: "Reproduciendo"

        val playerIntent = Intent(this, VideoPlayerActivity::class.java).apply {
            setDataAndType(uri, source.type?.takeIf { it.startsWith("video/") } ?: "video/*")
            putExtra(Intent.EXTRA_TITLE, title)
            // Reenviar al reproductor los permisos temporales concedidos por el gestor.
            addFlags(source.flags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                ))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            source.clipData?.let { clipData = it }
        }

        startActivity(playerIntent)
        finish()
    }
}
