package com.locapeer.history

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import com.locapeer.util.Geocoding
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Calendar
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HistoryReportViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val heartbeatDao: HeartbeatDao,
    private val peerDao: PeerDao,
    private val keyManager: KeyManager,
    private val prefs: AppPreferences
) : ViewModel() {

    val receiveContacts: StateFlow<List<PeerEntity>> = peerDao.getReceiveContacts()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _selfPubkeyHex = MutableStateFlow<String?>(null)
    val selfPubkeyHex: StateFlow<String?> = _selfPubkeyHex

    val selfDisplayName: StateFlow<String> = prefs.settings
        .map { it.displayName.ifBlank { context.getString(com.locapeer.R.string.fallback_me) } }
        .stateIn(viewModelScope, SharingStarted.Lazily, context.getString(com.locapeer.R.string.fallback_me))

    private val _selectedPeerId = MutableStateFlow<String?>(null)
    val selectedPeerId: StateFlow<String?> = _selectedPeerId

    private val _selectedDayStart = MutableStateFlow(todayStartMs())
    val selectedDayStart: StateFlow<Long> = _selectedDayStart

    private val _startTimeOffset = MutableStateFlow(0L) // ms from day start
    val startTimeOffset: StateFlow<Long> = _startTimeOffset

    private val _endTimeOffset = MutableStateFlow(DAY_MS - 1) // ms from day start
    val endTimeOffset: StateFlow<Long> = _endTimeOffset

    val heartbeats: StateFlow<List<HeartbeatEntity>> =
        combine(_selectedPeerId, _selectedDayStart, _startTimeOffset, _endTimeOffset) { peerId, dayStart, startOff, endOff ->
            if (peerId == null) {
                flowOf(emptyList())
            } else {
                // DST-aware day bounds: a local day can be 23h or 25h, so take the exclusive
                // end from the next local midnight instead of a fixed 24h. Clamp the selected
                // sub-range into [dayStart, nextMidnight); an un-narrowed end extends to the
                // true day end so a 25h fall-back day's final hour isn't dropped and a 23h
                // spring-forward day's window doesn't spill into the next day.
                val dayEnd = shiftDayStart(dayStart, 1)
                val from = (dayStart + startOff).coerceIn(dayStart, dayEnd)
                val to = if (endOff >= DAY_MS - 1) dayEnd
                         else (dayStart + endOff + 1).coerceIn(from, dayEnd)
                heartbeatDao.getHeartbeatsForDay(peerId, from, to)
            }
        }
            .flatMapLatest { it }
            .combine(
                prefs.settings
                    .map { it.historyMinDistanceMeters to it.historyMaxAccuracyMeters }
                    .distinctUntilChanged()
            ) { pings, (minDistanceM, maxAccuracyM) ->
                // History is the user's own view: every reading is shown, rejected ones
                // dimmed, subject only to the user's accuracy and distance settings.
                HistoryThinning.process(pings, maxAccuracyM, minDistanceM)
            }
            // A full day of pings is thinned with distance math per point; keep it off Main.
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _addresses = MutableStateFlow<Map<Long, String>>(emptyMap())
    val addresses: StateFlow<Map<Long, String>> = _addresses

    init {
        viewModelScope.launch {
            val (_, pubHex) = keyManager.ensureKeypair()
            _selfPubkeyHex.value = pubHex
            // Default to "Me" if no peer selected yet
            if (_selectedPeerId.value == null) {
                _selectedPeerId.value = pubHex
            }
        }
        viewModelScope.launch {
            // Reverse geocoding is opt-in: the platform Geocoder sends the queried
            // coordinates off-device, so only look up addresses when the user has enabled it.
            // Re-evaluates live when the toggle flips (collectLatest cancels the in-flight run).
            heartbeats
                .combine(
                    prefs.settings.map { it.reverseGeocodingEnabled }.distinctUntilChanged()
                ) { pings, enabled -> pings to enabled }
                .collectLatest { (pings, enabled) ->
                    if (!enabled) {
                        _addresses.value = emptyMap()
                        return@collectLatest
                    }
                    val cached = _addresses.value
                    // Only accepted readings have a position worth geocoding: a no-fix row's
                    // placeholder coordinates must not become an address lookup.
                    val pending = pings.filter { it.id !in cached && it.isAccepted }
                    // A device sitting still reports the same spot over and over: look each
                    // place up once (to ~11 m) and give every ping there the same address.
                    fun placeKey(lat: Double, lng: Double) =
                        "${Math.round(lat * 10_000)},${Math.round(lng * 10_000)}"
                    val known = pings.mapNotNull { p -> cached[p.id]?.let { placeKey(p.lat, p.lng) to it } }
                        .toMap().toMutableMap()
                    var lookups = 0
                    for ((key, group) in pending.groupBy { placeKey(it.lat, it.lng) }) {
                        val addr = known[key] ?: run {
                            if (lookups++ > 0) delay(250)
                            val first = group.first()
                            Geocoding.reverseGeocode(context, first.lat, first.lng)
                        } ?: continue
                        known[key] = addr
                        _addresses.update { current -> current + group.associate { it.id to addr } }
                    }
                }
        }
    }

    fun selectPeer(peerId: String) {
        _selectedPeerId.value = peerId
        _addresses.value = emptyMap()
    }

    fun selectDay(dayStartMs: Long) {
        _selectedDayStart.value = dayStartMs
        _addresses.value = emptyMap()
        resetTimeRange()
    }

    fun setTimeRange(startMs: Long, endMs: Long) {
        _startTimeOffset.value = startMs
        _endTimeOffset.value = endMs
        _addresses.value = emptyMap()
    }

    fun resetTimeRange() {
        _startTimeOffset.value = 0L
        _endTimeOffset.value = DAY_MS - 1
    }

    fun prevDay() {
        _selectedDayStart.update { shiftDayStart(it, -1) }
        _addresses.value = emptyMap()
        resetTimeRange()
    }

    fun nextDay() {
        val today = todayStartMs()
        _selectedDayStart.update { ms -> minOf(shiftDayStart(ms, 1), today) }
        _addresses.value = emptyMap()
        resetTimeRange()
    }

    fun isToday(): Boolean = _selectedDayStart.value == todayStartMs()

    companion object {
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        fun todayStartMs(): Long = startOfDay(Calendar.getInstance())

        /**
         * Local midnight [deltaDays] away from the day containing [dayStartMs]. Uses calendar
         * arithmetic rather than adding a fixed 24h so the result stays anchored to local
         * midnight across daylight-saving transitions (a local day can be 23h or 25h).
         */
        private fun shiftDayStart(dayStartMs: Long, deltaDays: Int): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = dayStartMs
                add(Calendar.DAY_OF_YEAR, deltaDays)
            }
            return startOfDay(cal)
        }

        private fun startOfDay(cal: Calendar): Long {
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
    }
}
