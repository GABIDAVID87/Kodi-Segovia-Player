package com.segovia.tv.ui

import android.app.Activity
import android.graphics.Color
import android.util.Log
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.segovia.tv.data.GoogleDriveMetadataBridge
import java.io.File
import java.util.concurrent.Executors

object ImageLoader {

    private const val TAG = "SegoviaMetadata"
    private val driveExecutor = Executors.newFixedThreadPool(3)

    private fun placeholder() = UiUtils.rounded(Color.parseColor("#111827"), 8f)
    private fun errorDrawable() = UiUtils.rounded(Color.parseColor("#1F2937"), 8f)

    fun load(
        activity: Activity,
        url: String,
        image: ImageView,
        token: String? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        image.setTag(url)

        if (url.isBlank()) {
            image.setImageDrawable(placeholder())
            return
        }

        if (!url.startsWith("driveasset://", ignoreCase = true)) {
            val manager = Glide.with(activity)
            val request = if (url.contains("googleapis.com") && !token.isNullOrEmpty()) {
                manager.load(
                    GlideUrl(
                        url,
                        LazyHeaders.Builder()
                            .addHeader("Authorization", "Bearer $token")
                            .build()
                    )
                )
            } else {
                manager.load(url)
            }
            request.diskCacheStrategy(DiskCacheStrategy.ALL)
                .placeholder(placeholder())
                .error(errorDrawable())
                .into(image)
            return
        }

        // La descarga empieza al enlazar la tarjeta (no depende de listeners
        // de visibilidad que pueden perderse cuando RecyclerView recicla la vista).
        // El pool limita la concurrencia y solo se solicitan imágenes de tarjetas enlazadas.
        image.setImageDrawable(placeholder())
        driveExecutor.execute {
            try {
                val file: File? = GoogleDriveMetadataBridge(activity).resolveImageUri(url)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || image.tag != url) return@runOnUiThread
                    if (file != null && file.exists() && file.length() > 0L) {
                        Glide.with(activity)
                            .load(file)
                            .diskCacheStrategy(DiskCacheStrategy.ALL)
                            .placeholder(placeholder())
                            .error(errorDrawable())
                            .into(image)
                        Log.d(TAG, "Imagen Drive cargada: ${file.name} (${file.length()} bytes)")
                    } else {
                        Log.e(TAG, "Drive no devolvió archivo para $url")
                        image.setImageDrawable(errorDrawable())
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error cargando imagen Drive $url", e)
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed && image.tag == url) {
                        image.setImageDrawable(errorDrawable())
                    }
                }
            }
        }
    }
}
