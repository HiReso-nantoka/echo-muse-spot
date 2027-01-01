package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraCheckPolicyTest {
    @Test
    fun `zero cameras is no_camera regardless of permission`() {
        assertEquals(CameraCheckPolicy.State.NO_CAMERA,
            CameraCheckPolicy.classify(cameraCount = 0, permissionGranted = false))
        assertEquals(CameraCheckPolicy.State.NO_CAMERA,
            CameraCheckPolicy.classify(cameraCount = 0, permissionGranted = true))
    }

    @Test
    fun `camera without permission needs permission`() {
        assertEquals(CameraCheckPolicy.State.PERMISSION_NEEDED,
            CameraCheckPolicy.classify(cameraCount = 1, permissionGranted = false))
    }

    @Test
    fun `camera with permission is ready`() {
        assertEquals(CameraCheckPolicy.State.READY,
            CameraCheckPolicy.classify(cameraCount = 1, permissionGranted = true))
    }

    @Test
    fun `codes are stable lowercase`() {
        assertEquals("no_camera", CameraCheckPolicy.code(CameraCheckPolicy.State.NO_CAMERA))
        assertEquals("frame_ok", CameraCheckPolicy.code(CameraCheckPolicy.State.FRAME_OK))
    }
}
