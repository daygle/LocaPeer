package com.locapeer.geofence

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.locapeer.onboarding.PermissionManager
import com.locapeer.onboarding.rememberPermissionRefusal
import com.locapeer.ui.components.AppSlider
import android.annotation.SuppressLint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Fence
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import com.locapeer.ui.theme.locaPeerTopAppBarColors
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.android.gms.location.LocationServices
import com.locapeer.R
import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.util.GeoMath
import com.locapeer.util.Geocoding
import com.locapeer.util.GeofencePolygon
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.maplibre.android.geometry.LatLng
import kotlin.math.roundToInt

/**
 * Formats a coordinate with a fixed locale. These strings are parsed back with
 * toDoubleOrNull(), which only accepts '.' - a locale-dependent ',' separator would
 * make the field unparseable and block saving.
 */
private fun formatCoord(value: Double): String = "%.6f".format(java.util.Locale.US, value)

/**
 * [saved] while the field still shows it, else [typed]. The field holds fewer digits than an
 * imported area can have, and storing the rounded value would count a mere rename as moving the area,
 * which makes the alerts forget who is inside.
 */
internal fun coordinateToSave(typed: Double, text: String, saved: Double?): Double =
    if (saved != null && formatCoord(saved) == text) saved else typed

/**
 * Which geometry an editor is drawing. Both shapes share the name, map and validation
 * plumbing; the circle path keeps its centre + radius fields, the polygon path draws a
 * ring point by point on the map.
 */
private enum class GeofenceShape { CIRCLE, POLYGON }

/** One undoable editor state: the shape, the ring and the circle fields as they were. */
private data class PolygonEditorSnapshot(
    val shape: GeofenceShape,
    val points: List<Pair<Double, Double>>,
    val latText: String,
    val lngText: String,
    val radiusText: String,
    val leftRingAs: CircleFields?
)

/** Cap on undo depth: enough for a drawing session, bounded so state stays small. */
private const val MAX_UNDO_STEPS = 50

