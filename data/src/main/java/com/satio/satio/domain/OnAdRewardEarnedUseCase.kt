package com.satio.satio.domain

interface OnAdRewardEarnedUseCase {
    suspend operator fun invoke(): String
}
