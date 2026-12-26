package com.locapeer.geofence

import com.locapeer.data.entity.GeofenceEntity
import com.locapeer.util.GeoMath
import com.locapeer.util.GeofencePolygon
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.w3c.dom.Element
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * Import/export of geofence areas as GeoJSON or KML, the two formats other mapping tools
 * understand. Circles have no native representation in either format, so they are written
 * as a Point with a `radiusMetres` property (a KML ExtendedData value) and read back that
 * way; polygons are written as standard Polygon geometries. An area's colour is a `color` value of
 * the same kind, holding a [GeofenceColor] id.
 */
object GeofenceExchange {

    data class ImportedArea(
        val name: String,
        val lat: Double,
        val lng: Double,
        val radiusMetres: Int,
        val polygon: String?,
        val color: GeofenceColor = GeofenceColor.DEFAULT
    )

    /**
     * What a file held: its usable [areas], and how many others were [skipped]. An entry made of
     * several polygons counts as that many areas.
     */
    data class ParsedFile(val areas: List<ImportedArea>, val skipped: Int)

    /**
     * Collects a file's areas up to the import cap; past it the rest are only counted. Every ring runs
     * through the O(n^2) simplicity check, so a large file must not be able to make the parser validate
     * thousands of them for nothing.
     */
    private class Collector {
        private val areas = ArrayList<ImportedArea>()
        private var skipped = 0

        /** One entry of the file, with a way to read each area in it. One without any is skipped. */
        fun addEntry(parts: List<() -> ImportedArea?>) {
            if (parts.isEmpty()) skipped++
            parts.forEach { read ->
                val area = if (areas.size < MAX_IMPORTED_AREAS) read() else null
                if (area != null) areas += area else skipped++
            }
        }

        fun result() = ParsedFile(areas, skipped)
    }

    private const val DEFAULT_RADIUS_M = 500
    private val WHITESPACE = Regex("\\s+")

    // --- Export ---

    fun exportGeoJson(areas: List<GeofenceEntity>): String {
        val features = buildJsonArray {
            areas.forEach { area ->
                add(featureFor(area))
            }
        }
        return buildJsonObject {
            put("type", "FeatureCollection")
            put("features", features)
        }.toString()
    }

    private fun featureFor(area: GeofenceEntity): JsonObject {
        val ring = GeofencePolygon.decode(area.polygon)
        val geometry = if (ring != null) {
            buildJsonObject {
                put("type", "Polygon")
                put(
                    "coordinates",
                    buildJsonArray {
                        add(
                            buildJsonArray {
                                // GeoJSON rings are closed: repeat the first vertex.
                                (ring + ring.first()).forEach { (lat, lng) ->
                                    add(buildJsonArray {
                                        add(JsonPrimitive(lng))
                                        add(JsonPrimitive(lat))
                                    })
                                }
                            }
                        )
                    }
                )
            }
        } else {
            buildJsonObject {
                put("type", "Point")
                put(
                    "coordinates",
                    buildJsonArray {
                        add(JsonPrimitive(area.lng))
                        add(JsonPrimitive(area.lat))
                    }
                )
            }
        }
        return buildJsonObject {
            put("type", "Feature")
            put(
                "properties",
                buildJsonObject {
                    put("name", area.name)
                    if (ring == null) put("radiusMetres", area.radiusMetres)
                    put("color", GeofenceColor.fromId(area.color).id)
                }
            )
            put("geometry", geometry)
        }
    }

