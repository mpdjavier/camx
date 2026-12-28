package com.camx.app.capture

import androidx.camera.core.ImageProxy
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer

/** Convierte los frames YUV_420_888 de CameraX al formato I420 que consume WebRTC. */
object YuvConverter {
    fun toVideoFrame(image: ImageProxy): VideoFrame {
        val width = image.width
        val height = image.height
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) {
            "Frame YUV inválido: ${width}x$height"
        }

        val buffer = JavaI420Buffer.allocate(width, height)
        try {
            copyPlane(
                plane = image.planes[0],
                dst = buffer.dataY,
                dstStride = buffer.strideY,
                width = width,
                height = height,
                pixelStride = 1,
            )
            copyPlane(
                plane = image.planes[1],
                dst = buffer.dataU,
                dstStride = buffer.strideU,
                width = width / 2,
                height = height / 2,
                pixelStride = image.planes[1].pixelStride,
            )
            copyPlane(
                plane = image.planes[2],
                dst = buffer.dataV,
                dstStride = buffer.strideV,
                width = width / 2,
                height = height / 2,
                pixelStride = image.planes[2].pixelStride,
            )
        } catch (t: Throwable) {
            buffer.release()
            throw t
        }

        val timestampNs = image.imageInfo.timestamp.takeIf { it > 0L } ?: System.nanoTime()
        return VideoFrame(buffer, image.imageInfo.rotationDegrees, timestampNs)
    }

    private fun copyPlane(
        plane: ImageProxy.PlaneProxy,
        dst: ByteBuffer,
        dstStride: Int,
        width: Int,
        height: Int,
        pixelStride: Int,
    ) {
        val src = plane.buffer
        val srcStride = plane.rowStride
        if (pixelStride == 1) {
            val srcDuplicate = src.duplicate()
            val dstDuplicate = dst.duplicate()
            for (row in 0 until height) {
                srcDuplicate.clear()
                srcDuplicate.position(row * srcStride)
                srcDuplicate.limit(row * srcStride + width)
                dstDuplicate.clear()
                dstDuplicate.position(row * dstStride)
                dstDuplicate.put(srcDuplicate)
            }
        } else {
            for (row in 0 until height) {
                val srcRow = row * srcStride
                val dstRow = row * dstStride
                for (col in 0 until width) {
                    dst.put(dstRow + col, src.get(srcRow + col * pixelStride))
                }
            }
        }
    }
}
