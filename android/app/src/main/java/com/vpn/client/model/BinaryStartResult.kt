package com.vpn.client.model

/**
 * Result of a binary start attempt.
 *
 * TunnelManager logs granular sub-procedures internally (findBinary, writeConfig, exec).
 * This result tells the caller the final outcome with enough detail for the summary line.
 */
sealed class BinaryStartResult {
    data class Success(val pid: Int = -1) : BinaryStartResult()
    data class Failure(val phase: String, val detail: String) : BinaryStartResult()

    val isSuccess: Boolean get() = this is Success
}
