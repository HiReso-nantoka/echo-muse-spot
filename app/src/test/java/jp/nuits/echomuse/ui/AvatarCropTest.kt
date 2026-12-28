package jp.nuits.echomuse.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvatarCropTest {
    @Test fun still1600Into240Crops1440AtSixthScale() {
        val f = AvatarCrop.framing(1600, 1600, 240)!!
        assertEquals(1440f, f.cropSide, 0.001f)
        assertEquals(1f/6f, f.scale, 0.001f)
        assertEquals(6, f.integerDivisor)
    }

    @Test fun clip720Into240ShowsFullFrameAtThirdScale() {
        val f = AvatarCrop.framing(720, 720, 240)!!
        assertEquals(720f, f.cropSide, 0.001f)
        assertEquals(1f/3f, f.scale, 0.001f)
        assertEquals(3, f.integerDivisor)
    }

    @Test fun clip1080Into240Crops960AtQuarterScale() {
        val f = AvatarCrop.framing(1080, 1080, 240)!!
        assertEquals(960f, f.cropSide, 0.001f)
        assertEquals(0.25f, f.scale, 0.001f)
        assertEquals(4, f.integerDivisor)
    }

    @Test fun callViewport200With1600StillIsExactSeventh() {
        val f = AvatarCrop.framing(1600, 1600, 200)!!
        assertEquals(1400f, f.cropSide, 0.001f)
        assertEquals(7, f.integerDivisor)
    }

    @Test fun smallSourceFallsBackToFractionCrop() {
        val f = AvatarCrop.framing(200, 200, 240)!!
        assertEquals(180f, f.cropSide, 0.001f)
        assertEquals(0, f.integerDivisor)
    }

    @Test fun invalidInputIsNull() {
        assertNull(AvatarCrop.framing(0, 100, 240))
        assertNull(AvatarCrop.framing(100, 100, 0))
    }
}
