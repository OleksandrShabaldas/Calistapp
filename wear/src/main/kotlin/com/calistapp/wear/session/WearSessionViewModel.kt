package com.calistapp.wear.session

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.calistapp.core.model.UserProfile
import com.calistapp.core.model.WorkoutPlan
import com.calistapp.core.sync.WatchLibrary
import com.calistapp.core.sync.WearJson
import com.calistapp.core.sync.WearSync
import com.calistapp.wear.sync.WearLibraryHolder
import com.calistapp.wear.sync.WearProfileHolder
import com.calistapp.wear.update.WearUpdateHolder
import com.calistapp.updater.UpdateState
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Thin adapter between the watch UI and [WearSessionManager].
 *
 * Intentionally holds no session state of its own: the workout has to outlive this ViewModel (the
 * Activity is destroyed whenever the screen blanks mid-set), so the manager owns it and this just
 * forwards intent and re-exposes the stream.
 */
class WearSessionViewModel(app: Application) : AndroidViewModel(app) {

    val state: StateFlow<WearSessionState>

    /** Update progress, so the watch can show what the phone asked it to do. */
    val updateState: StateFlow<UpdateState>

    init {
        WearSessionManager.attach(app)
        WearUpdateHolder.attach(app)
        state = WearSessionManager.state
        updateState = WearUpdateHolder.state

        // A workout the phone started lands here while this screen is up — a foreground context, which
        // is what Android requires to start the keep-alive service. Starting it from the message listener
        // alone can be refused in the background, leaving nothing to keep heart rate going with the
        // screen off.
        viewModelScope.launch {
            state.map { it.running }.distinctUntilChanged().collect { running ->
                if (running) WearSessionService.start(getApplication())
            }
        }

        // The profile may have synced down before this app was ever opened; DataClient keeps the
        // last value, so read it once rather than waiting for the next change event.
        viewModelScope.launch {
            runCatching {
                val items = Wearable.getDataClient(getApplication()).dataItems.await()
                items.forEach { item ->
                    if (item.uri.path == WearSync.PATH_LIBRARY) item.data?.let(WearLibraryHolder::update)
                    if (item.uri.path == WearSync.PATH_PROFILE) {
                        item.data?.let {
                            WearProfileHolder.update(WearJson.decodeFromString(UserProfile.serializer(), String(it)))
                        }
                    }
                }
                items.release()
            }
        }
    }

    val library: StateFlow<WatchLibrary?> = WearLibraryHolder.library

    fun start(plan: WorkoutPlan = WorkoutPlan.EMPTY) {
        WearSessionService.start(getApplication())
        WearSessionManager.startLocal(plan)
    }

    fun stop() {
        WearSessionManager.stopLocal()
        WearSessionService.stop(getApplication())
    }

    fun toggleSegment() = WearSessionManager.toggleSegmentLocal()
    fun adjustReps(delta: Int) = WearSessionManager.adjustReps(delta)
    fun skip() = WearSessionManager.skipLocal()
    fun later() = WearSessionManager.deferLocal()
    fun remove() = WearSessionManager.removeLocal()
    fun pick(slotId: String) = WearSessionManager.pickLocal(slotId)
    fun pause() = WearSessionManager.pauseLocal()
    fun resume() = WearSessionManager.resumeLocal()
    fun tick() = WearSessionManager.tick()
    fun rate(effort: Int) = WearSessionManager.rate(effort)
    fun skipRating() = WearSessionManager.skipRating()
    fun closeSummary() = WearSessionManager.dismissFinished()
    fun reconnect() = WearSessionManager.reconnectPhone()

    fun checkForUpdate() = WearUpdateHolder.checkAndDownload()
    fun installUpdate() = WearUpdateHolder.install()
    fun dismissUpdate() = WearUpdateHolder.reset()
}
