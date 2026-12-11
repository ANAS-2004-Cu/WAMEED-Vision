package com.wameed.vision.core.contracts

/**
 * Marker for typed payloads carried inside an [EventEnvelope].
 */
interface ContractPayload

/**
 * Root marker for architectural port interfaces decoupling core logic from platform adapters.
 */
interface Port

/**
 * Marker for inbound port boundaries entering the core application.
 */
interface InboundPort : Port

/**
 * Marker for outbound port boundaries implemented by runtime, perception, storage, or output adapters.
 */
interface OutboundPort : Port
