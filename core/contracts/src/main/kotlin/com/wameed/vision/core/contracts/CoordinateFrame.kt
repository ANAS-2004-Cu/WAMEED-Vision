package com.wameed.vision.core.contracts

/**
 * Explicit spatial reference frame preventing implicit frame mixing across sensors,
 * perception pipelines, and spatial reasoning.
 */
enum class CoordinateFrame {
    /**
     * 2D pixel image plane of a camera sensor buffer.
     * Origin: top-left pixel `(0, 0)`; `+X` right (columns/u), `+Y` down (rows/v); units: pixels (or normalized `[0, 1]` when explicitly noted).
     */
    IMAGE_FRAME,

    /**
     * 3D optical coordinate frame centered at the active camera pinhole/principal point.
     * Axes: `+X` right, `+Y` down, `+Z` forward along optical axis; right-handed; units: meters.
     */
    CAMERA_OPTICAL_FRAME,

    /**
     * 3D physical body frame rigidly attached to the smartphone chassis.
     * Axes: `+X` right across screen, `+Y` up toward earpiece, `+Z` out of screen toward user; right-handed; units: meters.
     */
    DEVICE_FRAME,

    /**
     * Gravity-aligned local world frame anchored to a session start or recognized landmark.
     * Axes: horizontal plane orthogonal to gravity (`+Z` or `+Y` up per documented transform); units: meters.
     */
    LOCAL_WORLD_FRAME,

    /**
     * Coordinate frame is unavailable, uncalibrated, or non-spatial.
     */
    UNKNOWN,
}
