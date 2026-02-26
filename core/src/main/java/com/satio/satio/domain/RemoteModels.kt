package com.satio.satio.domain

data class RemoteUserModel(
    val installId: String,
    val points: Int,
    val level: Int,
    val updatedAtMs: Long
)

data class RemoteWithdrawModel(
    val requestId: String,
    val status: String,
    val code: String?,
    val updatedAtMs: Long
)
