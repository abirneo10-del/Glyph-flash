package com.example.torch

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt

/**
 * Safely manages the device rear camera flash unit via [CameraManager.setTorchMode]
 * and [CameraManager.turnOnTorchWithStrengthLevel] on Android 13+ devices, while staying
 * synchronized with external OS torch state changes via [CameraManager.TorchCallback].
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

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == flashCameraId) {
                currentTorchState = enabled
                if (!enabled) {
                    currentStrengthLevel = 0
                }
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == flashCameraId) {
                resetState()
            }
        }
    }

    init {
        val manager = cameraManager
        if (manager != null && flashCameraId != null) {
            try {
                manager.registerTorchCallback(torchCallback, Handler(Looper.getMainLooper()))
            } catch (_: Exception) {
            }
        }
    }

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
        } finally {
            resetState()
        }
    }

    fun release() {
        try {
            cameraManager?.unregisterTorchCallback(torchCallback)
        } catch (_: Exception) {
        }
        turnOffSafely()
    }

    private fun resetState() {
        currentTorchState = false
        currentStrengthLevel = 0
    }
}
