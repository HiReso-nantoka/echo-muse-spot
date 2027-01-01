package jp.nuits.echomuse.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera operation check ONLY (docs/camera-check.md).
 *
 * Privacy contract:
 * - Nothing opens the camera automatically, at boot, or on a schedule.
 * - The open/frame test runs only from an explicit on-device tap in
 *   Settings, with a visible "checking" indicator while it runs.
 * - The paired-Muse command (`camera.check`) reports metadata only
 *   (count / permission / feature). Asking it to open the camera is
 *   refused with `needs_on_device_tap`; a remote caller cannot start
 *   capture.
 * - A test frame is counted and discarded in memory. It is never
 *   saved, shown, or sent anywhere.
 */
object CameraCheckPolicy {
    enum class State {
        NO_CAMERA, PERMISSION_NEEDED, READY, FRAME_OK, OPEN_FAILED, TIMEOUT,
    }

    fun classify(cameraCount: Int, permissionGranted: Boolean): State = when {
        cameraCount <= 0 -> State.NO_CAMERA
        !permissionGranted -> State.PERMISSION_NEEDED
        else -> State.READY
    }

    /** Stable machine-readable code for command results / logs. */
    fun code(state: State): String = state.name.lowercase()
}

data class CameraProbe(
    val cameraCount: Int,
    val cameraIds: List<String>,
    val permissionGranted: Boolean,
    val featureDeclared: Boolean,
    val lensFacing: List<String>,
    val maxPreviewSize: String?,
    val error: String?,
) {
    val state: CameraCheckPolicy.State
        get() = CameraCheckPolicy.classify(cameraCount, permissionGranted)

    fun toJson(): JSONObject = JSONObject()
        .put("state", CameraCheckPolicy.code(state))
        .put("camera_count", cameraCount)
        .put("camera_ids", JSONArray(cameraIds))
        .put("permission_granted", permissionGranted)
        .put("feature_declared", featureDeclared)
        .put("lens_facing", JSONArray(lensFacing))
        .put("max_preview_size", maxPreviewSize ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
        .put("open_test", "on_device_tap_only")
}

data class CameraFrameTest(
    val state: CameraCheckPolicy.State,
    val cameraId: String?,
    val width: Int,
    val height: Int,
    val detail: String,
)

object CameraCheck {
    /** Metadata only; never opens a camera. Safe to call any time. */
    fun probe(context: Context): CameraProbe {
        val permission = context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val feature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        return try {
            val manager = context.getSystemService(CameraManager::class.java)
                ?: return CameraProbe(0, emptyList(), permission, feature, emptyList(), null, "camera service unavailable")
            val ids = manager.cameraIdList.toList()
            val facing = ids.map { id ->
                when (manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "unknown"
                }
            }
            val maxSize = ids.firstOrNull()?.let { id ->
                val map: StreamConfigurationMap? = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                map?.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.maxByOrNull { it.width.toLong() * it.height }
                    ?.let { "${it.width}x${it.height}" }
            }
            CameraProbe(ids.size, ids, permission, feature, facing, maxSize, null)
        } catch (e: Exception) {
            CameraProbe(0, emptyList(), permission, feature, emptyList(), null,
                "${e.javaClass.simpleName}: ${e.message ?: ""}".trim())
        }
    }

    /**
     * Open the first camera, take one YUV frame into memory, discard it,
     * and close everything. Call ONLY from an explicit on-device tap.
     * [onResult] is invoked on a background thread exactly once.
     */
    fun runFrameTest(context: Context, onResult: (CameraFrameTest) -> Unit) {
        val probe = probe(context)
        when (probe.state) {
            CameraCheckPolicy.State.NO_CAMERA -> return onResult(
                CameraFrameTest(probe.state, null, 0, 0, "camera_count=0"))
            CameraCheckPolicy.State.PERMISSION_NEEDED -> return onResult(
                CameraFrameTest(probe.state, probe.cameraIds.firstOrNull(), 0, 0, "permission not granted"))
            else -> Unit
        }
        val cameraId = probe.cameraIds.first()
        val thread = HandlerThread("camera-check").apply { start() }
        val handler = Handler(thread.looper)
        val done = AtomicBoolean(false)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        fun finish(result: CameraFrameTest) {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            thread.quitSafely()
            onResult(result)
        }

        handler.postDelayed({
            finish(CameraFrameTest(CameraCheckPolicy.State.TIMEOUT, cameraId, 0, 0,
                "no frame within 6s"))
        }, 6_000L)

        try {
            val manager = context.getSystemService(CameraManager::class.java)
                ?: return finish(CameraFrameTest(
                    CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0, "camera service unavailable"))
            val sizes = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.sortedBy { it.width.toLong() * it.height }
            // Smallest size at/above VGA when available, else the smallest:
            // enough to prove the pipeline without loading the SoC.
            val size = sizes?.firstOrNull { it.width >= 640 && it.height >= 480 }
                ?: sizes?.firstOrNull()
                ?: return finish(CameraFrameTest(
                    CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0, "no YUV output size"))
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader!!.setOnImageAvailableListener({ r ->
                val image = runCatching { r.acquireLatestImage() }.getOrNull()
                if (image != null) {
                    val w = image.width; val h = image.height
                    image.close() // frame discarded; never saved or sent
                    finish(CameraFrameTest(CameraCheckPolicy.State.FRAME_OK, cameraId, w, h, "frame received"))
                }
            }, handler)

            @Suppress("MissingPermission") // permission checked in probe() above
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(reader!!.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    session = s
                                    try {
                                        val request = camera
                                            .createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                            .apply { addTarget(reader!!.surface) }
                                            .build()
                                        s.capture(request, null, handler)
                                    } catch (e: Exception) {
                                        finish(CameraFrameTest(
                                            CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0,
                                            "capture: ${e.javaClass.simpleName}: ${e.message ?: ""}"))
                                    }
                                }
                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    finish(CameraFrameTest(
                                        CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0,
                                        "session configure failed"))
                                }
                            }, handler)
                    } catch (e: Exception) {
                        finish(CameraFrameTest(CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0,
                            "session: ${e.javaClass.simpleName}: ${e.message ?: ""}"))
                    }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    finish(CameraFrameTest(CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0, "disconnected"))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    finish(CameraFrameTest(CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0,
                        "camera error $error"))
                }
            }, handler)
        } catch (e: SecurityException) {
            finish(CameraFrameTest(CameraCheckPolicy.State.PERMISSION_NEEDED, cameraId, 0, 0,
                "permission denied at open"))
        } catch (e: Exception) {
            finish(CameraFrameTest(CameraCheckPolicy.State.OPEN_FAILED, cameraId, 0, 0,
                "${e.javaClass.simpleName}: ${e.message ?: ""}"))
        }
    }
}
