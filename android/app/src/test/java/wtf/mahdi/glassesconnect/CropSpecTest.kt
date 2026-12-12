package wtf.mahdi.glassesconnect

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CropSpecTest {
    private val photo = 4032 to 3024 // glasses photo
    private val video = 2304 to 1728 // glasses video

    @Test fun zoomOnlyKeepsAspectAndCentre() {
        assertArrayEquals(intArrayOf(672, 504, 2688, 2016), CropSpec(1.5f).rect(photo.first, photo.second))
    }

    @Test fun wideCutsHeightOfFourThree() {
        // 4032 / (16/9) = 2268 -> centred band.
        assertArrayEquals(intArrayOf(0, 378, 4032, 2268), CropSpec(1f, CropSpec.Aspect.Wide).rect(photo.first, photo.second))
    }

    @Test fun zoomAndAspectCombine() {
        assertArrayEquals(intArrayOf(576, 540, 1152, 648), CropSpec(2f, CropSpec.Aspect.Wide).rect(video.first, video.second))
    }

    @Test fun squareUsesShortSide() {
        assertArrayEquals(intArrayOf(504, 0, 3024, 3024), CropSpec(1f, CropSpec.Aspect.Square).rect(photo.first, photo.second))
    }

    @Test fun portraitFrameGetsPortraitAspect() {
        val r = CropSpec(1f, CropSpec.Aspect.Wide).rect(1728, 2304)
        assertEquals(1296, r[2]); assertEquals(2304, r[3])
    }

    @Test fun sizesAreEvenAndInside() {
        for (z in CropSpec.zooms) for (a in CropSpec.Aspect.entries) for ((w, h) in listOf(photo, video, 1001 to 777, 3 to 3)) {
            val r = CropSpec(z, a).rect(w, h)
            assertTrue("even $z $a ${w}x$h", r[2] % 2 == 0 && r[3] % 2 == 0)
            assertTrue("inside $z $a ${w}x$h", r[0] >= 0 && r[1] >= 0 && r[0] + r[2] <= w && r[1] + r[3] <= h)
        }
    }

    @Test fun encodeDecodeRoundTrip() {
        val spec = CropSpec(1.25f, CropSpec.Aspect.Photo)
        assertEquals(spec, CropSpec.decode(spec.encode()))
        assertNull(CropSpec.decode(CropSpec().encode())) // no-op crop = off
        assertNull(CropSpec.decode("garbage"))
        assertNull(CropSpec.decode(null))
    }

    @Test fun labelsAndSuffix() {
        assertEquals("1.5x · 16:9", CropSpec(1.5f, CropSpec.Aspect.Wide).label)
        assertEquals("crop2x", CropSpec(2f).suffix)
        assertEquals("crop1x-1x1", CropSpec(1f, CropSpec.Aspect.Square).suffix)
    }
}
