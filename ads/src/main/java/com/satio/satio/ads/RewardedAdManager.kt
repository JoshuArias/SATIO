package com.satio.satio.ads

import android.app.Activity
import android.content.Context
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.rewarded.RewardItem
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.satio.satio.BuildConfig

class RewardedAdManager(
    private val context: Context
) {
    private val adUnitId: String = BuildConfig.REWARDED_AD_UNIT_ID

    private var rewardedAd: RewardedAd? = null
    private var isLoading = false

    fun load(onLoaded: () -> Unit, onFailed: (String) -> Unit) {
        if (isLoading) return
        if (rewardedAd != null) {
            onLoaded()
            return
        }

        isLoading = true

        RewardedAd.load(
            context,
            adUnitId,
            AdRequest.Builder().build(),
            object : RewardedAdLoadCallback() {
                override fun onAdLoaded(ad: RewardedAd) {
                    rewardedAd = ad
                    isLoading = false
                    onLoaded()
                }

                override fun onAdFailedToLoad(err: LoadAdError) {
                    rewardedAd = null
                    isLoading = false
                    onFailed(err.toString())
                }
            }
        )
    }

    fun show(
        activity: Activity,
        onUserEarned: (RewardItem) -> Unit,
        onNotReady: () -> Unit,
        onClosed: () -> Unit
    ) {
        val ad = rewardedAd
        if (ad == null) {
            onNotReady()
            return
        }

        rewardedAd = null

        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                onClosed()
            }

            override fun onAdFailedToShowFullScreenContent(err: com.google.android.gms.ads.AdError) {
                onClosed()
            }
        }

        ad.show(activity) { rewardItem ->
            onUserEarned(rewardItem)
        }
    }
}
