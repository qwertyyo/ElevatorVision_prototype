package com.example.elevatorvision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import androidx.camera.core.ImageProxy

// Keeps the model-to-photo mapping for both existing cropped records and new full frames.
data class CenterCropInfo(
    val srcW: Int,
    val srcH: Int,
    val cropLeft: Int,
    val cropTop: Int,
    val cropSize: Int,
    val targetSize: Int,
    // 화면은 세로로 고정돼 있지만 폰을 물리적으로 기울여 들었을 때, 모델 입력만 별도로
    // 더 돌려준 각도(0/90/180/270). 화면 좌표계는 안 건드리므로 박스/라벨을 화면에
    // 그릴 때 이 각도를 참고해서 보정해야 한다.
    val extraRotationDegrees: Int = 0,
    val fullFrame: Boolean = false
) {
    private val frameToModelScale get() = targetSize.toFloat() / cropSize

    fun modelContentBounds(rotated: Boolean = false): RectF {
        val width = srcW * frameToModelScale
        val height = srcH * frameToModelScale
        val left = (targetSize - width) / 2f
        val top = (targetSize - height) / 2f
        val bounds = RectF(left, top, left + width, top + height)
        if (rotated) rotationMatrix(extraRotationDegrees).mapRect(bounds)
        return bounds
    }

    fun modelToFrame(rect: RectF): RectF {
        val result = RectF(rect)
        rotationMatrix(-extraRotationDegrees).mapRect(result)
        if (fullFrame) {
            val content = modelContentBounds()
            result.offset(-content.left, -content.top)
        }
        val scale = cropSize.toFloat() / targetSize
        result.set(
            result.left * scale + cropLeft,
            result.top * scale + cropTop,
            result.right * scale + cropLeft,
            result.bottom * scale + cropTop
        )
        return result
    }

    private fun rotationMatrix(degrees: Int) = Matrix().apply {
        val half = targetSize / 2f
        setRotate(degrees.toFloat(), half, half)
    }
}

data class ModelPrep(
    val input: Bitmap,          // targetSize x targetSize (모델 입력)
    val cropInfo: CenterCropInfo // 모델 좌표를 원본 영상 좌표로 되돌리는 데 사용
)

object ImageUtils {
    private val resizePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun prepareModelInputFullFrame(frame: Bitmap, targetSize: Int, rotationDegrees: Int): ModelPrep {
        val info = CenterCropInfo(
            srcW = frame.width,
            srcH = frame.height,
            cropLeft = 0,
            cropTop = 0,
            cropSize = maxOf(frame.width, frame.height),
            targetSize = targetSize,
            extraRotationDegrees = rotationDegrees,
            fullFrame = true
        )
        val input = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val half = targetSize / 2f
        Canvas(input).apply {
            drawColor(Color.rgb(114, 114, 114))
            rotate(rotationDegrees.toFloat(), half, half)
            drawBitmap(frame, null, info.modelContentBounds(), resizePaint)
        }
        return ModelPrep(input, info)
    }

    fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        // CameraX 1.3.1 converts YUV_420_888 directly in native code and observes
        // each plane's row/pixel stride. Avoid YUV -> JPEG -> Bitmap on every frame.
        // This returns a separate bitmap: closing/reusing the camera image cannot
        // overwrite a frame retained by the shutter or storage screen.
        return image.toBitmap()
    }

    /** ✅ 회전만 (비율 유지) */
    fun rotateBitmap(src: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0) return src
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    /**
     * ✅ 모델 입력용: (회전된 원본)에서 centerCrop → 정사각 → targetSize 리사이즈
     * 그리고 그 크롭 정보도 같이 반환
     */
    fun prepareModelInputCenterCrop(
        srcRotated: Bitmap,
        targetSize: Int,
        extraRotationDegrees: Int = 0
    ): ModelPrep {
        val srcW = srcRotated.width
        val srcH = srcRotated.height
        val cropSize = minOf(srcW, srcH)
        val cropLeft = (srcW - cropSize) / 2
        val cropTop = (srcH - cropSize) / 2

        val cropped = Bitmap.createBitmap(srcRotated, cropLeft, cropTop, cropSize, cropSize)
        // 화면 좌표계(cropLeft/cropTop 기준)는 그대로 두고, 모델에 넣을 정사각형만
        // 폰의 실제 물리적 방향에 맞춰 추가로 회전시켜 항상 똑바로 선 이미지를 모델에 준다.
        val rotatedForModel = rotateBitmap(cropped, extraRotationDegrees)
        val resized = Bitmap.createScaledBitmap(rotatedForModel, targetSize, targetSize, true)

        // createBitmap/createScaledBitmap may return their argument unchanged.
        // Never recycle the caller's frame or the bitmap returned for inference.
        if (rotatedForModel !== cropped && rotatedForModel !== srcRotated && rotatedForModel !== resized) {
            rotatedForModel.recycle()
        }
        if (cropped !== srcRotated && cropped !== resized) cropped.recycle()

        return ModelPrep(
            input = resized,
            cropInfo = CenterCropInfo(
                srcW = srcW,
                srcH = srcH,
                cropLeft = cropLeft,
                cropTop = cropTop,
                cropSize = cropSize,
                targetSize = targetSize,
                extraRotationDegrees = extraRotationDegrees
            )
        )
    }
}
