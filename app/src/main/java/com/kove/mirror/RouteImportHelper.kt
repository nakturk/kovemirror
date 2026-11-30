package com.kove.mirror

import android.content.Context
import android.net.Uri
import org.osmdroid.util.GeoPoint
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * Parses KML, KMZ and GPX route files into lists of GeoPoints.
 */
object RouteImportHelper {

    enum class RouteFileFormat { GPX, KML, KMZ }

    data class CachedExternalRouteFile(
        val file: File,
        val displayName: String,
        val format: RouteFileFormat
    )

    data class ParsedRoute(
        val name: String,
        val points: List<GeoPoint>
    )

    private const val EXTERNAL_CACHE_DIR = "external_imports"
    private const val MAX_EXTERNAL_FILE_BYTES = 50L * 1024L * 1024L
    private const val CACHE_TTL_MS = 10L * 60L * 1000L

    /**
     * Parses full KML/KMZ documents with styles, POIs, colors, and descriptions.
     */
    fun parseKmlDocument(context: Context, uri: Uri): KmlDocument? {
        val fileName = getFileName(context, uri)
        val ext = fileName.substringAfterLast('.', "").lowercase()

        return when (ext) {
            "kml" -> context.contentResolver.openInputStream(uri)?.use { KmlParser.parseKml(it) }
            "kmz" -> context.contentResolver.openInputStream(uri)?.use { KmlParser.parseKmz(it, context) }
            else -> {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val bytes = stream.readBytes()
                    if (isZipMagic(bytes) && zipContainsKml(bytes.inputStream())) {
                        KmlParser.parseKmz(bytes.inputStream(), context)
                    } else {
                        val text = String(bytes, StandardCharsets.UTF_8).trim()
                        if (text.contains("<kml", ignoreCase = true)) {
                            KmlParser.parseKml(bytes.inputStream())
                        } else null
                    }
                }
            }
        }
    }

    /**
     * Detects format from URI and parses accordingly.
     * Returns a list of routes (a single file may contain multiple tracks).
     */
    fun parseUri(context: Context, uri: Uri): List<ParsedRoute> {
        val fileName = getFileName(context, uri)
        val ext = fileName.substringAfterLast('.', "").lowercase()

        return when (ext) {
            "gpx" -> context.contentResolver.openInputStream(uri)?.use { parseGpx(it) } ?: emptyList()
            "kml", "kmz" -> {
                val doc = parseKmlDocument(context, uri)
                doc?.placemarks?.mapNotNull { pm ->
                    if (pm.points.isNotEmpty()) {
                        ParsedRoute(name = pm.name.ifEmpty { "KML Track" }, points = pm.points)
                    } else null
                } ?: emptyList()
            }
            else -> {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val bytes = stream.readBytes()
                    if (isZipMagic(bytes) && zipContainsKml(bytes.inputStream())) {
                        val doc = KmlParser.parseKmz(bytes.inputStream(), context)
                        return@use doc.placemarks.mapNotNull { pm ->
                            if (pm.points.isNotEmpty()) {
                                ParsedRoute(name = pm.name.ifEmpty { "KML Track" }, points = pm.points)
                            } else null
                        }
                    }
                    val text = String(bytes, StandardCharsets.UTF_8).trim()
                    when {
                        text.contains("<gpx", ignoreCase = true) -> parseGpx(bytes.inputStream())
                        text.contains("<kml", ignoreCase = true) -> {
                            val doc = KmlParser.parseKml(bytes.inputStream())
                            doc.placemarks.mapNotNull { pm ->
                                if (pm.points.isNotEmpty()) ParsedRoute(pm.name, pm.points) else null
                            }
                        }
                        else -> emptyList()
                    }
                } ?: emptyList()
            }
        }
    }

    /**
     * Copies an external content:// or file:// URI to app cache while temporary URI permissions
     * are active, validates that it is a real GPX/KML/KMZ file, and returns metadata.
     */
    fun copyAndValidateExternalUri(context: Context, uri: Uri): CachedExternalRouteFile? {
        val cacheDir = File(context.cacheDir, EXTERNAL_CACHE_DIR).apply { mkdirs() }
        cleanupOldExternalCache(cacheDir)

        val displayName = getFileName(context, uri).takeIf { it.isNotBlank() && it != "unknown" }
            ?: "Imported Route"
        val tempFile = File(cacheDir, "ext_${System.currentTimeMillis()}.tmp")

        try {
            val input = context.contentResolver.openInputStream(uri) ?: return null
            var totalBytes = 0L
            input.use { ins ->
                FileOutputStream(tempFile).use { fos ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = ins.read(buffer)
                        if (read < 0) break
                        totalBytes += read
                        if (totalBytes > MAX_EXTERNAL_FILE_BYTES) {
                            throw IllegalStateException("External file exceeds size limit")
                        }
                        fos.write(buffer, 0, read)
                    }
                }
            }

            if (totalBytes == 0L) {
                tempFile.delete()
                return null
            }

            val format = detectFormatFromFile(tempFile, displayName)
            if (format == null) {
                tempFile.delete()
                return null
            }

            val ext = when (format) {
                RouteFileFormat.GPX -> "gpx"
                RouteFileFormat.KML -> "kml"
                RouteFileFormat.KMZ -> "kmz"
            }
            val finalFile = File(cacheDir, "ext_${System.currentTimeMillis()}.$ext")
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            return CachedExternalRouteFile(
                file = finalFile,
                displayName = displayName,
                format = format
            )
        } catch (e: Exception) {
            DebugLogger.warning("⚠️ Failed to cache/validate external URI $uri: ${e.message}")
            tempFile.delete()
            return null
        }
    }

    fun detectFormatFromFile(file: File, displayName: String): RouteFileFormat? {
        val header = ByteArray(8192)
        val headerLen = try {
            FileInputStream(file).use { it.read(header) }
        } catch (_: Exception) {
            return null
        }
        if (headerLen <= 0) return null
        val headerSlice = if (headerLen == header.size) header else header.copyOf(headerLen)

        if (isZipMagic(headerSlice)) {
            return try {
                FileInputStream(file).use { fis ->
                    if (zipContainsKml(fis)) RouteFileFormat.KMZ else null
                }
            } catch (_: Exception) {
                null
            }
        }

        // Check up to 64KB of text for <gpx or <kml tags (handles large comments/headers)
        val snippet = ByteArray(minOf(file.length(), 65536L).toInt())
        val snippetLen = try {
            FileInputStream(file).use { it.read(snippet) }
        } catch (_: Exception) {
            headerLen
        }
        val text = String(snippet, 0, snippetLen.coerceAtLeast(0), StandardCharsets.UTF_8)
        if (text.contains("<gpx", ignoreCase = true)) return RouteFileFormat.GPX
        if (text.contains("<kml", ignoreCase = true)) return RouteFileFormat.KML

        // Reject obvious binary files (NUL byte in header) even if filename has a route extension
        if (headerSlice.any { it == 0.toByte() }) {
            return null
        }

        return when (displayName.substringAfterLast('.', "").lowercase()) {
            "gpx" -> if (text.contains("<xml", ignoreCase = true) || text.contains("<")) RouteFileFormat.GPX else null
            "kml" -> if (text.contains("<xml", ignoreCase = true) || text.contains("<")) RouteFileFormat.KML else null
            else -> null
        }
    }

    private fun isZipMagic(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte())
    }

    private fun zipContainsKml(input: InputStream): Boolean {
        return try {
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".kml", ignoreCase = true)) {
                        return true
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun cleanupOldExternalCache(cacheDir: File) {
        val now = System.currentTimeMillis()
        val files = cacheDir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.forEachIndexed { index, f ->
            if (index >= 5 || (now - f.lastModified()) > CACHE_TTL_MS) {
                f.delete()
            }
        }
    }

    // ─── GPX Parser ─────────────────────────────────────────────

    private fun parseGpx(input: InputStream): List<ParsedRoute> {
        val routes = mutableListOf<ParsedRoute>()
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(input, "UTF-8")

        var currentPoints = mutableListOf<GeoPoint>()
        var currentName = ""
        var inTrack = false
        var inRoute = false
        var inName = false
        var inPoint = false
        var inEle = false
        var pendingLat = 0.0
        var pendingLon = 0.0
        var pendingEle = 0.0
        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name?.lowercase()) {
                        "trk" -> { inTrack = true; currentPoints = mutableListOf(); currentName = "" }
                        "rte" -> { inRoute = true; currentPoints = mutableListOf(); currentName = "" }
                        "name" -> { if (inTrack || inRoute) inName = true }
                        "trkpt", "rtept", "wpt" -> {
                            inPoint = true
                            pendingLat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull() ?: 0.0
                            pendingLon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull() ?: 0.0
                            pendingEle = 0.0
                        }
                        "ele" -> { if (inPoint) inEle = true }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inName) {
                        currentName = parser.text?.trim() ?: ""
                    }
                    if (inEle) {
                        pendingEle = parser.text?.trim()?.toDoubleOrNull() ?: 0.0
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name?.lowercase()) {
                        "trkpt", "rtept", "wpt" -> {
                            if (inPoint && (pendingLat != 0.0 || pendingLon != 0.0)) {
                                currentPoints.add(GeoPoint(pendingLat, pendingLon, pendingEle))
                            }
                            inPoint = false
                        }
                        "ele" -> inEle = false
                        "trk" -> {
                            if (currentPoints.isNotEmpty()) {
                                routes.add(ParsedRoute(
                                    name = currentName.ifEmpty { "Track ${routes.size + 1}" },
                                    points = currentPoints.toList()
                                ))
                            }
                            inTrack = false
                        }
                        "rte" -> {
                            if (currentPoints.isNotEmpty()) {
                                routes.add(ParsedRoute(
                                    name = currentName.ifEmpty { "Route ${routes.size + 1}" },
                                    points = currentPoints.toList()
                                ))
                            }
                            inRoute = false
                        }
                        "name" -> inName = false
                    }
                }
            }
            eventType = parser.next()
        }

        // If we got waypoints but no tracks/routes, wrap them
        if (routes.isEmpty() && currentPoints.isNotEmpty()) {
            routes.add(ParsedRoute("Waypoints", currentPoints.toList()))
        }

        return routes
    }

    // ─── KML Parser ─────────────────────────────────────────────

    private fun parseKml(input: InputStream): List<ParsedRoute> {
        val routes = mutableListOf<ParsedRoute>()
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(input, "UTF-8")

        var currentName = ""
        var inPlacemark = false
        var inName = false
        var inCoordinates = false
        var coordinatesBuilder = StringBuilder()
        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "Placemark" -> { inPlacemark = true; currentName = "" }
                        "name" -> { if (inPlacemark) inName = true }
                        "coordinates" -> { inCoordinates = true; coordinatesBuilder = StringBuilder() }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inName) {
                        currentName = parser.text?.trim() ?: ""
                    }
                    if (inCoordinates) {
                        coordinatesBuilder.append(parser.text ?: "")
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "coordinates" -> {
                            inCoordinates = false
                            val points = parseKmlCoordinates(coordinatesBuilder.toString())
                            if (points.size >= 2) {
                                routes.add(ParsedRoute(
                                    name = currentName.ifEmpty { "Route ${routes.size + 1}" },
                                    points = points
                                ))
                            }
                        }
                        "Placemark" -> inPlacemark = false
                        "name" -> inName = false
                    }
                }
            }
            eventType = parser.next()
        }
        return routes
    }

    private fun parseKmlCoordinates(raw: String): List<GeoPoint> {
        val points = mutableListOf<GeoPoint>()
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return points

        // KML coordinates format: lon,lat,altitude separated by whitespace
        val tuples = trimmed.split(Regex("\\s+"))
        for (tuple in tuples) {
            val parts = tuple.split(",")
            if (parts.size >= 2) {
                val lon = parts[0].toDoubleOrNull()
                val lat = parts[1].toDoubleOrNull()
                val alt = if (parts.size >= 3) parts[2].toDoubleOrNull() ?: 0.0 else 0.0
                if (lat != null && lon != null) {
                    points.add(GeoPoint(lat, lon, alt))
                }
            }
        }
        return points
    }

    // ─── KMZ Handler ────────────────────────────────────────────

    private fun parseKmz(input: InputStream): List<ParsedRoute> {
        val zipStream = ZipInputStream(input)
        var entry = zipStream.nextEntry
        while (entry != null) {
            if (entry.name.endsWith(".kml", ignoreCase = true)) {
                // Read the KML content without closing the ZipInputStream
                val bytes = zipStream.readBytes()
                zipStream.closeEntry()
                return parseKml(bytes.inputStream())
            }
            zipStream.closeEntry()
            entry = zipStream.nextEntry
        }
        return emptyList()
    }

    // ─── Utility ────────────────────────────────────────────────

    fun getFileName(context: Context, uri: Uri): String {
        // Try to get display name from content resolver
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                return cursor.getString(nameIndex) ?: "unknown"
            }
        }
        return uri.lastPathSegment ?: "unknown"
    }
}
