package com.wameed.vision.core.common

/**
 * Abstraction for generating opaque correlation, event, and entity identifiers.
 */
fun interface IdGenerator {
    /** Produces a new unique identifier string. */
    fun nextId(): String
}
