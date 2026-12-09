package com.example.torch

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import kotlin.math.roundToInt

/**
 * Safely manages the device rear camera flash unit via [CameraManager.setTorchMode]
 * and [CameraManager.turnOnTorchWithStrengthLevel] on Android 13+ devices that support
 * variable hardware torch brightness.
 */
class TorchController(context: Context) {

    private val cameraManager: CameraManager? =
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val flashCameraId: String? = resolveFlashCameraId()

    val maxStrengthLevel: Int = resolveMaxStrengthLevel()

    val supportsVariableBrightness: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && maxStrengthLevel > 1

    @Volatile
    private var currentTorchState: Boolean = false

    @Volatile
    private var currentStrengthLevel: Int = 0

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

    private fun resolveMaxStrengthLevel(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return 1
        val manager = cameraManager ?: return 1
        val cameraId = flashCameraId ?: return 1
        return try {
            val characteristics = manager.getCameraCharacteristics(cameraId)
            (characteristics.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1)
                .coerceAtLeast(1)
        } catch (_: Exception) {
            1
        }
    }

    /**
     * Sets torch brightness proportionally from 0.0 (off) to 1.0 (max power) when supported by
     * Android 13+ hardware, or switches the torch on/off on binary flash units.
     */
    @Synchronized
    fun setTorchIntensity(intensity: Float): Boolean {
        val clamped = intensity.coerceIn(0f, 1f)
        if (clamped <= 0.01f) {
            return setTorch(false)
        }
        val manager = cameraManager ?: return false
        val cameraId = flashCameraId ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && maxStrengthLevel > 1) {
            val targetLevel = (1 + ((maxStrengthLevel - 1) * clamped).roundToInt())
                .coerceIn(1, maxStrengthLevel)
            if (currentTorchState && currentStrengthLevel == targetLevel) {
                return true
            }
            return try {
                manager.turnOnTorchWithStrengthLevel(cameraId, targetLevel)
                currentTorchState = true
                currentStrengthLevel = targetLevel
                true
            } catch (_: CameraAccessException) {
                resetState()
                false
            } catch (_: SecurityException) {
                resetState()
                false
            } catch (_: IllegalArgumentException) {
                setTorch(true)
            }
        }
        return setTorch(true)
    }

    /**
     * Updates binary torch state only when a state transition is needed.
     */
    @Synchronized
    fun setTorch(enabled: Boolean): Boolean {
        val manager = cameraManager ?: return false
        val cameraId = flashCameraId ?: return false
        if (currentTorchState == enabled) return true
        return try {
            manager.setTorchMode(cameraId, enabled)
            currentTorchState = enabled
            currentStrengthLevel = if (enabled) maxStrengthLevel else 0
            true
        } catch (_: CameraAccessException) {
            resetState()
            false
        } catch (_: SecurityException) {
            resetState()
            false
        } catch (_: IllegalArgumentException) {
            resetState()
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
            resetState()
        }
    }

    private fun resetState() {
        currentTorchState = false
        currentStrengthLevel = 0
    }
}