    fun exportKml(areas: List<GeofenceEntity>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        areas.forEach { area ->
            val ring = GeofencePolygon.decode(area.polygon)
            append("  <Placemark>\n")
            append("    <name>").append(escapeXml(area.name)).append("</name>\n")
            if (ring != null) {
                append("    <Polygon><outerBoundaryIs><LinearRing><coordinates>")
                (ring + ring.first()).forEach { (lat, lng) ->
                    append(lng).append(',').append(lat).append(",0 ")
                }
                append("</coordinates></LinearRing></outerBoundaryIs></Polygon>\n")
            } else {
                append("    <Point><coordinates>")
                append(area.lng).append(',').append(area.lat).append(",0")
                append("</coordinates></Point>\n")
            }
            append("    <ExtendedData>")
            if (ring == null) {
                append("<Data name=\"radiusMetres\"><value>").append(area.radiusMetres).append("</value></Data>")
            }
            append("<Data name=\"color\"><value>").append(GeofenceColor.fromId(area.color).id).append("</value></Data>")
            append("</ExtendedData>\n")
            append("  </Placemark>\n")
        }
        append("</Document>\n</kml>\n")
    }

    private fun escapeXml(value: String): String = buildString {
        value.forEach { c ->
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                // XML allows no other control character, not even escaped: one in a name (pasted, or
                // from an imported file) would make the whole export unreadable.
                '\t', '\n', '\r' -> append(c)
                else -> if (c >= ' ') append(c)
            }
        }
    }

    // --- Import ---

    /**
     * Parses [text] as GeoJSON or KML, choosing by content so a mislabelled file still
     * works. Returns no areas when the file holds no usable ones.
     */
    fun parse(text: String, fileName: String? = null): ParsedFile {
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.isEmpty()) return ParsedFile(emptyList(), skipped = 0)
        val fallbackBase = fileName?.substringBeforeLast('.')?.trim().orEmpty()
        val parsed = if (trimmed.startsWith("<")) {
            parseKml(trimmed, fallbackBase)
        } else {
            parseGeoJson(trimmed, fallbackBase)
        }
        // The file is untrusted: cap how long a name can be (a multi-kilobyte name would be
        // drawn as one enormous map-label bitmap). The area cap is enforced while parsing; see
        // [Collector].
        return parsed.copy(areas = parsed.areas.map { it.copy(name = capAreaName(it.name)) })
    }

    private fun parseGeoJson(text: String, fallbackBase: String): ParsedFile {
        val root = Json.parseToJsonElement(text)
        val features = when (root.objectOrNull()?.string("type")) {
            "FeatureCollection" -> root.jsonObject["features"].jsonArray().orEmpty()
            "Feature" -> listOf(root)
            else -> emptyList()
        }
        val collector = Collector()
        features.forEachIndexed { index, feature -> collector.addEntry(partsOfFeature(feature, index, fallbackBase)) }
        return collector.result()
    }

    private fun partsOfFeature(
        feature: JsonElement,
        index: Int,
        fallbackBase: String,
    ): List<() -> ImportedArea?> {
        val obj = feature.objectOrNull() ?: return emptyList()
        val geometry = obj["geometry"]?.objectOrNull() ?: return emptyList()
        val properties = obj["properties"]?.objectOrNull()
        val name = properties?.string("name")?.takeIf { it.isNotBlank() }
            ?: fallbackBase.takeIf { it.isNotBlank() }
            ?: "Area ${index + 1}"
        val coordinates = geometry["coordinates"].jsonArray() ?: return emptyList()
        val color = GeofenceColor.fromId(properties?.string("color"))
        return when (geometry.string("type")) {
            "Point" -> listOf { circleFromJson(name, coordinates, properties)?.copy(color = color) }
            "Polygon" -> listOf { areaForRing(name, ringFromJson(coordinates.firstOrNull().jsonArray()), color) }
            "MultiPolygon" -> coordinates.mapIndexed { part, polygon ->
                { areaForRing(partName(name, part), ringFromJson(polygon.jsonArray()?.firstOrNull().jsonArray()), color) }
            }
            else -> emptyList()
        }
    }

    private fun circleFromJson(name: String, coordinates: JsonArray, properties: JsonObject?): ImportedArea? {
        val lng = coordinates.getOrNull(0)?.numberOrNull() ?: return null
        val lat = coordinates.getOrNull(1)?.numberOrNull() ?: return null
        if (!validPoint(lat, lng)) return null
        val radius = properties?.number("radiusMetres")
            ?: properties?.number("radius")
            ?: DEFAULT_RADIUS_M.toDouble()
        return ImportedArea(name, lat, lng, clampRadius(radius), null)
    }

    /**
     * The name for polygon [part] of an entry made of several: "Campus", "Campus (2)", "Campus (3)".
     * The number has to survive the cap on a name's length.
     */
    private fun partName(name: String, part: Int): String {
        if (part == 0) return name
        val number = " (${part + 1})"
        return name.trim().take(MAX_AREA_NAME_CHARS - number.length).trimEnd() + number
    }

    /**
     * Whether [xml] has a document type declaration before its root element, the only place one
     * may stand. Checked here because Android's parser takes none of the features set in
     * [secureDocumentBuilderFactory]: it would expand entities a file declares, and a small file
     * of nested ones can grow until memory runs out. No KML writer declares one.
     */
    internal fun hasDoctype(xml: String): Boolean {
        var at = 0
        while (true) {
            while (at < xml.length && (xml[at].isWhitespace() || xml[at] == '\uFEFF')) at++
            val end = when {
                xml.startsWith("<?", at) -> "?>"
                xml.startsWith("<!--", at) -> "-->"
                else -> return xml.startsWith("<!DOCTYPE", at, ignoreCase = true)
            }
            val close = xml.indexOf(end, at + 2)
            if (close < 0) return false
            at = close + end.length
        }
    }

    private fun parseKml(text: String, fallbackBase: String): ParsedFile {
        require(!hasDoctype(text)) { "KML with a document type declaration is not accepted" }
        val document = secureDocumentBuilderFactory().newDocumentBuilder()
            .parse(InputSource(StringReader(text)))
        val nodes = document.getElementsByTagName("*")
        val collector = Collector()
        var nodeIndex = 0
        var index = 0
        while (true) {
            val node = nodes.item(nodeIndex++) ?: break
            val element = node as? Element ?: continue
            if (element.localNameOrTag() != "Placemark") continue
            collector.addEntry(partsOfPlacemark(element, index++, fallbackBase))
        }
        return collector.result()
    }

    private fun partsOfPlacemark(
        placemark: Element,
        index: Int,
        fallbackBase: String,
    ): List<() -> ImportedArea?> {
        val name = placemark.child("name")?.textContent?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: fallbackBase.takeIf { it.isNotBlank() }
            ?: "Area ${index + 1}"
        val color = GeofenceColor.fromId(placemark.data("color"))
        val polygons = placemark.descendants("Polygon")
        if (polygons.isNotEmpty()) {
            return polygons.mapIndexed { part, polygon ->
                {
                    val coordinates = polygon.descendant("outerBoundaryIs")?.descendant("coordinates")?.textContent
                    areaForRing(partName(name, part), parseCoordinates(coordinates), color)
                }
            }
        }
        val point = placemark.descendant("Point") ?: return emptyList()
        return listOf { circleFromPoint(name, point, placemark)?.copy(color = color) }
    }

    private fun circleFromPoint(name: String, point: Element, placemark: Element): ImportedArea? {
        val pair = parseCoordinates(point.descendant("coordinates")?.textContent)?.firstOrNull() ?: return null
        if (!validPoint(pair.first, pair.second)) return null
        val radius = placemark.data("radiusMetres", "radius")?.toDoubleOrNull()
            ?: DEFAULT_RADIUS_M.toDouble()
        return ImportedArea(name, pair.first, pair.second, clampRadius(radius), null)
    }

    /** The ExtendedData value stored under the first of [names] in the file. */
    private fun Element.data(vararg names: String): String? =
        descendants("Data").firstOrNull { it.getAttribute("name") in names }?.child("value")?.textContent?.trim()

    private fun areaForRing(name: String, points: List<Pair<Double, Double>>?, color: GeofenceColor): ImportedArea? {
        // Closed rings repeat the first point at the end, and a traced one may repeat any point.
        val all = points.orEmpty()
        val drawn = all.filterIndexed { i, point -> point != all[(i + 1) % all.size] }
        if (drawn.size < 3 || drawn.any { !validPoint(it.first, it.second) }) return null
        // A traced boundary can have thousands of points; the engine and the editor take fewer.
        val open = GeoMath.simplifyRing(drawn, GeofencePolygon.MAX_POINTS)
        if (!GeoMath.isRingSimple(open)) return null
        val (lat, lng) = GeoMath.ringCentroid(open)
        val radius = clampRadius(GeoMath.ringBoundingRadiusMetres(open))
        return ImportedArea(name, lat, lng, radius, GeofencePolygon.encode(open), color)
    }

    /**
     * KML coordinate tuples are `lng,lat[,alt]`, whitespace separated. One bad tuple rejects the
     * whole ring: skipping just that vertex imports a different area than the file describes.
     */
    private fun parseCoordinates(raw: String?): List<Pair<Double, Double>>? {
        if (raw.isNullOrBlank()) return null
        val pairs = raw.trim().split(WHITESPACE).map { tuple ->
            val parts = tuple.split(',')
            val lng = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
            val lat = parts.getOrNull(1)?.toDoubleOrNull() ?: return null
            lat to lng
        }
        return pairs.takeIf { it.isNotEmpty() }
    }

    /**
     * One GeoJSON ring of `[lng, lat]` pairs. Like [parseCoordinates], one malformed pair rejects
     * the ring instead of shrinking it.
     */
    private fun ringFromJson(points: JsonArray?): List<Pair<Double, Double>>? {
        if (points == null) return null
        return points.map { point ->
            val coordinates = point as? JsonArray ?: return null
            val lng = coordinates.getOrNull(0)?.numberOrNull() ?: return null
            val lat = coordinates.getOrNull(1)?.numberOrNull() ?: return null
            lat to lng
        }
    }

    private fun secureDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            val _ = runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            val _ = runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            val _ = runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            val _ = runCatching { setXIncludeAware(false) }
            val _ = runCatching { isExpandEntityReferences = false }
        }

    private fun validPoint(lat: Double, lng: Double): Boolean = GeoMath.isValidCoordinate(lat, lng)

    /**
     * Radius in metres, clamped to the editor's 50 m - 50 km range. A non-finite value from an
     * untrusted file takes the default: `Double.roundToInt()` throws for NaN, which failed the
     * whole import over one unusable property, and an overflowing number (Infinity) would
     * otherwise become a 50 km area.
     */
    private fun clampRadius(metres: Double): Int =
        if (!metres.isFinite()) DEFAULT_RADIUS_M
        else areaRadiusMetres(metres)

    // --- Small JSON/DOM helpers ---

    private fun JsonElement.objectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.number(key: String): Double? =
        (this[key] as? JsonPrimitive)?.content?.toDoubleOrNull()

    private fun JsonElement.numberOrNull(): Double? =
        (this as? JsonPrimitive)?.content?.toDoubleOrNull()

    private fun Element.localNameOrTag(): String = localName ?: tagName.substringAfter(':')

    private fun Element.child(tag: String): Element? {
        val children = childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.localNameOrTag() == tag) return child
        }
        return null
    }

    private fun Element.descendant(tag: String): Element? = descendants(tag).firstOrNull()

    private fun Element.descendants(tag: String): List<Element> {
        val found = ArrayList<Element>()
        val nodes = getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as? Element ?: continue
            if (element.localNameOrTag() == tag) found += element
        }
        return found
    }
}

/**
 * The node as an array, or null when it is absent or not an array. The library's `jsonArray`
 * property throws instead, so one feature with malformed coordinates failed the whole import
 * where the KML path skips just that placemark.
 */
private fun JsonElement?.jsonArray(): JsonArray? = (this as? JsonArray)

/** Longest area name kept, matching the backup-restore cap. */
internal const val MAX_AREA_NAME_CHARS = 100
/** Most areas one import file may add. */
internal const val MAX_IMPORTED_AREAS = 200
/** Largest import file read, in characters. */
internal const val MAX_IMPORT_FILE_CHARS = 2_000_000

internal fun capAreaName(name: String): String = name.trim().take(MAX_AREA_NAME_CHARS)
