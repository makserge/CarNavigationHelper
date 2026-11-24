package com.smsoft.carnavigationhelper.ui.map

import org.maplibre.android.maps.ImageContent
import org.maplibre.android.maps.ImageStretches
import org.maplibre.android.maps.Style

/**
 * Adds the generated shield and POI images of the given mode to a loaded style. Call it after every style
 * load (images belong to the style and are gone after setStyle), like the sources added after style load.
 */
class MapIconRegistrar(private val bitmaps: MapIconBitmaps = MapIconBitmaps()) {
    fun register(style: Style, dark: Boolean) {
        for (spec in MapIcons.specs(dark)) {
            val bmp = bitmaps.draw(spec)
            val np = spec.ninePatch
            if (np == null) {
                style.addImage(spec.name, bmp)
            } else {
                style.addImage(
                    spec.name, bmp,
                    listOf(ImageStretches(np.stretchX.first.toFloat(), np.stretchX.second.toFloat())),
                    listOf(ImageStretches(np.stretchY.first.toFloat(), np.stretchY.second.toFloat())),
                    ImageContent(
                        np.contentLeft.toFloat(), np.contentTop.toFloat(),
                        np.contentRight.toFloat(), np.contentBottom.toFloat(),
                    ),
                )
            }
        }
    }
}
