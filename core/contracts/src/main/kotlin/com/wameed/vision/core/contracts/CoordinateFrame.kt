package com.wameed.vision.core.contracts

/**
 * Explicit spatial reference frame preventing implicit frame mixing across sensors and reasoning.
 */
enum class CoordinateFrame {
    SENSOR_IMAGE_2D,
    CAMERA_OPTICAL_3D,
    DEVICE_BODY_3D,
    LOCAL_GRAVITY_ALIGNED,
    WORLD_ANCHOR_LOCAL,
}
