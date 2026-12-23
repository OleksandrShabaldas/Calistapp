package com.calistapp.app

import android.app.Application
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import com.calistapp.app.data.device.BandHeartRateManager
import com.calistapp.app.data.insights.MedalsRepository
import com.calistapp.app.data.sync.WatchLibrarySync
import com.calistapp.app.sync.StepPullWorker
import com.calistapp.app.ui.exercises.VideoFrameFetcher
import com.calistapp.app.ui.exercises.VideoThumbUrlMapper
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CalistApplication : Application(), ImageLoaderFactory {

    @Inject lateinit var bandHeartRate: BandHeartRateManager
    @Inject lateinit var medals: MedalsRepository
    @Inject lateinit var watchLibrary: WatchLibrarySync

    override fun onCreate() {
        super.onCreate()
        // Streams a chosen Bluetooth heart-rate band into any running workout — including one revived
        // after the process was killed, with no screen open.
        bandHeartRate.start()
        // Register Calistapp's own daily step-pull from FitPal, so it exists even on a cold start
        // the FitPal wake-broadcast spun up (no Activity). KEEP, so it isn't reset each launch.
        runCatching { StepPullWorker.schedulePeriodic(this) }
        // The first run marks medals already in the history as seen, before any new one can be earned.
        medals.start()
        // Saved workouts, the week's plan and today's result for the watch's home screen.
        watchLibrary.start()
    }

    // A GIF-capable image loader so exercise demos animate (static images work too), plus a mapper +
    // fetcher pair that thumbnails a video by frame-grabbing it for exercises with no animated GIF.
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components {
            if (Build.VERSION.SDK_INT >= 28) add(ImageDecoderDecoder.Factory())
            else add(GifDecoder.Factory())
            add(VideoThumbUrlMapper())
            add(VideoFrameFetcher.Factory())
        }
        .crossfade(true)
        .build()
}
