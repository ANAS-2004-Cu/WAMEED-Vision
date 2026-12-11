package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult

/**
 * Marker for application-layer use-case commands.
 */
interface UseCaseCommand

/**
 * Marker for application-layer use-case queries.
 */
interface UseCaseQuery

/**
 * Boundary marker for synchronous application-layer use-case orchestrators.
 */
interface UseCase<in I, out O> {
    fun execute(input: I): AppResult<O>
}

/**
 * Marker for application-layer orchestration coordinators wired in the composition root.
 */
interface ApplicationOrchestrator
