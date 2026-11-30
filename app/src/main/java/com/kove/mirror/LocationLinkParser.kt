package com.kove.mirror

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

sealed class ParsedLocationInput {
    data class Coordinates(
        val latitude: Double,
        val longitude: Double,
        val label: String? = null
    ) : ParsedLocationInput()

    data class QueryOnly(val query: String) : ParsedLocationInput()
    object Unsupported : ParsedLocationInput()
}

/**
 * Parses shared location intents: geo: URIs, Google/Apple/Yandex/OSM map URLs
 * (including short-link redirect resolution), and plain coordinate or address strings.
 */
object LocationLinkParser {

    private const val MAX_REDIRECT_HOPS = 5
    private const val NETWORK_TIMEOUT_MS = 5000
    private const val MAX_HTML_SCAN_BYTES = 64 * 1024
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val GEO_QUERY_COORD_REGEX =
        Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)(?:\s*\((.+)\))?\s*$""")
    private val BANG_COORD_REGEX = Regex("""!3d(-?\d+(?:\.\d+)?)!4d(-?\d+(?:\.\d+)?)""")
    private val AT_COORD_REGEX = Regex("""/@(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""")
    private val PLACE_PATH_REGEX = Regex("""/place/([^/@?#]+)""")
    private val OSM_HASH_REGEX = Regex("""#map=\d+/(-?\d+(?:\.\d+)?)/(-?\d+(?:\.\d+)?)""")
    private val PLAIN_COORD_REGEX =
        Regex("""(-?\d{1,2}\.\d{3,})\s*[,;\s]\s*(-?\d{1,3}\.\d{3,})""")
    private val SIMPLE_PAIR_REGEX =
        Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)(?:\s*\((.+)\))?""")
    private val HTML_META_OR_URL_REGEX =
        Regex("""https?://(?:www\.|maps\.)?(?:google\.[^"'\s<>]+|yandex\.[^"'\s<>]+|maps\.apple\.com[^"'\s<>]*|openstreetmap\.org[^"'\s<>]*)""")
    private val HTML_CENTER_PARAM_REGEX =
        Regex("""(?:center|ll)=(-?\d+(?:\.\d+)?)(?:%2C|,)(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

    /**
     * Parses a raw URI string or shared text into coordinates, a geocodable query, or Unsupported.
     * Must be called off the main thread when [resolveShortLinks] is true.
     */
    fun parseIntentInput(rawTextOrUri: String, resolveShortLinks: Boolean = true): ParsedLocationInput {
        val trimmed = rawTextOrUri.trim()
        if (trimmed.isEmpty()) return ParsedLocationInput.Unsupported

        if (trimmed.startsWith("geo:", ignoreCase = true)) {
            return parseGeoUri(trimmed)
        }

        val extractedUrl = extractMapUrl(trimmed)
        if (extractedUrl != null) {
            val resolvedUrl = if (resolveShortLinks && isShortMapUrl(extractedUrl)) {
                resolveRedirectUrl(extractedUrl)
            } else {
                extractedUrl
            }

            val urlResult = parseMapUrl(resolvedUrl)
            if (urlResult !is ParsedLocationInput.Unsupported) {
                return urlResult
            }

            // If resolvedUrl came from a short link and still yielded nothing, try HTML hint if any
            if (resolvedUrl != extractedUrl) {
                val origResult = parseMapUrl(extractedUrl)
                if (origResult !is ParsedLocationInput.Unsupported) {
                    return origResult
                }
            }
        }

        // Plain-text coordinates (e.g., "41.0082, 28.9784" or "Meeting point: 41.0082, 28.9784")
        val plainMatch = PLAIN_COORD_REGEX.find(trimmed)
        if (plainMatch != null) {
            val lat = plainMatch.groupValues[1].toDoubleOrNull()
            val lon = plainMatch.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && isValidCoord(lat, lon)) {
                val label = trimmed.replace(plainMatch.value, "")
                    .trim(' ', '\n', '\r', ':', '-', ',', ';')
                    .takeIf { it.isNotBlank() && it.length <= 80 }
                return ParsedLocationInput.Coordinates(lat, lon, label)
            }
        }

        // Fallback: short text address/place name (exclude non-map URLs)
        if (!trimmed.contains("http://", ignoreCase = true) &&
            !trimmed.contains("https://", ignoreCase = true) &&
            trimmed.length in 2..160
        ) {
            val singleLine = trimmed.replace('\n', ' ').replace('\r', ' ').trim()
            if (singleLine.length in 2..160) {
                return ParsedLocationInput.QueryOnly(singleLine)
            }
        }

        return ParsedLocationInput.Unsupported
    }

    /**
     * Checks quickly whether a raw input might require network calls (short link or text query).
     */
    fun mightNeedNetworkResolution(rawTextOrUri: String): Boolean {
        val trimmed = rawTextOrUri.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("geo:", ignoreCase = true)) {
            return parseGeoUri(trimmed) is ParsedLocationInput.QueryOnly
        }
        val url = extractMapUrl(trimmed)
        if (url != null) {
            return isShortMapUrl(url) || parseMapUrl(url) is ParsedLocationInput.QueryOnly
        }
        return PLAIN_COORD_REGEX.find(trimmed) == null && trimmed.length in 2..160
    }

    private fun isValidCoord(lat: Double, lon: Double): Boolean {
        return !lat.isNaN() && !lon.isNaN() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(lat == 0.0 && lon == 0.0)
    }

    private fun parseGeoUri(raw: String): ParsedLocationInput {
        val ssp = raw.substringAfter(':', "")
        if (ssp.isBlank()) return ParsedLocationInput.Unsupported

        val qMarkIdx = ssp.indexOf('?')
        val coordPart = if (qMarkIdx >= 0) ssp.substring(0, qMarkIdx) else ssp
        val queryPart = if (qMarkIdx >= 0) ssp.substring(qMarkIdx + 1) else ""

        val coordTokens = coordPart.split(',')
        val baseLat = coordTokens.getOrNull(0)?.trim()?.toDoubleOrNull()
        val baseLon = coordTokens.getOrNull(1)?.trim()?.toDoubleOrNull()

        val params = parseQueryParams(queryPart)
        val rawQ = params["q"]?.trim()

        if (!rawQ.isNullOrEmpty()) {
            val match = GEO_QUERY_COORD_REGEX.matchEntire(rawQ)
            if (match != null) {
                val qLat = match.groupValues[1].toDoubleOrNull()
                val qLon = match.groupValues[2].toDoubleOrNull()
                val label = match.groupValues[3].trim().takeIf { it.isNotEmpty() }
                if (qLat != null && qLon != null && isValidCoord(qLat, qLon)) {
                    return ParsedLocationInput.Coordinates(qLat, qLon, label)
                }
            }
        }

        if (baseLat != null && baseLon != null && isValidCoord(baseLat, baseLon)) {
            return ParsedLocationInput.Coordinates(
                latitude = baseLat,
                longitude = baseLon,
                label = rawQ?.takeIf { it.isNotBlank() }
            )
        }

        if (!rawQ.isNullOrBlank()) {
            return ParsedLocationInput.QueryOnly(rawQ)
        }

        return ParsedLocationInput.Unsupported
    }

    private fun extractMapUrl(text: String): String? {
        for (match in URL_REGEX.findAll(text)) {
            val cleaned = match.value.trimEnd('.', ',', ')', ';', ']', '>', '"', '\'')
            if (isRecognizedMapUrl(cleaned)) {
                return cleaned
            }
        }
        return null
    }

    private fun isRecognizedMapUrl(urlStr: String): Boolean {
        val uri = try {
            URI(urlStr)
        } catch (_: Exception) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase() ?: ""
        return host == "maps.app.goo.gl" ||
            (host == "goo.gl" && path.startsWith("/maps")) ||
            host.startsWith("maps.google.") ||
            ((host.startsWith("google.") || host.startsWith("www.google.")) && path.startsWith("/maps")) ||
            host == "maps.apple.com" ||
            ((host == "yandex.com" || host == "yandex.com.tr" || host == "yandex.ru") && path.startsWith("/maps")) ||
            host == "openstreetmap.org" ||
            host == "www.openstreetmap.org" ||
            host == "osm.org"
    }

    private fun isShortMapUrl(urlStr: String): Boolean {
        val uri = try {
            URI(urlStr)
        } catch (_: Exception) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase() ?: ""
        return host == "maps.app.goo.gl" ||
            (host == "goo.gl" && path.startsWith("/maps")) ||
            (host == "osm.org" && path.startsWith("/go/")) ||
            ((host == "yandex.com" || host == "yandex.com.tr" || host == "yandex.ru") && path.startsWith("/maps/-/"))
    }

    private fun resolveRedirectUrl(startUrl: String): String {
        var currentUrl = startUrl
        repeat(MAX_REDIRECT_HOPS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = NETWORK_TIMEOUT_MS
                    readTimeout = NETWORK_TIMEOUT_MS
                    setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return currentUrl
                    val resolved = URL(URL(currentUrl), location).toString()
                    if (resolved == currentUrl) return currentUrl
                    currentUrl = resolved
                    // Stop early if the new URL already contains clear map coordinates
                    if (parseMapUrl(currentUrl) is ParsedLocationInput.Coordinates) {
                        return currentUrl
                    }
                } else if (code == HttpURLConnection.HTTP_OK) {
                    // Some short links serve a 200 HTML wrapper containing the canonical/og URL or coords
                    if (parseMapUrl(currentUrl) is ParsedLocationInput.Coordinates) {
                        return currentUrl
                    }
                    val htmlHint = scanHtmlForMapUrlOrCoords(conn)
                    return htmlHint ?: currentUrl
                } else {
                    return currentUrl
                }
            } catch (e: Exception) {
                DebugLogger.warning("⚠️ Redirect resolution failed for $currentUrl: ${e.message}")
                return currentUrl
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {}
            }
        }
        return currentUrl
    }

    private fun scanHtmlForMapUrlOrCoords(conn: HttpURLConnection): String? {
        return try {
            val reader = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8))
            val sb = StringBuilder()
            val buf = CharArray(2048)
            var total = 0
            while (total < MAX_HTML_SCAN_BYTES) {
                val read = reader.read(buf)
                if (read <= 0) break
                sb.append(buf, 0, read)
                total += read
            }
            val html = sb.toString()

            // First check for an embedded canonical/share map URL that parses to coordinates
            for (match in HTML_META_OR_URL_REGEX.findAll(html)) {
                val candidate = match.value.replace("&amp;", "&")
                if (parseMapUrl(candidate) is ParsedLocationInput.Coordinates) {
                    return candidate
                }
            }

            // Fallback: check !3d..!4d.. or center=lat%2Clon inside static map image or inline JSON
            val bang = BANG_COORD_REGEX.find(html)
            if (bang != null) {
                val lat = bang.groupValues[1].toDoubleOrNull()
                val lon = bang.groupValues[2].toDoubleOrNull()
                if (lat != null && lon != null && isValidCoord(lat, lon)) {
                    return "https://maps.google.com/?q=$lat,$lon"
                }
            }
            val center = HTML_CENTER_PARAM_REGEX.find(html)
            if (center != null) {
                val lat = center.groupValues[1].toDoubleOrNull()
                val lon = center.groupValues[2].toDoubleOrNull()
                if (lat != null && lon != null && isValidCoord(lat, lon)) {
                    return "https://maps.google.com/?q=$lat,$lon"
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseMapUrl(urlStr: String): ParsedLocationInput {
        val uri = try {
            URI(urlStr)
        } catch (_: Exception) {
            return ParsedLocationInput.Unsupported
        }
        val host = uri.host?.lowercase() ?: return ParsedLocationInput.Unsupported
        val path = uri.rawPath ?: ""
        val params = parseQueryParams(uri.rawQuery ?: "")
        val fragment = uri.rawFragment ?: ""

        // 1. Apple Maps
        if (host == "maps.apple.com") {
            val label = params["q"]?.takeIf { it.isNotBlank() }
                ?: params["name"]?.takeIf { it.isNotBlank() }
                ?: params["address"]?.takeIf { it.isNotBlank() }
            for (key in listOf("ll", "daddr", "sll", "coordinate")) {
                val coords = parseLatLonPair(params[key])
                if (coords != null) {
                    return ParsedLocationInput.Coordinates(coords.first, coords.second, label ?: coords.third)
                }
            }
            val query = params["q"] ?: params["address"] ?: params["name"]
            return if (!query.isNullOrBlank()) ParsedLocationInput.QueryOnly(query) else ParsedLocationInput.Unsupported
        }

        // 2. Yandex Maps (IMPORTANT: Yandex uses lon,lat order!)
        if ((host == "yandex.com" || host == "yandex.com.tr" || host == "yandex.ru") && path.startsWith("/maps")) {
            val label = params["text"]?.takeIf { it.isNotBlank() }
            for (key in listOf("pt", "whatshere[point]", "ll")) {
                val lonLat = parseLonLatPair(params[key])
                if (lonLat != null) {
                    return ParsedLocationInput.Coordinates(lonLat.first, lonLat.second, label)
                }
            }
            if (!label.isNullOrBlank()) {
                return ParsedLocationInput.QueryOnly(label)
            }
            return ParsedLocationInput.Unsupported
        }

        // 3. OpenStreetMap
        if (host == "openstreetmap.org" || host == "www.openstreetmap.org" || host == "osm.org") {
            val mlat = params["mlat"]?.toDoubleOrNull()
            val mlon = params["mlon"]?.toDoubleOrNull()
            if (mlat != null && mlon != null && isValidCoord(mlat, mlon)) {
                return ParsedLocationInput.Coordinates(mlat, mlon)
            }
            val hashMatch = OSM_HASH_REGEX.find(fragment)
            if (hashMatch != null) {
                val lat = hashMatch.groupValues[1].toDoubleOrNull()
                val lon = hashMatch.groupValues[2].toDoubleOrNull()
                if (lat != null && lon != null && isValidCoord(lat, lon)) {
                    return ParsedLocationInput.Coordinates(lat, lon)
                }
            }
            val query = params["query"]
            return if (!query.isNullOrBlank()) ParsedLocationInput.QueryOnly(query) else ParsedLocationInput.Unsupported
        }

        // 4. Google Maps
        if (host.startsWith("maps.google.") || host.startsWith("google.") || host.startsWith("www.google.")) {
            val placeLabel = extractGooglePlaceLabel(path)

            // Priority 1: !3dLAT!4dLON (exact pin location)
            val bangMatch = BANG_COORD_REGEX.find(urlStr)
            if (bangMatch != null) {
                val lat = bangMatch.groupValues[1].toDoubleOrNull()
                val lon = bangMatch.groupValues[2].toDoubleOrNull()
                if (lat != null && lon != null && isValidCoord(lat, lon)) {
                    return ParsedLocationInput.Coordinates(lat, lon, placeLabel)
                }
            }

            // Priority 2: query parameters with lat,lon
            for (key in listOf("q", "query", "ll", "destination", "daddr", "center")) {
                val coords = parseLatLonPair(params[key])
                if (coords != null) {
                    return ParsedLocationInput.Coordinates(coords.first, coords.second, coords.third ?: placeLabel)
                }
            }

            // Priority 3: /@lat,lon viewport center
            val atMatch = AT_COORD_REGEX.find(urlStr)
            if (atMatch != null) {
                val lat = atMatch.groupValues[1].toDoubleOrNull()
                val lon = atMatch.groupValues[2].toDoubleOrNull()
                if (lat != null && lon != null && isValidCoord(lat, lon)) {
                    return ParsedLocationInput.Coordinates(lat, lon, placeLabel)
                }
            }

            // Priority 4: place label or query text without coordinates
            val textQuery = placeLabel
                ?: params["q"]?.takeIf { it.isNotBlank() }
                ?: params["query"]?.takeIf { it.isNotBlank() }
                ?: params["destination"]?.takeIf { it.isNotBlank() }
            if (!textQuery.isNullOrBlank()) {
                return ParsedLocationInput.QueryOnly(textQuery)
            }
        }

        return ParsedLocationInput.Unsupported
    }

    private fun extractGooglePlaceLabel(rawPath: String): String? {
        val match = PLACE_PATH_REGEX.find(rawPath) ?: return null
        val decoded = safeUrlDecode(match.groupValues[1].replace('+', ' ')).trim()
        if (decoded.isEmpty()) return null
        // Ignore if the /place/ segment is itself just coordinates
        if (SIMPLE_PAIR_REGEX.matchEntire(decoded) != null) return null
        return decoded
    }

    private fun parseLatLonPair(value: String?): Triple<Double, Double, String?>? {
        if (value.isNullOrBlank()) return null
        val match = SIMPLE_PAIR_REGEX.find(value.trim()) ?: return null
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        if (!isValidCoord(lat, lon)) return null
        val label = match.groupValues[3].trim().takeIf { it.isNotEmpty() }
        return Triple(lat, lon, label)
    }

    private fun parseLonLatPair(value: String?): Pair<Double, Double>? {
        if (value.isNullOrBlank()) return null
        val parts = value.trim().split(',')
        if (parts.size < 2) return null
        val lon = parts[0].trim().toDoubleOrNull() ?: return null
        val lat = parts[1].trim().toDoubleOrNull() ?: return null
        if (!isValidCoord(lat, lon)) return null
        return Pair(lat, lon)
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val key = safeUrlDecode(if (eqIdx >= 0) pair.substring(0, eqIdx) else pair)
            val value = if (eqIdx >= 0) safeUrlDecode(pair.substring(eqIdx + 1)) else ""
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun safeUrlDecode(raw: String): String {
        return try {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
    }
}
