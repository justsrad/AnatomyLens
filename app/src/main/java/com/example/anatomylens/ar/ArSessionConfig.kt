package com.example.anatomylens.ar

import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import java.util.EnumSet

/**
 * Sets a new (not yet resumed) session up for this app: Environmental HDR light estimation,
 * the Depth API where the device supports it, and a camera that suits body tracking.
 */
fun configureArSession(session: Session) {
    chooseCameraConfig(session)
    val config = session.config.apply {
        // Enable Environmental HDR lighting estimation
        lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR

        // Enable Depth API if supported by the device
        depthMode = if (session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
            Config.DepthMode.AUTOMATIC
        } else {
            Config.DepthMode.DISABLED
        }

        // Hands and limbs are often held close to the lens; ARCore's default is fixed focus.
        focusMode = Config.FocusMode.AUTO
        // The renderer draws at the display rate, so update() must not wait for a camera frame.
        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        // Nothing is anchored to surfaces.
        planeFindingMode = Config.PlaneFindingMode.DISABLED
    }
    session.configure(config)
}

/**
 * Picks the 30 fps camera config whose CPU image (the one the landmark models read) is the
 * largest that is at most 1280 px wide; ARCore's default is 640x480, which is coarse for hands.
 */
private fun chooseCameraConfig(session: Session) {
    val filter = CameraConfigFilter(session).setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
    val configs = session.getSupportedCameraConfigs(filter)
    fun area(c: CameraConfig) = c.imageSize.width * c.imageSize.height
    val best = configs.filter { it.imageSize.width <= MAX_IMAGE_WIDTH }.maxByOrNull(::area)
        ?: configs.minByOrNull(::area)
        ?: return
    session.cameraConfig = best
}

private const val MAX_IMAGE_WIDTH = 1280