/**
 * Full-screen editor for a shared geofence *area*: a circle (centre + radius) or a
 * polygon ring. Existing areas open in the shape they were saved as.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("MissingPermission")
@Composable
internal fun GeofenceAreaDialog(
    existing: GeofenceEntity?,
    addressSearchEnabled: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, lat: Double, lng: Double, radiusMetres: Int, polygon: String?, color: GeofenceColor) -> Unit
) {
    val context = LocalContext.current
    val fusedLocation = remember { LocationServices.getFusedLocationProviderClient(context) }
    val scope = rememberCoroutineScope()

    val existingRing = remember(existing?.id) { GeofencePolygon.decode(existing?.polygon) }
    var shape by remember { mutableStateOf(if (existingRing != null) GeofenceShape.POLYGON else GeofenceShape.CIRCLE) }
    var polygonPoints by remember { mutableStateOf(existingRing ?: emptyList()) }

    var name by remember { mutableStateOf(existing?.name ?: "") }
    var color by remember { mutableStateOf(GeofenceColor.fromId(existing?.color)) }
    var latText by remember { mutableStateOf(existing?.lat?.let { formatCoord(it) } ?: "") }
    var lngText by remember { mutableStateOf(existing?.lng?.let { formatCoord(it) } ?: "") }
    var radiusText by remember { mutableStateOf((existing?.radiusMetres ?: 500).toString()) }
    var submitted by remember { mutableStateOf(false) }
    var loadingMyLocation by remember { mutableStateOf(false) }
    var recenterTo by remember { mutableStateOf<LatLng?>(null) }
    var capReached by remember { mutableStateOf(false) }
    var editingPointIndex by remember { mutableStateOf<Int?>(null) }
    var undoStack by remember { mutableStateOf<List<PolygonEditorSnapshot>>(emptyList()) }
    var redoStack by remember { mutableStateOf<List<PolygonEditorSnapshot>>(emptyList()) }

    // The circle fields as they were when the user last switched from the polygon to the circle.
    var leftRingAs by remember { mutableStateOf<CircleFields?>(null) }

    fun circleFields() = CircleFields(latText, lngText, radiusText)

    fun snapshot() = PolygonEditorSnapshot(shape, polygonPoints, latText, lngText, radiusText, leftRingAs)

    fun recordEdit() {
        undoStack = (undoStack + snapshot()).takeLast(MAX_UNDO_STEPS)
        redoStack = emptyList()
    }

    fun restoreSnapshot(value: PolygonEditorSnapshot) {
        shape = value.shape
        polygonPoints = value.points
        latText = value.latText
        lngText = value.lngText
        radiusText = value.radiusText
        leftRingAs = value.leftRingAs
    }

    fun undoEdit() {
        val previous = undoStack.lastOrNull() ?: return
        redoStack = (redoStack + snapshot()).takeLast(MAX_UNDO_STEPS)
        undoStack = undoStack.dropLast(1)
        restoreSnapshot(previous)
        capReached = false
    }

    fun redoEdit() {
        val next = redoStack.lastOrNull() ?: return
        undoStack = (undoStack + snapshot()).takeLast(MAX_UNDO_STEPS)
        redoStack = redoStack.dropLast(1)
        restoreSnapshot(next)
        capReached = false
    }

    fun goToMyLocation() {
        loadingMyLocation = true
        // Complete covers success, failure and cancellation, so the spinner always stops.
        fusedLocation.lastLocation.addOnCompleteListener { task ->
            loadingMyLocation = false
            val loc = if (task.isSuccessful) task.result else null
            if (loc == null) {
                Toast.makeText(context, R.string.contacts_no_location_yet, Toast.LENGTH_SHORT).show()
                return@addOnCompleteListener
            }
            if (shape == GeofenceShape.CIRCLE) {
                latText = formatCoord(loc.latitude)
                lngText = formatCoord(loc.longitude)
            }
            recenterTo = LatLng(loc.latitude, loc.longitude)
        }
    }

    val locationRefusal = rememberPermissionRefusal(Manifest.permission.ACCESS_FINE_LOCATION)
    val askForLocation = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        when {
            granted.values.any { it } -> goToMyLocation()
            locationRefusal.onRefused() -> PermissionManager.openAppDetailsSettings(context)
        }
    }

    // Address search (forward geocoding). Hidden while the "Look Up Addresses" opt-in
    // is off (queries go to the OS geocoding backend) and when the device has no
    // geocoder backend at all, e.g. emulators or de-Googled ROMs.
    val geocoderAvailable = remember { Geocoding.isAvailable() }
    val showAddressSearch = addressSearchEnabled && geocoderAvailable
    var addressQuery by remember { mutableStateOf("") }
    var searchingFor by remember { mutableStateOf<String?>(null) }
    val searching = searchingFor != null
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var searchResults by remember { mutableStateOf<List<Geocoding.Match>>(emptyList()) }
    var searchAttempted by remember { mutableStateOf(false) }
    val performSearch: () -> Unit = {
        val query = addressQuery.trim()
        if (query.isNotEmpty() && searchingFor != query) {
            // A search for other text replaces the one still running, whose answer is out of date.
            searchJob?.cancel()
            searchingFor = query
            searchResults = emptyList()
            searchAttempted = false
            searchJob = scope.launch {
                try {
                    val results = Geocoding.forwardGeocode(context, query)
                    // Drop stale results: the user may have edited the query mid-flight.
                    if (addressQuery.trim() == query) {
                        searchResults = results
                        searchAttempted = true
                    }
                } finally {
                    // Not when a newer search has taken over.
                    if (searchingFor == query) searchingFor = null
                }
            }
        }
    }

    val lat = latText.toDoubleOrNull()
    val lng = lngText.toDoubleOrNull()
    val radiusValue = radiusText.toIntOrNull()
    val radiusForMap = (radiusValue ?: 500).coerceIn(MIN_AREA_RADIUS_M, MAX_AREA_RADIUS_M)
    val nameError = submitted && name.isBlank()
    val latError = submitted && shape == GeofenceShape.CIRCLE && (lat == null || lat !in -90.0..90.0)
    val lngError = submitted && shape == GeofenceShape.CIRCLE && (lng == null || lng !in -180.0..180.0)
    val radiusError = submitted && shape == GeofenceShape.CIRCLE &&
        (radiusValue == null || radiusValue !in MIN_AREA_RADIUS_M..MAX_AREA_RADIUS_M)
    val polygonValid = polygonPoints.size >= 3 && GeoMath.isRingSimple(polygonPoints)
    val polygonError = submitted && shape == GeofenceShape.POLYGON && !polygonValid
    val isValid = name.isNotBlank() && when (shape) {
        GeofenceShape.CIRCLE ->
            lat != null && lat in -90.0..90.0 &&
                lng != null && lng in -180.0..180.0 &&
                radiusValue != null && radiusValue in MIN_AREA_RADIUS_M..MAX_AREA_RADIUS_M
        GeofenceShape.POLYGON -> polygonValid
    }

    /** Switching to a polygon keeps the user's circle intent; see [ringForCircle]. */
    fun circleToPolygon() {
        polygonPoints = ringForCircle(polygonPoints, leftRingAs, circleFields(), radiusForMap)
    }

    /**
     * Switching back to a circle uses the ring's centroid and the radius of a circle with
     * the same area. The bounding radius would almost double a long, thin area.
     */
    fun polygonToCircle() {
        if (polygonPoints.size >= 3) {
            val (cLat, cLng) = GeoMath.ringCentroid(polygonPoints)
            latText = formatCoord(cLat)
            lngText = formatCoord(cLng)
            radiusText = areaRadiusMetres(GeoMath.ringEffectiveRadiusMetres(polygonPoints)).toString()
        }
        leftRingAs = circleFields()
    }

    val initialCamera = remember { existing?.let { LatLng(it.lat, it.lng) } }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    colors = locaPeerTopAppBarColors(),
                    title = { Text(if (existing != null) stringResource(R.string.geo_edit_title) else stringResource(R.string.geo_new_title)) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_cancel))
                        }
                    },
                    actions = {
                        Button(
                            onClick = {
                                submitted = true
                                if (!isValid) return@Button
                                when (shape) {
                                    GeofenceShape.CIRCLE -> onSave(
                                        name,
                                        coordinateToSave(lat!!, latText, existing?.lat),
                                        coordinateToSave(lng!!, lngText, existing?.lng),
                                        radiusValue!!,
                                        null,
                                        color
                                    )
                                    GeofenceShape.POLYGON -> {
                                        val (cLat, cLng) = GeoMath.ringCentroid(polygonPoints)
                                        val boundingRadius =
                                            areaRadiusMetres(GeoMath.ringBoundingRadiusMetres(polygonPoints))
                                        onSave(name, cLat, cLng, boundingRadius, GeofencePolygon.encode(polygonPoints), color)
                                    }
                                }
                            },
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Text(if (existing != null) stringResource(R.string.common_save) else stringResource(R.string.common_create))
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                // Interactive map picker
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .clipToBounds()
                ) {
                    GeofencePickerMap(
                        lat = lat,
                        lng = lng,
                        radiusMetres = radiusForMap,
                        polygon = polygonPoints,
                        polygonMode = shape == GeofenceShape.POLYGON,
                        color = color,
                        initialCamera = initialCamera,
                        recenterTo = recenterTo,
                        onRecentered = { recenterTo = null },
                        onPointSelected = { la, ln ->
                            if (shape == GeofenceShape.POLYGON) {
                                if (polygonPoints.size < GeofencePolygon.MAX_POINTS) {
                                    recordEdit()
                                    polygonPoints = polygonPoints + (la to ln)
                                    capReached = false
                                } else {
                                    capReached = true
                                }
                            } else {
                                latText = formatCoord(la)
                                lngText = formatCoord(ln)
                            }
                        },
                        onVertexMoved = { index, la, ln ->
                            if (index in polygonPoints.indices) {
                                polygonPoints = polygonPoints.toMutableList()
                                    .also { it[index] = la to ln }
                            }
                        },
                        onVertexDragStart = { recordEdit() },
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds()
                    )

                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.End
                    ) {
                        if (shape == GeofenceShape.CIRCLE) {
                            SmallFloatingActionButton(
                                onClick = { radiusText = stepRadius(radiusForMap, up = true).toString() },
                                containerColor = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Icon(Icons.Default.Add, stringResource(R.string.geo_cd_radius_increase))
                            }
                            SmallFloatingActionButton(
                                onClick = { radiusText = stepRadius(radiusForMap, up = false).toString() },
                                containerColor = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Icon(Icons.Default.Remove, stringResource(R.string.geo_cd_radius_decrease))
                            }
                        }
                        SmallFloatingActionButton(
                            onClick = {
                                if (PermissionManager.hasLocationPermission(context)) goToMyLocation()
                                else {
                                    locationRefusal.onAsk()
                                    askForLocation.launch(
                                        arrayOf(
                                            Manifest.permission.ACCESS_FINE_LOCATION,
                                            Manifest.permission.ACCESS_COARSE_LOCATION
                                        )
                                    )
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            if (loadingMyLocation) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.MyLocation, stringResource(R.string.geo_cd_my_location))
                            }
                        }
                    }

                    val hint = when {
                        shape == GeofenceShape.POLYGON -> stringResource(R.string.geo_polygon_hint)
                        lat == null || lng == null -> stringResource(R.string.geo_hint_tap)
                        else -> stringResource(R.string.geo_hint_move)
                    }
                    val showHintAtTop = shape == GeofenceShape.POLYGON || lat == null || lng == null
                    val hintAlign = if (showHintAtTop) Alignment.TopCenter else Alignment.BottomCenter
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .align(hintAlign)
                            .padding(8.dp)
                    ) {
                        Text(
                            hint,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }

                // Configuration form
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.geo_basic_info), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text(stringResource(R.string.common_name)) },
                            placeholder = { Text(stringResource(R.string.geo_name_placeholder)) },
                            isError = nameError,
                            supportingText = if (nameError) { { Text(stringResource(R.string.geo_name_required)) } } else null,
                            singleLine = true,
                            leadingIcon = { Icon(Icons.Default.Fence, null) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.geo_shape), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = shape == GeofenceShape.CIRCLE,
                                onClick = {
                                    if (shape != GeofenceShape.CIRCLE) {
                                        recordEdit()
                                        polygonToCircle()
                                        shape = GeofenceShape.CIRCLE
                                    }
                                },
                                label = { Text(stringResource(R.string.geo_shape_circle)) },
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = shape == GeofenceShape.POLYGON,
                                onClick = {
                                    if (shape != GeofenceShape.POLYGON) {
                                        recordEdit()
                                        circleToPolygon()
                                        shape = GeofenceShape.POLYGON
                                    }
                                },
                                label = { Text(stringResource(R.string.geo_shape_polygon)) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    GeofenceColorPicker(selected = color, onSelected = { color = it })

                    if (showAddressSearch) {
                        HorizontalDivider(thickness = 0.5.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.geo_search_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            OutlinedTextField(
                                value = addressQuery,
                                onValueChange = { addressQuery = it; searchAttempted = false },
                                label = { Text(stringResource(R.string.geo_search_label)) },
                                placeholder = { Text(stringResource(R.string.geo_search_placeholder)) },
                                singleLine = true,
                                leadingIcon = { Icon(Icons.Default.Search, null) },
                                trailingIcon = {
                                    if (searching) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else if (addressQuery.isNotBlank()) {
                                        IconButton(onClick = performSearch) {
                                            Icon(Icons.Default.Search, contentDescription = stringResource(R.string.geo_cd_search))
                                        }
                                    }
                                },
                                supportingText = if (searchAttempted && searchResults.isEmpty()) {
                                    { Text(stringResource(R.string.geo_search_no_results)) }
                                } else null,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { performSearch() }),
                                modifier = Modifier.fillMaxWidth()
                            )
                            searchResults.forEach { match ->
                                Surface(
                                    onClick = {
                                        if (shape == GeofenceShape.CIRCLE) {
                                            latText = formatCoord(match.lat)
                                            lngText = formatCoord(match.lng)
                                        } else if (polygonPoints.size < GeofencePolygon.MAX_POINTS) {
                                            // A place picked in polygon mode becomes the next vertex.
                                            recordEdit()
                                            polygonPoints = polygonPoints + (match.lat to match.lng)
                                            capReached = false
                                        } else {
                                            capReached = true
                                        }
                                        recenterTo = LatLng(match.lat, match.lng)
                                        addressQuery = match.label
                                        searchResults = emptyList()
                                        searchAttempted = false
                                    },
                                    shape = MaterialTheme.shapes.medium,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.LocationOn,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(Modifier.width(12.dp))
                                        Text(match.label, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                    }

                    if (shape == GeofenceShape.CIRCLE) {
                        HorizontalDivider(thickness = 0.5.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.history_detail_coordinates), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedTextField(
                                    value = latText,
                                    onValueChange = { latText = it },
                                    label = { Text(stringResource(R.string.geo_latitude)) },
                                    isError = latError,
                                    supportingText = if (latError) { { Text(stringResource(R.string.geo_lat_range)) } } else null,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                )
                                OutlinedTextField(
                                    value = lngText,
                                    onValueChange = { lngText = it },
                                    label = { Text(stringResource(R.string.geo_longitude)) },
                                    isError = lngError,
                                    supportingText = if (lngError) { { Text(stringResource(R.string.geo_lng_range)) } } else null,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                )
                            }
                        }

                        HorizontalDivider(thickness = 0.5.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(R.string.geo_radius), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                // Typing here updates radiusText, the same state the slider reads from,
                                // so entering a value moves the slider (and vice versa) automatically.
                                // Cap the digit count so a pasted value can't overflow Int and make
                                // toIntOrNull() return null (which would snap the slider to the fallback).
                                // One digit beyond MAX_AREA_RADIUS_M's width still lets an out-of-range entry
                                // surface through normal validation.
                                val maxRadiusDigits = MAX_AREA_RADIUS_M.toString().length + 1
                                OutlinedTextField(
                                    value = radiusText,
                                    onValueChange = { input -> radiusText = input.filter { it.isDigit() }.take(maxRadiusDigits) },
                                    label = { Text(stringResource(R.string.geo_radius)) },
                                    isError = radiusError,
                                    singleLine = true,
                                    suffix = { Text("m") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.width(160.dp)
                                )
                            }
                            AppSlider(
                                value = radiusForMap.toFloat(),
                                onValueChange = { radiusText = it.roundToInt().toString() },
                                valueRange = MIN_AREA_RADIUS_M.toFloat()..MAX_AREA_RADIUS_M.toFloat(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                if (radiusError)
                                    stringResource(R.string.geo_radius_range, MIN_AREA_RADIUS_M, MAX_AREA_RADIUS_M)
                                else
                                    com.locapeer.util.DisplayFormat.distanceValue(radiusForMap.toDouble()),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (radiusError) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        HorizontalDivider(thickness = 0.5.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.geo_shape_polygon), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            Text(
                                stringResource(R.string.geo_polygon_summary, polygonPoints.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val polygonArea = remember(polygonPoints) { GeoMath.ringAreaSquareMetres(polygonPoints) }
                            val polygonPerimeter = remember(polygonPoints) { GeoMath.ringPerimeterMetres(polygonPoints) }
                            if (polygonPoints.size >= 3) {
                                Text(
                                    "${com.locapeer.util.DisplayFormat.areaValue(polygonArea)} · " +
                                        com.locapeer.util.DisplayFormat.distanceValue(polygonPerimeter),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (polygonValid) MaterialTheme.colorScheme.onSurfaceVariant
                                            else MaterialTheme.colorScheme.error
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { undoEdit() },
                                    enabled = undoStack.isNotEmpty(),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.geo_polygon_undo))
                                }
                                OutlinedButton(
                                    onClick = { redoEdit() },
                                    enabled = redoStack.isNotEmpty(),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.geo_polygon_redo))
                                }
                                OutlinedButton(
                                    onClick = {
                                        recordEdit()
                                        polygonPoints = emptyList()
                                        capReached = false
                                    },
                                    enabled = polygonPoints.isNotEmpty(),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.geo_polygon_clear))
                                }
                            }
                            if (polygonError) {
                                Text(
                                    stringResource(
                                        if (polygonPoints.size < 3) R.string.geo_polygon_min_points
                                        else R.string.geo_polygon_edges_cross
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            if (capReached) {
                                Text(
                                    stringResource(
                                        R.string.geo_polygon_max_points,
                                        GeofencePolygon.MAX_POINTS
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            polygonPoints.forEachIndexed { index, point ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(
                                            onClickLabel = stringResource(R.string.common_edit)
                                        ) { editingPointIndex = index },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "${index + 1}. ${formatCoord(point.first)}, ${formatCoord(point.second)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        // The new point goes halfway to the next one.
                                        enabled = polygonPoints.size >= 2,
                                        onClick = {
                                            if (polygonPoints.size >= GeofencePolygon.MAX_POINTS) {
                                                capReached = true
                                            } else {
                                                recordEdit()
                                                val next = polygonPoints[(index + 1) % polygonPoints.size]
                                                val middle = GeoMath.ringCentroid(listOf(point, next))
                                                polygonPoints = polygonPoints.toMutableList()
                                                    .also { it.add(index + 1, middle) }
                                                capReached = false
                                            }
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.Add,
                                            contentDescription = stringResource(R.string.geo_polygon_insert_point),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            recordEdit()
                                            polygonPoints = polygonPoints.filterIndexed { i, _ -> i != index }
                                            capReached = false
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = stringResource(R.string.common_remove),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Tapping a point row opens numeric editing: an accessible, precise alternative to
    // dragging the vertex on the map.
    editingPointIndex?.let { index ->
        val point = polygonPoints.getOrNull(index)
        if (point != null) {
            var editLat by remember(index) { mutableStateOf(formatCoord(point.first)) }
            var editLng by remember(index) { mutableStateOf(formatCoord(point.second)) }
            val parsedLat = editLat.toDoubleOrNull()
            val parsedLng = editLng.toDoubleOrNull()
            val valuesValid = parsedLat != null && parsedLat in -90.0..90.0 &&
                parsedLng != null && parsedLng in -180.0..180.0
            AlertDialog(
                onDismissRequest = { editingPointIndex = null },
                title = { Text(stringResource(R.string.common_edit)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = editLat,
                            onValueChange = { editLat = it },
                            label = { Text(stringResource(R.string.geo_latitude)) },
                            isError = parsedLat == null || parsedLat !in -90.0..90.0,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = editLng,
                            onValueChange = { editLng = it },
                            label = { Text(stringResource(R.string.geo_longitude)) },
                            isError = parsedLng == null || parsedLng !in -180.0..180.0,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (valuesValid) {
                                recordEdit()
                                polygonPoints = polygonPoints.toMutableList()
                                    .also { it[index] = parsedLat to parsedLng }
                                editingPointIndex = null
                            }
                        },
                        enabled = valuesValid
                    ) {
                        Text(stringResource(R.string.common_save))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingPointIndex = null }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            )
        }
    }
}

/**
 * Steps the radius up or down by ~10% so the on-map buttons feel proportionate
 * across the whole 50 m - 50 km range, rounding to a tidy multiple of 10 m.
 */
private fun stepRadius(current: Int, up: Boolean): Int {
    val step = (current / 10).coerceAtLeast(10)
    val next = if (up) current + step else current - step
    return (next / 10 * 10).coerceIn(MIN_AREA_RADIUS_M, MAX_AREA_RADIUS_M)
}
