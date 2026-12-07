package com.example.torch

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/**
 * Safely manages the device rear camera flash unit via [CameraManager.setTorchMode].
 */
class TorchController(context: Context) {

    private val cameraManager: CameraManager? =
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val flashCameraId: String? = resolveFlashCameraId()

    @Volatile
    private var currentTorchState: Boolean = false

    val hasFlashHardware: Boolean
        get() = flashCameraId != null

    val isTorchOn: Boolean
        get() = currentTorchState

    private fun resolveFlashCameraId(): String? {
        val manager = cameraManager ?: return null
        return try {
            var fallbackId: String? = null
            for (id in manager.cameraIdList) {
                val characteristics = manager.getCameraCharacteristics(id)
                val hasFlash =
                    characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) continue
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    return id
                }
                if (fallbackId == null) {
                    fallbackId = id
                }
            }
            fallbackId
        } catch (_: CameraAccessException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * Updates torch state only when a state transition is needed.
     * Returns true if the call succeeded or was a no-op, false if hardware rejected it.
     */
    @Synchronized
    fun setTorch(enabled: Boolean): Boolean {
        val manager = cameraManager ?: return false
        val cameraId = flashCameraId ?: return false
        if (currentTorchState == enabled) return true
        return try {
            manager.setTorchMode(cameraId, enabled)
            currentTorchState = enabled
            true
        } catch (_: CameraAccessException) {
            currentTorchState = false
            false
        } catch (_: SecurityException) {
            currentTorchState = false
            false
        } catch (_: IllegalArgumentException) {
            currentTorchState = false
            false
        }
    }

    @Synchronized
    fun turnOffSafely() {
        val manager = cameraManager ?: return
        val cameraId = flashCameraId ?: return
        if (!currentTorchState) return
        try {
            manager.setTorchMode(cameraId, false)
        } catch (_: Exception) {
            // Ignore hardware errors on shutdown
        } finally {
            currentTorchState = false
        }
    }
}
