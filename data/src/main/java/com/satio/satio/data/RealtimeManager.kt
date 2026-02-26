package com.satio.satio.data

import kotlinx.coroutines.flow.Flow
import com.satio.satio.domain.RemoteUserModel
import com.satio.satio.domain.RemoteWithdrawModel

interface RealtimeManager {
    suspend fun startRealtime()
    fun stopRealtime()
    fun observeRemoteUser(): Flow<RemoteUserModel?>
    fun observeRemoteWithdraw(): Flow<RemoteWithdrawModel?>
}
