package com.satio.satio.data

interface FirestoreDataSource {
    suspend fun awardAdPointsCloud(installId: String): Boolean
    suspend fun setUserMetrics(installId: String, payload: Map<String, Any>)
}
