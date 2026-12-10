package com.example.elevatorvision

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider

internal data class RearLens(
    val selector: CameraSelector,
    val ratio: Float = 1f,
    val physicalId: String? = null
)

@OptIn(ExperimentalCamera2Interop::class)
internal fun findSeparateWideLenses(
    context: Context,
    provider: ProcessCameraProvider,
    primary: CameraInfo
): List<RearLens> {
    val manager = context.getSystemService(CameraManager::class.java)
    val primaryId = Camera2CameraInfo.from(primary).cameraId

    fun characteristics(id: String) = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()

    // For the 4:3 stream, compare the sensor width used per millimeter of focal length.
    fun fieldWidth(info: CameraCharacteristics?): Float? {
        val sensor = info?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val focalLength = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.takeIf { it > 0f } ?: return null
        val width = maxOf(sensor.width, sensor.height)
        val height = minOf(sensor.width, sensor.height)
        return (minOf(width, height * 4f / 3f) / focalLength).takeIf { it > 0f }
    }

    val primaryWidth = fieldWidth(characteristics(primaryId)) ?: return emptyList()
    return buildList {
        for (camera in provider.availableCameraInfos) {
            val id = Camera2CameraInfo.from(camera).cameraId
            val info = characteristics(id) ?: continue
            if (info.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val selector = CameraSelector.Builder().addCameraFilter { cameras ->
                cameras.filter { Camera2CameraInfo.from(it).cameraId == id }
            }.build()

            if (id != primaryId) {
                fieldWidth(info)?.let { add(RearLens(selector, primaryWidth / it)) }
            }
            if (Build.VERSION.SDK_INT >= 28) {
                for (physicalId in info.physicalCameraIds) {
                    fieldWidth(characteristics(physicalId))?.let {
                        add(RearLens(selector, primaryWidth / it, physicalId))
                    }
                }
            }
        }
    }.filter { it.ratio < 0.99f }
        .sortedWith(compareBy<RearLens> { it.ratio }.thenBy { it.physicalId != null })
}
