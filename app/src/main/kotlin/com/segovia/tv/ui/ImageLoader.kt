package com.segovia.tv.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import android.view.ViewTreeObserver
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.segovia.tv.data.GoogleDriveMetadataBridge
import java.io.File
import kotlin.concurrent.thread

object ImageLoader {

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

        // Referencia remota de Drive: no se descarga hasta que el ImageView
        // está realmente visible. Esto evita bajar cientos de MB al abrir la grilla.
        if (url.startsWith("driveasset://", ignoreCase = true)) {
            image.setImageDrawable(placeholder())
            loadDriveAssetWhenVisible(activity, url, image)
            return
        }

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

        request
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .placeholder(placeholder())
            .error(errorDrawable())
            .into(image)
    }

    private fun loadDriveAssetWhenVisible(activity: Activity, url: String, image: ImageView) {
        var started = false
        lateinit var preDrawListener: ViewTreeObserver.OnPreDrawListener
        lateinit var scrollListener: ViewTreeObserver.OnScrollChangedListener

        fun removeListeners() {
            val observer = image.viewTreeObserver
            if (observer.isAlive) {
                try { observer.removeOnPreDrawListener(preDrawListener) } catch (_: Exception) {}
                try { observer.removeOnScrollChangedListener(scrollListener) } catch (_: Exception) {}
            }
        }

        fun tryStart() {
            if (started || image.tag != url || activity.isFinishing || activity.isDestroyed) return
            if (!image.isShown) return
            val visible = Rect()
            if (!image.getGlobalVisibleRect(visible) || visible.width() <= 0 || visible.height() <= 0) return

            started = true
            removeListeners()
            thread(name = "segovia-image-${url.hashCode()}") {
                try {
                    val file: File? = GoogleDriveMetadataBridge(activity).resolveImageUri(url)
                    activity.runOnUiThread {
                        if (image.tag != url || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        if (file != null && file.exists() && file.length() > 0) {
                            Glide.with(activity)
                                .load(file)
                                .diskCacheStrategy(DiskCacheStrategy.ALL)
                                .placeholder(placeholder())
                                .error(errorDrawable())
                                .into(image)
                        } else {
                            image.setImageDrawable(errorDrawable())
                        }
                    }
                } catch (e: Exception) {
                    Log.e("SegoviaMetadata", "No se pudo cargar la imagen Drive: $url", e)
                    activity.runOnUiThread {
                        if (image.tag == url && !activity.isFinishing && !activity.isDestroyed) {
                            image.setImageDrawable(errorDrawable())
                        }
                    }
                }
            }
        }

        preDrawListener = ViewTreeObserver.OnPreDrawListener {
            tryStart()
            true
        }
        scrollListener = ViewTreeObserver.OnScrollChangedListener { tryStart() }

        val observer = image.viewTreeObserver
        if (observer.isAlive) {
            observer.addOnPreDrawListener(preDrawListener)
            observer.addOnScrollChangedListener(scrollListener)
        }
        image.post { tryStart() }
    }
}
