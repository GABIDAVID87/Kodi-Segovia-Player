package com.segovia.tv.ui

import android.app.Activity
import android.graphics.Color
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy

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

        // Las imágenes se reciben mediante URLs HTTP/HTTPS del Worker
        // (incluido el almacenamiento R2). No se resuelven referencias Drive.
        Glide.with(activity)
            .load(url)
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .placeholder(placeholder())
            .error(errorDrawable())
            .into(image)
    }
}
