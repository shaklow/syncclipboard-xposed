package io.github.erenche.syncclipboard.app.activity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverCropTest {
    @Test fun centeredCropCoversFrame() {
        assertEquals(CropRegion(500, 0, 1000, 1000), CoverCrop().region(2000, 1000, 1f))
        assertEquals(CropRegion(0, 750, 1000, 500), CoverCrop().region(1000, 2000, 2f))
        assertEquals(CropRegion(0, 0, 300, 600), CoverCrop().region(300, 600, .5f))
    }

    @Test fun pinchStaysOnFocalPoint() {
        val crop = CoverCrop().transform(1f, 1f, 2f, focusX = .25f, focusY = .75f)
        assertEquals(CropRegion(125, 375, 500, 500), crop.region(1000, 1000, 1f))
        assertEquals(CoverCrop(), crop.transform(1f, 1f, .5f))
    }

    @Test fun dragStopsAtImageEdgesAndLimitsZoom() {
        val crop = CoverCrop().transform(2f, 1f, 9f, dx = 10f, dy = -10f)
        assertEquals(CoverCrop(5f, 0f, 1f), crop)
        assertEquals(CropRegion(0, 800, 200, 200), crop.region(2000, 1000, 1f))
        assertEquals(1f, crop.transform(2f, 1f, .01f).zoom, 0f)
    }

    @Test fun reframeAlwaysProducesAValidRegion() {
        for (width in listOf(1, 37, 2560)) for (height in listOf(1, 91, 1440)) {
            for (ratio in listOf(.3f, .7f, 1f, 2f, 5f)) for (zoom in listOf(1f, 1.1f, 5f)) {
                val r = CoverCrop(zoom, 1f, 1f).region(width, height, ratio)
                assertTrue(r.left >= 0 && r.top >= 0 && r.width >= 1 && r.height >= 1)
                assertTrue(r.left + r.width <= width && r.top + r.height <= height)
            }
        }
    }
}
