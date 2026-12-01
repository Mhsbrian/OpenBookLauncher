/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import com.android.launcher3.icons.BaseIconFactory
import com.android.launcher3.icons.BaseIconFactory.IconOptions
import com.android.launcher3.icons.BitmapInfo

/**
 * An icon drawn as its artwork was made: a pack's bitmap or a picture a person chose, with no mask
 * and no plate.
 *
 * The icon factory wraps a non-adaptive icon into an adaptive one on a white plate, and with icon
 * shapes on draws it full-bleed for the shape to clip. As a [BitmapInfo.Extender], this drawable
 * replaces that result with its artwork drawn plain, without [BitmapInfo.FLAG_FULL_BLEED], so the
 * launcher draws it as it is on every surface, and the icon cache stores it that way.
 */
class ChosenIconDrawable(artwork: Drawable) : DrawableWrapper(artwork), BitmapInfo.Extender {

    override fun getUpdatedBitmapInfo(info: BitmapInfo, factory: BaseIconFactory): BitmapInfo {
        val artwork = drawable ?: return info
        val plain =
            factory.createBadgedIconBitmap(
                artwork,
                IconOptions()
                    .setWrapNonAdaptiveIcon(false)
                    .setDrawFullBleed(false)
                    .setAddShadows(false),
            )
        return info.copy(
            icon = plain.icon,
            color = plain.color,
            flags = info.flags and BitmapInfo.FLAG_FULL_BLEED.inv(),
        )
    }

    override fun drawForPersistence() {}

    companion object {
        /**
         * [artwork] as the launcher should take it: an adaptive icon stays adaptive, so the chosen
         * shape masks it as it masks the apps' own; anything else is drawn plain.
         */
        @JvmStatic
        fun of(artwork: Drawable): Drawable =
            if (artwork is AdaptiveIconDrawable) artwork else ChosenIconDrawable(artwork)
    }
}

/**
 * An app the pack has no icon for, drawn the pack's way: on [back], the app's own [icon] scaled by
 * [scale], with [mask]'s opaque pixels cut from it, and [upon] on top.
 */
class BackdropIconDrawable(
    private val back: Drawable,
    private val icon: Drawable,
    private val mask: Drawable?,
    private val upon: Drawable?,
    private val scale: Float,
) : Drawable() {

    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cutPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        back.bounds = b
        back.draw(canvas)

        // The app's icon and its cut on their own layer, so the cut doesn't reach the back.
        val w = b.width()
        val h = b.height()
        val layer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(layer)
        val inset = Rect(0, 0, w, h).apply { inset(((1 - scale) * w / 2).toInt(), ((1 - scale) * h / 2).toInt()) }
        icon.bounds = inset
        icon.draw(c)
        mask?.let { m ->
            val maskLayer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            m.setBounds(0, 0, w, h)
            m.draw(Canvas(maskLayer))
            c.drawBitmap(maskLayer, 0f, 0f, cutPaint)
            maskLayer.recycle()
        }
        canvas.drawBitmap(layer, b.left.toFloat(), b.top.toFloat(), layerPaint)
        layer.recycle()

        upon?.let {
            it.bounds = b
            it.draw(canvas)
        }
    }

    override fun getIntrinsicWidth() = back.intrinsicWidth

    override fun getIntrinsicHeight() = back.intrinsicHeight

    override fun setAlpha(alpha: Int) {
        layerPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        layerPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
