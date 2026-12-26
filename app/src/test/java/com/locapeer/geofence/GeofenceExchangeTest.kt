package com.locapeer.geofence

import com.locapeer.util.GeofencePolygon
import com.locapeer.util.GeoMath
import com.locapeer.data.entity.GeofenceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GeofenceExchangeTest {

    private fun parse(text: String, fileName: String? = null) = GeofenceExchange.parse(text, fileName).areas

    private val circle = GeofenceEntity(
        id = "circle",
        name = "Home & Work",
        lat = 51.5,
        lng = -0.12,
        radiusMetres = 250
    )

    private val polygon = GeofenceEntity(
        id = "polygon",
        name = "Park",
        lat = 0.005,
        lng = 0.005,
        radiusMetres = 628,
        polygon = "0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0"
    )

    @Test
    fun `geojson round-trips circles and polygons`() {
        val parsed = parse(
            GeofenceExchange.exportGeoJson(listOf(circle, polygon))
        )

        assertEquals(2, parsed.size)
        val exportedCircle = parsed[0]
        assertEquals("Home & Work", exportedCircle.name)
        assertEquals(51.5, exportedCircle.lat, 1e-9)
        assertEquals(-0.12, exportedCircle.lng, 1e-9)
        assertEquals(250, exportedCircle.radiusMetres)
        assertNull(exportedCircle.polygon)

        val exportedPolygon = parsed[1]
        assertEquals("Park", exportedPolygon.name)
        assertEquals(polygon.polygon, exportedPolygon.polygon)
    }

    @Test
    fun `kml round-trips circles and polygons with escaped names`() {
        val parsed = parse(
            GeofenceExchange.exportKml(listOf(circle, polygon)),
            fileName = "areas.kml"
        )

        assertEquals(2, parsed.size)
        assertEquals("Home & Work", parsed[0].name)
        assertEquals(51.5, parsed[0].lat, 1e-9)
        assertEquals(250, parsed[0].radiusMetres)
        assertEquals(polygon.polygon, parsed[1].polygon)
        // The bounding radius, as for an area drawn in the editor or restored from a backup.
        assertEquals(786, parsed[1].radiusMetres)
    }

    @Test
    fun `a control character in a name does not make the kml unreadable`() {
        val parsed = parse(
            GeofenceExchange.exportKml(listOf(circle.copy(name = "Ho\u0007me\u000B"))),
            fileName = "areas.kml"
        )

        assertEquals("Home", parsed.single().name)
    }

    @Test
    fun `geojson import accepts a closed polygon ring`() {
        val json = """
            {
              "type": "FeatureCollection",
              "features": [
                {
                  "type": "Feature",
                  "properties": { "name": "Closed" },
                  "geometry": {
                    "type": "Polygon",
                    "coordinates": [[
                      [0.0, 0.0], [0.01, 0.0], [0.01, 0.01], [0.0, 0.01], [0.0, 0.0]
                    ]]
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = parse(json)
        assertEquals(1, parsed.size)
        assertEquals("Closed", parsed[0].name)
        assertEquals("0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0", parsed[0].polygon)
    }

    @Test
    fun `kml import reads a point radius from extended data`() {
        val kml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <kml xmlns="http://www.opengis.net/kml/2.2">
              <Document>
                <Placemark>
                  <name>Office</name>
                  <Point><coordinates>-0.12,51.5,0</coordinates></Point>
                  <ExtendedData>
                    <Data name="radiusMetres"><value>300</value></Data>
                  </ExtendedData>
                </Placemark>
              </Document>
            </kml>
        """.trimIndent()

        val parsed = parse(kml)
        assertEquals(1, parsed.size)
        assertEquals("Office", parsed[0].name)
        assertEquals(51.5, parsed[0].lat, 1e-9)
        assertEquals(-0.12, parsed[0].lng, 1e-9)
        assertEquals(300, parsed[0].radiusMetres)
    }

    @Test
    fun `invalid rings are skipped rather than imported`() {
        val bowTie = """
            {"type":"Feature","properties":{"name":"Bow tie"},"geometry":{
              "type":"Polygon","coordinates":[[[0,0],[1,1],[1,0],[0,1],[0,0]]]}}
        """.trimIndent()

        assertTrue(parse(bowTie).isEmpty())
    }

    @Test
    fun `a geojson ring with one malformed vertex is skipped as a whole`() {
        val json = """
            {"type":"Feature","properties":{"name":"Broken"},"geometry":{
              "type":"Polygon","coordinates":[[[0,0],[0.01,0.01],["x",0.01],[0.01,0],[0,0]]]}}
        """.trimIndent()

        // Dropping only the bad pair would import a smaller triangle instead of failing.
        assertTrue(parse(json).isEmpty())
    }

    @Test
    fun `a kml ring with one malformed tuple is skipped as a whole`() {
        val kml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <kml xmlns="http://www.opengis.net/kml/2.2">
              <Document>
                <Placemark>
                  <name>Broken</name>
                  <Polygon><outerBoundaryIs><LinearRing><coordinates>
                    0,0,0 0.01,0.01,0 oops 0.01,0,0 0,0,0
                  </coordinates></LinearRing></outerBoundaryIs></Polygon>
                </Placemark>
              </Document>
            </kml>
        """.trimIndent()

        assertTrue(parse(kml).isEmpty())
    }

    @Test
    fun `empty input and empty collections import nothing`() {
        assertTrue(parse("").isEmpty())
        assertTrue(
            parse("""{"type":"FeatureCollection","features":[]}""").isEmpty()
        )
    }

    @Test
    fun `a NaN radius falls back to the default instead of failing the file`() {
        val json = """
            {"type":"Feature","properties":{"name":"Odd","radiusMetres":"NaN"},
             "geometry":{"type":"Point","coordinates":[0.01,0.01]}}
        """.trimIndent()

        // roundToInt() throws for NaN, which used to reject the whole file over one property.
        val parsed = parse(json)
        assertEquals(1, parsed.size)
        assertEquals(500, parsed[0].radiusMetres)
    }

    @Test
    fun `an overflowing radius falls back to the default instead of a huge area`() {
        val json = """
            {"type":"Feature","properties":{"name":"Huge","radiusMetres":1e400},
             "geometry":{"type":"Point","coordinates":[0.01,0.01]}}
        """.trimIndent()

        assertEquals(500, parse(json)[0].radiusMetres)
    }

    @Test
    fun `import stops at the area cap and keeps file order`() {
        val features = (1..MAX_IMPORTED_AREAS + 25).joinToString(",") { index ->
            """{"type":"Feature","properties":{"name":"A$index"},"geometry":{"type":"Point","coordinates":[0.001,0.001]}}"""
        }
        val json = """{"type":"FeatureCollection","features":[$features]}"""

        val parsed = parse(json)
        assertEquals(MAX_IMPORTED_AREAS, parsed.size)
        assertEquals("A1", parsed.first().name)
        assertEquals("A$MAX_IMPORTED_AREAS", parsed.last().name)
    }

    @Test
    fun `kml counts only usable placemarks toward the cap and keeps fallback numbering`() {
        val kml = buildString {
            append("<kml><Document><Placemark/>")
            repeat(MAX_IMPORTED_AREAS + 1) {
                append("<Placemark><Point><coordinates>1,2</coordinates></Point></Placemark>")
            }
            append("</Document></kml>")
        }
        val parsed = parse(kml)
        assertEquals(MAX_IMPORTED_AREAS, parsed.size)
        assertEquals("Area 2", parsed.first().name)
        assertEquals("Area ${MAX_IMPORTED_AREAS + 1}", parsed.last().name)
    }

    @Test
    fun `a geojson feature with malformed coordinates is skipped, not the whole file`() {
        val text = """
            {"type":"FeatureCollection","features":[
              {"type":"Feature","properties":{"name":"Bad point"},"geometry":{"type":"Point","coordinates":5}},
              {"type":"Feature","properties":{"name":"Bad polygon"},"geometry":{"type":"Polygon","coordinates":[7]}},
              {"type":"Feature","properties":{"name":"Good"},"geometry":{"type":"Point","coordinates":[-0.12,51.5]}}
            ]}
        """.trimIndent()

        val parsed = parse(text)

        assertEquals(listOf("Good"), parsed.map { it.name })
    }

    @Test
    fun `a geojson collection whose features is not an array imports nothing`() {
        assertTrue(parse("""{"type":"FeatureCollection","features":{}}""").isEmpty())
    }

    @Test
    fun `kml that declares a document type is refused before parsing`() {
        val body = """<kml><Placemark><name>&a;</name><Point><coordinates>1,2</coordinates></Point></Placemark></kml>"""
        val bomb = """<?xml version="1.0"?><!-- <kml> --> <!DOCTYPE kml [<!ENTITY a "b">]>$body"""

        assertTrue(GeofenceExchange.hasDoctype(bomb))
        assertThrows(IllegalArgumentException::class.java) { parse(bomb) }
        // Only a declaration counts, not the same text in a comment or a name.
        assertFalse(GeofenceExchange.hasDoctype("<?xml version=\"1.0\"?><!-- <!DOCTYPE kml> --><kml/>"))
        assertFalse(GeofenceExchange.hasDoctype("<kml><name><![CDATA[<!DOCTYPE kml>]]></name></kml>"))
        assertFalse(GeofenceExchange.hasDoctype("<?xml"))
    }

    /** A circle of [points] corners, ~1.1 km across the middle. */
    private fun kmlCircle(points: Int): String {
        val corners = (0..points).joinToString(" ") {
            val angle = 2 * Math.PI * (it % points) / points
            "${0.01 * Math.cos(angle)},${0.01 * Math.sin(angle)}"
        }
        return "<Placemark><name>Traced</name><Polygon><outerBoundaryIs><LinearRing><coordinates>" +
            "$corners</coordinates></LinearRing></outerBoundaryIs></Polygon></Placemark>"
    }

    @Test
    fun `a boundary with too many points is simplified instead of dropped`() {
        val file = GeofenceExchange.parse("<kml><Document>${kmlCircle(20_000)}</Document></kml>")

        val ring = GeofencePolygon.decode(file.areas.single().polygon)!!
        assertEquals(GeofencePolygon.MAX_POINTS, ring.size)
        assertEquals(0, file.skipped)
        // Within 0.1% of the 1.11 km radius it was drawn with.
        assertEquals(1113.2, GeoMath.ringEffectiveRadiusMetres(ring), 1.2)
    }

    @Test
    fun `entries that can not be used are counted`() {
        val bowTie = "<Placemark><Polygon><outerBoundaryIs><LinearRing><coordinates>" +
            "0,0 0.01,0.01 0.01,0 0,0.01 0,0</coordinates></LinearRing></outerBoundaryIs></Polygon></Placemark>"
        val kml = GeofenceExchange.parse("<kml><Document>${kmlCircle(8)}$bowTie</Document></kml>")
        assertEquals(1, kml.areas.size)
        assertEquals(1, kml.skipped)

        val feature = """{"type":"Feature","geometry":{"type":"Point","coordinates":[1,%s]}}"""
        val features = (List(MAX_IMPORTED_AREAS + 3) { feature.format("2") } + feature.format("95")).joinToString(",")
        val json = GeofenceExchange.parse("""{"type":"FeatureCollection","features":[$features]}""")
        assertEquals(MAX_IMPORTED_AREAS, json.areas.size)
        assertEquals(4, json.skipped)
    }

    @Test
    fun `a boundary that repeats points is imported without the repeats`() {
        val kml = "<kml><Placemark><Polygon><outerBoundaryIs><LinearRing><coordinates>" +
            "0,0 0,0 0.01,0 0.01,0.01 0.01,0.01 0,0.01 0,0 0,0</coordinates></LinearRing></outerBoundaryIs></Polygon></Placemark></kml>"
        assertEquals(4, GeofencePolygon.decode(GeofenceExchange.parse(kml).areas.single().polygon)?.size)
        val onePoint = kml.replace(Regex("<coordinates>.*</coordinates>"), "<coordinates>0,0 0,0 0,0</coordinates>")
        assertEquals(1, GeofenceExchange.parse(onePoint).skipped)
    }

    /** Corners `lng,lat` of a ~1.1 km square whose south-west corner is at 0, [lng]. */
    private fun square(lng: Double) =
        listOf(lng to 0.0, lng + 0.01 to 0.0, lng + 0.01 to 0.01, lng to 0.01, lng to 0.0)

    private fun multiPolygon(name: String, squares: List<Double>, extra: String = ""): String {
        val polygons = squares.map { lng -> square(lng).joinToString(",", "[[", "]]") { "[${it.first},${it.second}]" } }
        return """{"type":"Feature","properties":{"name":"$name"},"geometry":{"type":"MultiPolygon","coordinates":""" +
            """[${(polygons + listOf(extra).filter { it.isNotEmpty() }).joinToString(",")}]}}"""
    }

    private fun multiGeometry(name: String, squares: List<Double>) = squares.joinToString(
        "", "<kml><Placemark><name>$name</name><MultiGeometry><Point><coordinates>0,0</coordinates></Point>",
        "</MultiGeometry></Placemark></kml>"
    ) { lng ->
        "<Polygon><outerBoundaryIs><LinearRing><coordinates>" +
            square(lng).joinToString(" ") { "${it.first},${it.second}" } +
            "</coordinates></LinearRing></outerBoundaryIs></Polygon>"
    }

    @Test
    fun `every polygon of an area with several becomes an area of its own`() {
        val squares = listOf(1.0, 2.0, 3.0)
        for (text in listOf(multiPolygon("Campus", squares), multiGeometry("Campus", squares))) {
            val file = GeofenceExchange.parse(text)
            assertEquals(listOf("Campus", "Campus (2)", "Campus (3)"), file.areas.map { it.name })
            squares.zip(file.areas).forEach { (lng, area) -> assertEquals(lng + 0.005, area.lng, 1e-9) }
            assertEquals(0, file.skipped)
        }
    }

    @Test
    fun `an unusable polygon among several is counted and costs only itself`() {
        val file = GeofenceExchange.parse(multiPolygon("Campus", listOf(1.0, 2.0), extra = "[[[0,0],[1,1]]]"))
        assertEquals(listOf("Campus", "Campus (2)"), file.areas.map { it.name })
        assertEquals(1, file.skipped)
    }

    @Test
    fun `polygons past the import cap are counted`() {
        val squares = List(MAX_IMPORTED_AREAS + 5) { it * 0.1 }
        for (text in listOf(multiPolygon("Islands", squares), multiGeometry("Islands", squares))) {
            val file = GeofenceExchange.parse(text)
            assertEquals(MAX_IMPORTED_AREAS, file.areas.size)
            assertEquals(5, file.skipped)
        }
    }

    @Test
    fun `a long name keeps the number that tells its polygons apart`() {
        val names = GeofenceExchange.parse(multiPolygon("x".repeat(300), listOf(1.0, 2.0))).areas.map { it.name }
        assertEquals(listOf("x".repeat(MAX_AREA_NAME_CHARS), "x".repeat(MAX_AREA_NAME_CHARS - 4) + " (2)"), names)
    }

    @Test
    fun `an area's colour survives both formats`() {
        val areas = listOf(circle.copy(color = "BLUE"), polygon.copy(color = "ORANGE"), circle)
        val expected = listOf(GeofenceColor.BLUE, GeofenceColor.ORANGE, GeofenceColor.PURPLE)
        assertEquals(expected, parse(GeofenceExchange.exportGeoJson(areas)).map { it.color })
        assertEquals(expected, parse(GeofenceExchange.exportKml(areas)).map { it.color })
    }

    @Test
    fun `an area without a colour we know is imported in the default one`() {
        val geoJson = GeofenceExchange.exportGeoJson(listOf(circle))
        val kml = GeofenceExchange.exportKml(listOf(circle))
        val files = listOf(
            geoJson.replace("PURPLE", "#ff0000"), geoJson.replace(",\"color\":\"PURPLE\"", ""),
            kml.replace("PURPLE", "#ff0000"), kml.replace("<Data name=\"color\"><value>PURPLE</value></Data>", "")
        )
        files.forEach {
            assertFalse(it.contains("PURPLE"))
            assertEquals(GeofenceColor.DEFAULT, parse(it).single().color)
        }
    }
}
