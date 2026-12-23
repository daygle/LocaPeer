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
import java.time.ZoneId
import java.util.Calendar
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HistoryReportViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val heartbeatDao: HeartbeatDao,
    peerDao: PeerDao,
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

    /** Window start as a local wall-clock minute of the day (0..1439). */
    private val _startMinute = MutableStateFlow(0)
    val startMinute: StateFlow<Int> = _startMinute

    /** Window end as a local wall-clock minute; [MINUTES_PER_DAY] means "to the next midnight". */
    private val _endMinute = MutableStateFlow(MINUTES_PER_DAY)
    val endMinute: StateFlow<Int> = _endMinute

    /**
     * One day's readings: how many the database returned for the window, and the list after the
     * display filters hide some. Both numbers are needed: "recorded" is a fact about storage, so
     * it must not drop when the user turns on a display filter. [timeline] is the same day as
     * stops and trips for the list, with only the [shown] readings inside each.
     */
    internal data class HistoryPage(
        val recorded: Int,
        val shown: List<HeartbeatEntity>,
        val timeline: List<HistoryListEntry> = emptyList(),
    )

    /** The display-only filters, edited from this screen's filter dialog. 0 = off. */
    internal data class HistoryFilters(val minDistanceMeters: Int = 0, val maxAccuracyMeters: Int = 0) {
        val active: Boolean get() = minDistanceMeters > 0 || maxAccuracyMeters > 0
    }

    internal val filters: StateFlow<HistoryFilters> = prefs.settings
        .map { HistoryFilters(it.historyMinDistanceMeters, it.historyMaxAccuracyMeters) }
        .stateIn(viewModelScope, SharingStarted.Lazily, HistoryFilters())

    internal val page: StateFlow<HistoryPage> =
        combine(_selectedPeerId, _selectedDayStart, _startMinute, _endMinute) { peerId, dayStart, startMin, endMin ->
            if (peerId == null) {
                flowOf(emptyList())
            } else {
                // The pickers choose clock times, so the day end comes from the next local
                // midnight (a DST day is 23h or 25h) and the bounds are wall-clock minutes.
                val dayEnd = shiftDayStart(dayStart, 1)
                val (from, to) = HistoryDayWindow.bounds(
                    dayStart, dayEnd, startMin, endMin, ZoneId.systemDefault()
                )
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
                val shown = HistoryThinning.process(pings, maxAccuracyM, minDistanceM)
                HistoryPage(
                    recorded = pings.size,
                    shown = shown,
                    timeline = timeline(pings, shown, maxAccuracyM, minDistanceM),
                )
            }
            // A full day of pings is thinned with distance math per point; keep it off Main.
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Lazily, HistoryPage(0, emptyList()))

    private val _addresses = MutableStateFlow<Map<Long, String>>(emptyMap())
    val addresses: StateFlow<Map<Long, String>> = _addresses

    init {
        viewModelScope.launch {
            try {
                val (_, pubHex) = keyManager.ensureKeypair()
                _selfPubkeyHex.value = pubHex
                // Default to "Me" if no peer selected yet
                if (_selectedPeerId.value == null) {
                    _selectedPeerId.value = pubHex
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the screen usable without own history if the Keystore is unavailable.
                android.util.Log.w("HistoryReportViewModel", "Could not load identity key", e)
            }
        }
        viewModelScope.launch {
            // Reverse geocoding is opt-in: the platform Geocoder sends the queried
            // coordinates off-device, so only look up addresses when the user has enabled it.
            // Re-evaluates live when the toggle flips (collectLatest cancels the in-flight run).
            page.map { it.shown }.distinctUntilChanged()
                .combine(
                    prefs.settings.map { it.reverseGeocodingEnabled }.distinctUntilChanged()
                ) { pings, enabled -> pings to enabled }
                .collectLatest { (pings, enabled) ->
                    if (!enabled) {
                        _addresses.value = emptyMap()
                        return@collectLatest
                    }
                    // Prune only when the result changes. An equivalent query won't emit again.
                    val ids = pings.mapTo(HashSet()) { it.id }
                    val cached = _addresses.value.filterKeys { it in ids }
                    _addresses.value = cached
                    // Only accepted readings have a position worth geocoding: a no-fix row's
                    // placeholder coordinates must not become an address lookup.
                    val pending = pings.filter { it.id !in cached && it.isAccepted }
                    // A device sitting still reports the same spot over and over: look each
                    // place up once (to ~11 m) and give every ping there the same address.
                    fun placeKey(lat: Double, lng: Double) =
                        "${Math.round(lat * 10_000)},${Math.round(lng * 10_000)}"
                    val known = mutableMapOf<String, String>()
                    for (ping in pings) {
                        val address = cached[ping.id] ?: continue
                        known[placeKey(ping.lat, ping.lng)] = address
                    }
                    val (atKnownPlace, elsewhere) = pending.partition { placeKey(it.lat, it.lng) in known }
                    if (atKnownPlace.isNotEmpty()) {
                        val found = atKnownPlace.associate { it.id to known.getValue(placeKey(it.lat, it.lng)) }
                        _addresses.update { it + found }
                    }
                    var lookups = 0
                    for (group in elsewhere.groupBy { placeKey(it.lat, it.lng) }.values) {
                        if (lookups++ > 0) delay(250)
                        val first = group.first()
                        val addr = Geocoding.reverseGeocode(context, first.lat, first.lng) ?: continue
                        _addresses.update { current ->
                            group.associateByTo(current.toMutableMap(), { it.id }, { addr })
                        }
                    }
                }
        }
    }

    fun setMinDistanceMeters(meters: Int) {
        viewModelScope.launch { prefs.setHistoryMinDistanceMeters(meters) }
    }

    fun setMaxAccuracyMeters(meters: Int) {
        viewModelScope.launch { prefs.setHistoryMaxAccuracyMeters(meters) }
    }

    fun selectPeer(peerId: String) {
        _selectedPeerId.value = peerId
    }

    fun selectDay(dayStartMs: Long) {
        _selectedDayStart.value = dayStartMs
        resetTimeRange()
    }

    /**
     * Applies a picked start. A start at or after the current end would match nothing, so the
     * end moves to the end of the day instead of the list silently reading "no recorded pings".
     */
    fun setStartMinute(minuteOfDay: Int) {
        val (start, end) = HistoryDayWindow.withStart(minuteOfDay, _endMinute.value)
        _startMinute.value = start
        _endMinute.value = end
    }

    /** Applies a picked end, moving a start that would sit at or after it back to midnight. */
    fun setEndMinute(minuteOfDay: Int) {
        val (start, end) = HistoryDayWindow.withEnd(_startMinute.value, minuteOfDay)
        _startMinute.value = start
        _endMinute.value = end
    }

    fun resetTimeRange() {
        _startMinute.value = 0
        _endMinute.value = MINUTES_PER_DAY
    }

    fun prevDay() {
        _selectedDayStart.update { shiftDayStart(it, -1) }
        resetTimeRange()
    }

    fun nextDay() {
        val today = todayStartMs()
        _selectedDayStart.update { ms -> minOf(shiftDayStart(ms, 1), today) }
        resetTimeRange()
    }

    fun isToday(): Boolean = _selectedDayStart.value == todayStartMs()

    companion object {
        /**
         * The distance filter drops every repeat reading of a place, which would leave no way to
         * tell how long a stop lasted. So spans are built without it, and only their readings
         * are then limited to the ones it keeps.
         */
        internal fun timeline(
            pings: List<HeartbeatEntity>,
            shown: List<HeartbeatEntity>,
            maxAccuracyM: Int,
            minDistanceM: Int
        ): List<HistoryListEntry> {
            if (minDistanceM <= 0) return HistoryTimeline.build(shown)
            val shownIds = shown.mapTo(HashSet()) { it.id }
            return HistoryTimeline.build(HistoryThinning.process(pings, maxAccuracyM, 0)).mapNotNull { entry ->
                when (entry) {
                    is HistoryListEntry.Stop -> entry.copy(readings = entry.readings.filter { it.id in shownIds })
                    is HistoryListEntry.Trip -> entry.copy(readings = entry.readings.filter { it.id in shownIds })
                    is HistoryListEntry.Reading -> entry.takeIf { it.ping.id in shownIds }
                    is HistoryListEntry.Gap -> entry
                }
            }
        }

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
