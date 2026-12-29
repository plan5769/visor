package com.macedonga.visor.core.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

data class GeoPoint(
    val lat: Double,
    val lon: Double,
    val label: String = "",
    val timeMs: Long = System.currentTimeMillis(),
)

data class NavStep(
    val lat: Double,
    val lon: Double,
    val distanceMeters: Double,
    val instructionKo: String,
    val announcedFar: Boolean = false,
    val announcedMid: Boolean = false,
    val announcedNear: Boolean = false,
)

data class RoutePlan(
    val provider: String,
    val mode: String,
    val origin: GeoPoint,
    val destination: GeoPoint,
    val distanceMeters: Double,
    val durationSeconds: Int,
    val trafficAware: Boolean,
    val steps: List<NavStep>,
    val polyline: List<GeoPoint>,
    val trafficSummaryKo: String = "",
)

data class NavState(
    val active: Boolean,
    val destinationLabel: String = "",
    val mode: String = "car",
    val provider: String = "",
    val remainingMeters: Double = 0.0,
    val remainingSeconds: Int = 0,
    val nextInstruction: String = "",
    val nextDistanceMeters: Double = 0.0,
    val rerouteCount: Int = 0,
)

object NavigationEngine {
    private val http = OkHttpClient.Builder()
        .callTimeout(14, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(11, TimeUnit.SECONDS)
        .build()

    private val navScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastFix = AtomicReference<GeoPoint?>(null)
    private val activeJob = AtomicReference<Job?>(null)
    private val activeState = AtomicReference(NavState(active = false))

    @Volatile private var cfgProvider: () -> AssistantConfig = { AssistantConfig() }
    @Volatile private var cueSender: (suspend (String) -> Unit)? = null
    @Volatile private var logger: (String) -> Unit = {}

    fun bindRuntime(
        configProvider: () -> AssistantConfig,
        speakCue: suspend (String) -> Unit,
        log: (String) -> Unit = {},
    ) {
        cfgProvider = configProvider
        cueSender = speakCue
        logger = log
    }

    fun recordFix(lat: Double, lon: Double, label: String = "", timeMs: Long = System.currentTimeMillis()) {
        if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
            val prev = lastFix.get()
            val keepLabel = label.ifBlank { prev?.label.orEmpty() }
            lastFix.set(GeoPoint(lat, lon, keepLabel, timeMs))
        }
    }

    fun cachedFix(maxAgeMs: Long = Long.MAX_VALUE): GeoPoint? =
        lastFix.get()?.takeIf { System.currentTimeMillis() - it.timeMs <= maxAgeMs }

    fun currentState(): NavState = activeState.get()

    fun isKorea(lat: Double, lon: Double): Boolean = lat in 33.0..38.9 && lon in 124.5..132.0

    private data class NearbyPoi(
        val name: String,
        val category: String,
        val distanceMeters: Double,
        val address: String = "",
        val source: String = "",
    )

    private data class FixInfo(
        val lat: Double,
        val lon: Double,
        val accuracyMeters: Float?,
        val ageSec: Int,
        val source: String,
    )

    private val poiHttp: OkHttpClient by lazy {
        http.newBuilder()
            .callTimeout(5, TimeUnit.SECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private fun JSONObject.optClean(key: String): String =
        if (isNull(key)) "" else optString(key).trim()

    suspend fun identifyNearbyPlaces(
        context: Context,
        signText: String = "",
        radiusMeters: Int = 120,
        cfg: AssistantConfig = cfgProvider(),
    ): Pair<String, Boolean> = withContext(Dispatchers.IO) {
        val fix = resolveFixForPoi(context)
            ?: return@withContext (
                "Current GPS location is unavailable (permission denied or no recent fix). Do NOT guess which building this is; ask the wearer to enable location or read a sign/address aloud." to true
                )
        val lat = fix.lat
        val lon = fix.lon
        val r = radiusMeters.coerceIn(30, 250)
        val cleanSign = signText.trim().take(60)
        val inKr = isKorea(lat, lon)

        val sources = LinkedHashSet<String>()
        var address = ""
        val nearbyAll = ArrayList<NearbyPoi>()
        val signAll = ArrayList<NearbyPoi>()

        val hasKakao = cfg.kakaoRestApiKey.isNotBlank() && inKr
        val hasGoogle = cfg.googleMapsApiKey.isNotBlank()

        if (hasKakao) {
            val key = cfg.kakaoRestApiKey.trim()
            val catCodes = listOf("PO3", "AT4", "CT1", "SW8", "CE7", "FD6", "CS2", "HP8", "PM9", "BK9", "AD5", "MT1", "SC4", "AC5")
            coroutineScope {
                val addrJob = async { runCatching { fetchKakaoCoordAddress(key, lat, lon) }.getOrNull() }
                val signJob = if (cleanSign.isNotEmpty()) {
                    async { runCatching { fetchKakaoSignKeyword(key, cleanSign, lat, lon, maxOf(r, 300)) }.getOrDefault(emptyList()) }
                } else null
                val catJobs = catCodes.chunked(5).map { batch ->
                    async { batch.flatMap { code -> runCatching { fetchKakaoCategory(key, code, lat, lon, r) }.getOrDefault(emptyList()) } }
                }
                addrJob.await()?.let {
                    address = it
                    sources.add("kakao-addr")
                }
                signJob?.await()?.takeIf { it.isNotEmpty() }?.let {
                    signAll.addAll(it)
                    sources.add("kakao-keyword")
                }
                val catHits = catJobs.flatMap { it.await() }
                if (catHits.isNotEmpty()) {
                    nearbyAll.addAll(catHits)
                    sources.add("kakao-category")
                }
            }
        }

        val needGoogleNear = !inKr || !hasKakao || nearbyAll.size < 2
        val needGoogleSign = cleanSign.isNotEmpty() && (!inKr || !hasKakao || signAll.isEmpty())
        if (hasGoogle && (needGoogleNear || needGoogleSign)) {
            val key = cfg.googleMapsApiKey.trim()
            coroutineScope {
                val nearJob = if (needGoogleNear) {
                    async { runCatching { fetchGoogleNearby(key, lat, lon, r) }.getOrDefault(emptyList()) }
                } else null
                val signJob = if (needGoogleSign) {
                    async { runCatching { fetchGoogleTextNearby(key, cleanSign, lat, lon, maxOf(r, 300)) }.getOrDefault(emptyList()) }
                } else null
                val nearHits = nearJob?.await().orEmpty()
                if (nearHits.isNotEmpty()) {
                    nearbyAll.addAll(nearHits)
                    sources.add("google-places")
                }
                signJob?.await()?.takeIf { it.isNotEmpty() }?.let {
                    signAll.addAll(it)
                    sources.add("google-text")
                }
            }
        }

        if (address.isBlank() || nearbyAll.size < 4 || (cleanSign.isNotEmpty() && signAll.isEmpty())) {
            coroutineScope {
                val revJob = if (address.isBlank()) {
                    async { runCatching { fetchNominatimReverse(lat, lon) }.getOrNull() }
                } else null
                val ovpJob = if (nearbyAll.size < 4) {
                    async { runCatching { fetchOverpassNearby(lat, lon, r) }.getOrDefault(emptyList()) }
                } else null
                val nomSignJob = if (cleanSign.isNotEmpty() && signAll.isEmpty()) {
                    async { runCatching { fetchNominatimSignNearby(cleanSign, lat, lon, r) }.getOrDefault(emptyList()) }
                } else null

                revJob?.await()?.let {
                    address = it
                    sources.add("nominatim-reverse")
                }
                val ovpHits = ovpJob?.await().orEmpty()
                if (ovpHits.isNotEmpty()) {
                    nearbyAll.addAll(ovpHits)
                    sources.add("overpass")
                }
                nomSignJob?.await()?.takeIf { it.isNotEmpty() }?.let {
                    signAll.addAll(it)
                    sources.add("nominatim-search")
                }
            }
        }

        if (nearbyAll.isEmpty()) {
            val photonHits = runCatching { fetchPhotonReverse(lat, lon) }.getOrDefault(emptyList())
            if (photonHits.isNotEmpty()) {
                nearbyAll.addAll(photonHits)
                sources.add("photon-reverse")
            }
        }

        val nearby = dedupePois(nearbyAll, maxItems = 14)
        val normSign = cleanSign.lowercase(Locale.ROOT).filterNot { it.isWhitespace() }
        val localMatches = if (normSign.length >= 2) {
            nearby.filter {
                val n = it.name.lowercase(Locale.ROOT).filterNot { c -> c.isWhitespace() }
                n.contains(normSign) || normSign.contains(n)
            }
        } else emptyList()
        val signMatches = dedupePois(signAll + localMatches, maxItems = 6)

        val sb = StringBuilder()
        val accText = fix.accuracyMeters?.let { "±${it.toInt()}m" } ?: "±unknown"
        sb.appendLine("GPS: ${String.format(Locale.US, "%.5f, %.5f", lat, lon)} ($accText, age=${fix.ageSec}s, src=${fix.source})")
        if (fix.accuracyMeters != null && fix.accuracyMeters > 100f) {
            sb.appendLine("WARNING: GPS accuracy is coarse (±${fix.accuracyMeters.toInt()}m). Rely on visible signs rather than proximity alone.")
        }
        if (fix.ageSec > 180) {
            sb.appendLine("WARNING: GPS fix is stale (${fix.ageSec}s old). Do not assume exact building without matching signage.")
        }
        if (address.isNotBlank()) sb.appendLine("Address: $address")
        sb.appendLine("Sources: ${if (sources.isEmpty()) "none" else sources.joinToString(", ")}")

        if (cleanSign.isNotEmpty()) {
            sb.appendLine("Sign query: \"$cleanSign\"")
            if (signMatches.isNotEmpty()) {
                sb.appendLine("Sign matches:")
                for (p in signMatches) sb.appendLine(formatPoi(p, includeAddress = true))
            } else {
                sb.appendLine("Sign matches: none near this GPS spot.")
            }
        }

        if (nearby.isNotEmpty()) {
            sb.appendLine("Nearby places within ${r}m (distance-sorted; no compass filter, verify against signage/facade):")
            for (p in nearby) sb.appendLine(formatPoi(p, includeAddress = false))
        } else {
            sb.appendLine("Nearby places: none returned.")
        }
        sb.append("Guidance: Cross-check the camera facade/signs with these candidates. If uncertain, GPS is coarse, or signs are unreadable, say so honestly instead of guessing.")
        sb.toString().take(1600) to false
    }

    private fun dedupePois(items: List<NearbyPoi>, maxItems: Int): List<NearbyPoi> {
        val byKey = LinkedHashMap<String, NearbyPoi>()
        for (item in items.sortedBy { it.distanceMeters }) {
            val key = item.name.lowercase(Locale.ROOT).filterNot { it.isWhitespace() }
            if (key.isEmpty()) continue
            val prev = byKey[key]
            if (prev == null) {
                byKey[key] = item
            } else if (prev.category.isBlank() && item.category.isNotBlank() && item.distanceMeters <= prev.distanceMeters + 25.0) {
                byKey[key] = item.copy(
                    distanceMeters = minOf(prev.distanceMeters, item.distanceMeters),
                    address = item.address.ifBlank { prev.address },
                )
            }
        }
        return byKey.values.sortedBy { it.distanceMeters }.take(maxItems)
    }

    private fun formatPoi(p: NearbyPoi, includeAddress: Boolean): String {
        val cat = p.category.ifBlank { "장소" }
        val addrPart = if (includeAddress && p.address.isNotBlank()) ", ${p.address.take(45)}" else ""
        return "- ${p.name} ($cat, ${p.distanceMeters.toInt()}m$addrPart)"
    }

    private suspend fun resolveFixForPoi(context: Context): FixInfo? {
        val nowMs = System.currentTimeMillis()
        val lm = runCatching { context.getSystemService(LocationManager::class.java) }.getOrNull()
        val hasFine = runCatching {
            context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val hasCoarse = runCatching {
            context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        var bestLoc: Location? = null
        if (lm != null && (hasFine || hasCoarse)) {
            val providers = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            for (p in providers) {
                val loc = runCatching {
                    if (p == LocationManager.GPS_PROVIDER && !hasFine) null
                    else if (!lm.allProviders.contains(p)) null
                    else lm.getLastKnownLocation(p)
                }.getOrNull() ?: continue
                bestLoc = pickBetterLocation(bestLoc, loc, nowMs)
            }
            val bestAge = bestLoc?.let { if (it.time > 0L) (nowMs - it.time).coerceAtLeast(0L) else 999_999L } ?: Long.MAX_VALUE
            val bestAcc = bestLoc?.takeIf { it.hasAccuracy() && it.accuracy.isFinite() }?.accuracy ?: Float.MAX_VALUE
            if (bestAge > 20_000L || bestAcc > 50f) {
                val fresh = fetchFreshLocation(context, lm, hasFine)
                if (fresh != null) bestLoc = pickBetterLocation(bestLoc, fresh, nowMs)
            }
        }

        if (bestLoc != null) {
            val ageMs = if (bestLoc.time > 0L) (nowMs - bestLoc.time).coerceAtLeast(0L) else 0L
            val acc = bestLoc.takeIf { it.hasAccuracy() && it.accuracy.isFinite() && it.accuracy >= 0f }?.accuracy
            recordFix(bestLoc.latitude, bestLoc.longitude, "", if (bestLoc.time > 0L) bestLoc.time else nowMs)
            return FixInfo(
                lat = bestLoc.latitude,
                lon = bestLoc.longitude,
                accuracyMeters = acc,
                ageSec = (ageMs / 1000L).toInt(),
                source = bestLoc.provider ?: "gps",
            )
        }

        val cached = cachedFix(300_000L) ?: return null
        return FixInfo(
            lat = cached.lat,
            lon = cached.lon,
            accuracyMeters = null,
            ageSec = ((nowMs - cached.timeMs).coerceAtLeast(0L) / 1000L).toInt(),
            source = "cached",
        )
    }

    private fun pickBetterLocation(cur: Location?, cand: Location, nowMs: Long): Location {
        if (cur == null) return cand
        val curAge = if (cur.time > 0L) (nowMs - cur.time).coerceAtLeast(0L) else Long.MAX_VALUE
        val candAge = if (cand.time > 0L) (nowMs - cand.time).coerceAtLeast(0L) else Long.MAX_VALUE
        if (candAge + 15_000L < curAge) return cand
        if (curAge + 15_000L < candAge) return cur
        val curAcc = cur.takeIf { it.hasAccuracy() && it.accuracy.isFinite() }?.accuracy ?: Float.MAX_VALUE
        val candAcc = cand.takeIf { it.hasAccuracy() && it.accuracy.isFinite() }?.accuracy ?: Float.MAX_VALUE
        return if (candAcc < curAcc) cand else cur
    }

    private suspend fun fetchFreshLocation(context: Context, lm: LocationManager, hasFine: Boolean): Location? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        val provider = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { p ->
                runCatching {
                    (p != LocationManager.GPS_PROVIDER || hasFine) &&
                        lm.allProviders.contains(p) &&
                        lm.isProviderEnabled(p)
                }.getOrDefault(false)
            } ?: return null
        val signal = android.os.CancellationSignal()
        val done = CompletableDeferred<Location?>()
        return try {
            val started = runCatching {
                lm.getCurrentLocation(provider, signal, context.mainExecutor) { loc ->
                    done.complete(loc)
                }
                true
            }.getOrDefault(false)
            if (!started) null else withTimeoutOrNull(2_500L) { done.await() }
        } finally {
            runCatching { signal.cancel() }
        }
    }

    private fun fetchKakaoCoordAddress(apiKey: String, lat: Double, lon: Double): String? {
        val url = "https://dapi.kakao.com/v2/local/geo/coord2address.json?x=$lon&y=$lat&input_coord=WGS84"
        val req = Request.Builder().url(url).header("Authorization", "KakaoAK $apiKey").build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val docs = JSONObject(resp.body?.string().orEmpty()).optJSONArray("documents") ?: return null
            if (docs.length() == 0) return null
            val d = docs.getJSONObject(0)
            val road = d.optJSONObject("road_address")
            val jibun = d.optJSONObject("address")
            val addr = road?.optClean("address_name").orEmpty().ifBlank { jibun?.optClean("address_name").orEmpty() }
            val bldg = road?.optClean("building_name").orEmpty()
            return when {
                bldg.isNotBlank() && addr.isNotBlank() -> "$bldg ($addr)"
                addr.isNotBlank() -> addr
                bldg.isNotBlank() -> bldg
                else -> null
            }
        }
    }

    private fun fetchKakaoSignKeyword(apiKey: String, query: String, lat: Double, lon: Double, radiusMeters: Int): List<NearbyPoi> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val url = "https://dapi.kakao.com/v2/local/search/keyword.json?query=$enc&x=$lon&y=$lat&radius=$radiusMeters&sort=distance&size=8"
        val req = Request.Builder().url(url).header("Authorization", "KakaoAK $apiKey").build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            return parseKakaoDocs(resp.body?.string().orEmpty(), lat, lon, "kakao-keyword")
        }
    }

    private fun fetchKakaoCategory(apiKey: String, code: String, lat: Double, lon: Double, radiusMeters: Int): List<NearbyPoi> {
        val url = "https://dapi.kakao.com/v2/local/search/category.json?category_group_code=$code&x=$lon&y=$lat&radius=$radiusMeters&sort=distance&size=5"
        val req = Request.Builder().url(url).header("Authorization", "KakaoAK $apiKey").build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            return parseKakaoDocs(resp.body?.string().orEmpty(), lat, lon, "kakao-category")
        }
    }

    private fun parseKakaoDocs(raw: String, lat: Double, lon: Double, source: String): List<NearbyPoi> {
        val docs = JSONObject(raw).optJSONArray("documents") ?: return emptyList()
        val out = ArrayList<NearbyPoi>(docs.length())
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            val name = d.optClean("place_name")
            if (name.isEmpty()) continue
            val y = d.optClean("y").toDoubleOrNull() ?: continue
            val x = d.optClean("x").toDoubleOrNull() ?: continue
            val distRaw = d.optClean("distance").toDoubleOrNull()
            val dist = if (distRaw != null && distRaw.isFinite() && distRaw >= 0.0) distRaw else distanceMeters(lat, lon, y, x)
            val cat = d.optClean("category_group_name").ifBlank { d.optClean("category_name").substringAfterLast('>').trim() }
            val addr = d.optClean("road_address_name").ifBlank { d.optClean("address_name") }
            out += NearbyPoi(name, cat, dist, addr, source)
        }
        return out
    }

    private fun fetchGoogleNearby(apiKey: String, lat: Double, lon: Double, radiusMeters: Int): List<NearbyPoi> {
        val body = JSONObject()
            .put("maxResultCount", 15)
            .put("rankPreference", "DISTANCE")
            .put("languageCode", "ko")
            .put(
                "locationRestriction",
                JSONObject().put(
                    "circle",
                    JSONObject()
                        .put("center", JSONObject().put("latitude", lat).put("longitude", lon))
                        .put("radius", radiusMeters.toDouble()),
                ),
            )
        val req = Request.Builder()
            .url("https://places.googleapis.com/v1/places:searchNearby")
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", "places.displayName,places.primaryTypeDisplayName,places.formattedAddress,places.location")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            return parseGooglePlaces(resp.body?.string().orEmpty(), lat, lon, Int.MAX_VALUE, "google-places")
        }
    }

    private fun fetchGoogleTextNearby(apiKey: String, query: String, lat: Double, lon: Double, radiusMeters: Int): List<NearbyPoi> {
        val body = JSONObject()
            .put("textQuery", query)
            .put("languageCode", "ko")
            .put("maxResultCount", 6)
            .put(
                "locationBias",
                JSONObject().put(
                    "circle",
                    JSONObject()
                        .put("center", JSONObject().put("latitude", lat).put("longitude", lon))
                        .put("radius", radiusMeters.toDouble()),
                ),
            )
        val req = Request.Builder()
            .url("https://places.googleapis.com/v1/places:searchText")
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", "places.displayName,places.primaryTypeDisplayName,places.formattedAddress,places.location")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            return parseGooglePlaces(resp.body?.string().orEmpty(), lat, lon, maxOf(radiusMeters * 3, 600), "google-text")
        }
    }

    private fun parseGooglePlaces(raw: String, lat: Double, lon: Double, maxDistMeters: Int, source: String): List<NearbyPoi> {
        val places = JSONObject(raw).optJSONArray("places") ?: return emptyList()
        val out = ArrayList<NearbyPoi>(places.length())
        for (i in 0 until places.length()) {
            val p = places.getJSONObject(i)
            val name = p.optJSONObject("displayName")?.optClean("text").orEmpty()
            if (name.isEmpty()) continue
            val loc = p.optJSONObject("location") ?: continue
            val pLat = loc.optDouble("latitude", Double.NaN)
            val pLon = loc.optDouble("longitude", Double.NaN)
            if (!pLat.isFinite() || !pLon.isFinite()) continue
            val dist = distanceMeters(lat, lon, pLat, pLon)
            if (dist > maxDistMeters) continue
            val cat = p.optJSONObject("primaryTypeDisplayName")?.optClean("text").orEmpty()
            val addr = p.optClean("formattedAddress")
            out += NearbyPoi(name, cat, dist, addr, source)
        }
        return out
    }

    private fun fetchNominatimReverse(lat: Double, lon: Double): String? {
        val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=$lat&lon=$lon&zoom=18&addressdetails=1&accept-language=ko,en"
        val req = Request.Builder().url(url).header("User-Agent", "VisorSmartGlasses/1.0 (poi-identify)").build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val obj = JSONObject(resp.body?.string().orEmpty())
            val name = obj.optClean("name")
            val disp = obj.optClean("display_name")
            val addrObj = obj.optJSONObject("address")
            val shortAddr = if (addrObj != null) {
                listOf("city", "borough", "suburb", "quarter", "road", "house_number")
                    .mapNotNull { k -> addrObj.optClean(k).takeIf { it.isNotEmpty() } }
                    .joinToString(" ")
            } else ""
            val addr = shortAddr.ifBlank { disp }
            return when {
                name.isNotBlank() && addr.isNotBlank() && !addr.contains(name) -> "$name ($addr)"
                addr.isNotBlank() -> addr
                name.isNotBlank() -> name
                else -> null
            }
        }
    }

    private fun fetchNominatimSignNearby(signText: String, lat: Double, lon: Double, radiusMeters: Int): List<NearbyPoi> {
        val vb = String.format(Locale.US, "%.6f,%.6f,%.6f,%.6f", lon - 0.006, lat + 0.005, lon + 0.006, lat - 0.005)
        val enc = URLEncoder.encode(signText, "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=6&accept-language=ko,en&bounded=1&viewbox=$vb&q=$enc"
        val req = Request.Builder().url(url).header("User-Agent", "VisorSmartGlasses/1.0 (poi-identify)").build()
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JSONArray(resp.body?.string().orEmpty())
            val out = ArrayList<NearbyPoi>(arr.length())
            val maxDist = maxOf(radiusMeters * 4, 600).toDouble()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optClean("name").ifBlank { o.optClean("display_name").substringBefore(',').trim() }
                if (name.isEmpty()) continue
                val pLat = o.optClean("lat").toDoubleOrNull() ?: continue
                val pLon = o.optClean("lon").toDoubleOrNull() ?: continue
                val dist = distanceMeters(lat, lon, pLat, pLon)
                if (dist > maxDist) continue
                val cat = o.optClean("type").ifBlank { o.optClean("category") }
                val addr = o.optClean("display_name").take(50)
                out += NearbyPoi(name, cat, dist, addr, "nominatim-search")
            }
            return out
        }
    }

    private fun fetchOverpassNearby(lat: Double, lon: Double, radiusMeters: Int): List<NearbyPoi> {
        val q = "[out:json][timeout:4];(node(around:$radiusMeters,$lat,$lon)[\"name\"];way(around:$radiusMeters,$lat,$lon)[\"name\"];);out center 30;"
        val body = ("data=" + URLEncoder.encode(q, "UTF-8"))
            .toRequestBody("application/x-www-form-urlencoded".toMediaType())
        val req = Request.Builder()
            .url("https://overpass-api.de/api/interpreter")
            .header("User-Agent", "VisorSmartGlasses/1.0 (poi-identify)")
            .post(body)
            .build()
        val noisyPlaces = setOf("city", "borough", "suburb", "quarter", "neighbourhood", "state", "province", "country", "county", "district")
        val catKeys = listOf("amenity", "shop", "tourism", "office", "historic", "healthcare", "leisure", "public_transport", "railway", "craft", "building")
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val els = JSONObject(resp.body?.string().orEmpty()).optJSONArray("elements") ?: return emptyList()
            val out = ArrayList<NearbyPoi>(els.length())
            for (i in 0 until els.length()) {
                val el = els.getJSONObject(i)
                val tags = el.optJSONObject("tags") ?: continue
                val name = tags.optClean("name:ko").ifBlank { tags.optClean("name") }
                if (name.isEmpty()) continue
                val placeTag = tags.optClean("place")
                if (tags.has("boundary") || placeTag in noisyPlaces) continue
                if (tags.has("highway") && !tags.has("public_transport") && !tags.has("amenity") && !tags.has("shop")) continue
                val cat = catKeys.firstNotNullOfOrNull { k ->
                    val v = tags.optClean(k)
                    if (v.isEmpty()) null else if (k == "building" && v == "yes") "building" else v
                }.orEmpty()
                if (cat.isEmpty() && (tags.has("waterway") || tags.has("landuse") || tags.has("natural"))) continue
                val center = el.optJSONObject("center")
                val elLat = el.optDouble("lat", Double.NaN).takeIf { it.isFinite() }
                    ?: center?.optDouble("lat", Double.NaN)?.takeIf { it.isFinite() }
                    ?: continue
                val elLon = el.optDouble("lon", Double.NaN).takeIf { it.isFinite() }
                    ?: center?.optDouble("lon", Double.NaN)?.takeIf { it.isFinite() }
                    ?: continue
                val dist = distanceMeters(lat, lon, elLat, elLon)
                out += NearbyPoi(name, cat, dist, "", "overpass")
            }
            return out
        }
    }

    private fun fetchPhotonReverse(lat: Double, lon: Double): List<NearbyPoi> {
        val url = "https://photon.komoot.io/reverse?lat=$lat&lon=$lon&limit=8"
        val req = Request.Builder().url(url).header("User-Agent", "VisorSmartGlasses/1.0 (poi-identify)").build()
        val noisyVals = setOf("city", "borough", "suburb", "quarter", "neighbourhood", "state", "province", "postcode")
        poiHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val feats = JSONObject(resp.body?.string().orEmpty()).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<NearbyPoi>(feats.length())
            for (i in 0 until feats.length()) {
                val f = feats.getJSONObject(i)
                val props = f.optJSONObject("properties") ?: continue
                val name = props.optClean("name")
                if (name.isEmpty() || name.all { it.isDigit() }) continue
                val osmKey = props.optClean("osm_key")
                val osmVal = props.optClean("osm_value")
                if (osmKey == "boundary" || osmKey == "highway" || osmVal in noisyVals) continue
                val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue
                val pLon = coords.optDouble(0, Double.NaN)
                val pLat = coords.optDouble(1, Double.NaN)
                if (!pLat.isFinite() || !pLon.isFinite()) continue
                val cat = osmVal.ifBlank { osmKey }
                out += NearbyPoi(name, cat, distanceMeters(lat, lon, pLat, pLon), "", "photon-reverse")
            }
            return out
        }
    }

    fun normalizeMode(mode: String): String {
        val m = mode.trim().lowercase()
        return if (m in setOf("walk", "foot", "walking", "pedestrian", "도보", "걷기", "걸어서", "보행")) "foot" else "car"
    }

    fun modeLabelKo(mode: String): String = if (normalizeMode(mode) == "foot") "도보" else "자동차"

    fun isStopNavigationCommand(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return Regex(
            """^(?:.*?\s)?(?:네비|내비|내비게이션|네비게이션|길\s*안내|길안내|경로\s*안내)(?:\s*(?:을|를))?\s*(?:꺼|끄|종료|중지|그만|취소|끝|멈춰)(?:줘|주세요|해줘|해주세요|해|요|자|기)?[.!?,~。？！\s]*$|^(?:stop|end|cancel|exit)\s+(?:nav|navigation|guidance|directions)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        ).matches(t)
    }

    fun distanceMeters(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(bLat - aLat)
        val dLon = Math.toRadians(bLon - aLon)
        val s1 = sin(dLat / 2.0)
        val s2 = sin(dLon / 2.0)
        val aa = s1 * s1 + cos(Math.toRadians(aLat)) * cos(Math.toRadians(bLat)) * s2 * s2
        return 2.0 * r * atan2(sqrt(aa), sqrt((1.0 - aa).coerceAtLeast(0.0)))
    }

    fun formatDurationKo(seconds: Int): String {
        val mins = ((seconds + 30) / 60).coerceAtLeast(1)
        val h = mins / 60
        val m = mins % 60
        return when {
            h > 0 && m > 0 -> "${h}시간 ${m}분"
            h > 0 -> "${h}시간"
            else -> "${m}분"
        }
    }

    fun formatDistanceKo(meters: Double): String = when {
        meters >= 10_000.0 -> "${(meters / 1_000.0).toInt()}킬로미터"
        meters >= 1_000.0 -> String.format(Locale.US, "%.1f킬로미터", meters / 1_000.0)
        meters >= 100.0 -> "${((meters + 25.0) / 50.0).toInt() * 50}미터"
        else -> "${((meters + 5.0) / 10.0).toInt().coerceAtLeast(1) * 10}미터"
    }

    private fun isCurrentAlias(raw: String): Boolean {
        val t = raw.trim().lowercase()
        return t.isEmpty() ||
            t in setOf(
                "here", "current", "current location", "my location", "gps",
                "현재 위치", "현재위치", "현위치", "현 위치", "내 위치", "내위치", "여기", "지금 여기", "출발지",
            )
    }

    suspend fun resolveOrigin(
        context: Context,
        rawOrigin: String,
        fetchFix: suspend () -> Result<GeoPoint>,
    ): Result<GeoPoint> {
        val cfg = cfgProvider()
        if (isCurrentAlias(rawOrigin)) {
            val res = fetchFix()
            res.getOrNull()?.let { recordFix(it.lat, it.lon, it.label, it.timeMs) }
            return res
        }
        val bias = fetchFix().getOrNull()?.also { recordFix(it.lat, it.lon, it.label, it.timeMs) } ?: cachedFix()
        val found = geocodePlace(context, rawOrigin, cfg, bias)
            ?: return Result.failure(IllegalStateException("출발지 \"$rawOrigin\" 위치를 찾지 못했습니다."))
        return Result.success(found)
    }

    suspend fun geocodePlace(
        context: Context,
        query: String,
        cfg: AssistantConfig = cfgProvider(),
        bias: GeoPoint? = cachedFix(),
    ): GeoPoint? = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext null
        val latLonMatch = Regex("""^\s*(-?\d+\.\d+)\s*,\s*(-?\d+\.\d+)\s*$""").find(q)
        if (latLonMatch != null) {
            val lat = latLonMatch.groupValues[1].toDoubleOrNull()
            val lon = latLonMatch.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) return@withContext GeoPoint(lat, lon, q)
        }

        val inKoreaBias = bias == null || isKorea(bias.lat, bias.lon)
        val hasHangul = q.any { it in '가'..'힣' }

        // 1) Kakao Local Keyword Search (best for Korean POIs/stores/stations when key is set)
        if (cfg.kakaoRestApiKey.isNotBlank() && (inKoreaBias || hasHangul)) {
            runCatching { searchKakaoPlace(cfg.kakaoRestApiKey.trim(), q, bias) }.getOrNull()?.let { return@withContext it }
        }

        // 2) Google Places Text Search (New) (best for overseas POIs, or KR fallback when Kakao key is unset)
        if (cfg.googleMapsApiKey.isNotBlank() && (!inKoreaBias || cfg.kakaoRestApiKey.isBlank())) {
            runCatching { searchGooglePlace(cfg.googleMapsApiKey.trim(), q, bias) }.getOrNull()?.let { return@withContext it }
        }

        // 3) Android platform Geocoder (worldwide, supports Korean names for overseas landmarks)
        runCatching {
            @Suppress("DEPRECATION")
            val geocoder = Geocoder(context, Locale.KOREA)
            val list = if (bias != null) {
                geocoder.getFromLocationName(
                    q, 3,
                    (bias.lat - 0.45).coerceAtLeast(-89.9),
                    (bias.lon - 0.45).coerceAtLeast(-179.9),
                    (bias.lat + 0.45).coerceAtMost(89.9),
                    (bias.lon + 0.45).coerceAtMost(179.9),
                ).orEmpty().ifEmpty { geocoder.getFromLocationName(q, 3).orEmpty() }
            } else {
                geocoder.getFromLocationName(q, 3).orEmpty()
            }
            list.firstOrNull()?.let { addr ->
                val label = addr.featureName?.takeUnless { it.all { ch -> ch.isDigit() || ch == '-' } }
                    ?: addr.subLocality ?: addr.locality ?: q
                GeoPoint(addr.latitude, addr.longitude, label)
            }
        }.getOrNull()?.let { return@withContext it }

        // 4) OpenStreetMap Nominatim fallback (biased near current GPS, then global)
        val encoded = URLEncoder.encode(q, "UTF-8")
        val urls = buildList {
            if (bias != null) {
                val vb = "${bias.lon - 0.5},${bias.lat + 0.5},${bias.lon + 0.5},${bias.lat - 0.5}"
                add("https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=ko,en&bounded=1&viewbox=$vb&q=$encoded")
            }
            add("https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=ko,en&q=$encoded")
        }
        for (url in urls) {
            val pt = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "VisorSmartGlasses/1.0 (navigation)")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    if (arr.length() == 0) return@use null
                    val obj = arr.getJSONObject(0)
                    val lat = obj.optDouble("lat", Double.NaN)
                    val lon = obj.optDouble("lon", Double.NaN)
                    if (!lat.isFinite() || !lon.isFinite()) return@use null
                    GeoPoint(lat, lon, obj.optString("name").ifBlank { obj.optString("display_name").substringBefore(",") }.ifBlank { q })
                }
            }.getOrNull()
            if (pt != null) return@withContext pt
        }
        null
    }

    private fun searchKakaoPlace(apiKey: String, query: String, bias: GeoPoint?): GeoPoint? {
        val enc = URLEncoder.encode(query, "UTF-8")
        val urls = buildList {
            if (bias != null && isKorea(bias.lat, bias.lon)) {
                add("https://dapi.kakao.com/v2/local/search/keyword.json?query=$enc&x=${bias.lon}&y=${bias.lat}&radius=20000&sort=accuracy&size=3")
            }
            add("https://dapi.kakao.com/v2/local/search/keyword.json?query=$enc&size=3")
        }
        for (url in urls) {
            val req = Request.Builder().url(url).header("Authorization", "KakaoAK $apiKey").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val docs = JSONObject(resp.body?.string().orEmpty()).optJSONArray("documents") ?: return@use
                if (docs.length() == 0) return@use
                val d = docs.getJSONObject(0)
                val lat = d.optString("y").toDoubleOrNull() ?: return@use
                val lon = d.optString("x").toDoubleOrNull() ?: return@use
                return GeoPoint(lat, lon, d.optString("place_name").ifBlank { query })
            }
        }
        return null
    }

    private fun searchGooglePlace(apiKey: String, query: String, bias: GeoPoint?): GeoPoint? {
        val body = JSONObject()
            .put("textQuery", query)
            .put("languageCode", "ko")
            .put("maxResultCount", 1)
        if (bias != null) {
            body.put(
                "locationBias",
                JSONObject().put(
                    "circle",
                    JSONObject()
                        .put("center", JSONObject().put("latitude", bias.lat).put("longitude", bias.lon))
                        .put("radius", 35_000.0),
                ),
            )
        }
        val req = Request.Builder()
            .url("https://places.googleapis.com/v1/places:searchText")
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", "places.displayName,places.location")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val places = JSONObject(resp.body?.string().orEmpty()).optJSONArray("places") ?: return null
            if (places.length() == 0) return null
            val p = places.getJSONObject(0)
            val loc = p.optJSONObject("location") ?: return null
            val lat = loc.optDouble("latitude", Double.NaN)
            val lon = loc.optDouble("longitude", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) return null
            val name = p.optJSONObject("displayName")?.optString("text").orEmpty().ifBlank { query }
            return GeoPoint(lat, lon, name)
        }
    }

    suspend fun computeRoute(
        origin: GeoPoint,
        destination: GeoPoint,
        mode: String = "car",
        cfg: AssistantConfig = cfgProvider(),
    ): RoutePlan = withContext(Dispatchers.IO) {
        val normMode = normalizeMode(mode)
        val korea = isKorea(origin.lat, origin.lon) && isKorea(destination.lat, destination.lon)

        if (korea && normMode == "car" && cfg.kakaoRestApiKey.isNotBlank()) {
            runCatching { fetchKakaoCarRoute(cfg.kakaoRestApiKey.trim(), origin, destination) }.getOrNull()
                ?.let { return@withContext it }
        }
        if (!korea && cfg.googleMapsApiKey.isNotBlank()) {
            runCatching { fetchGoogleRoute(cfg.googleMapsApiKey.trim(), origin, destination, normMode) }.getOrNull()
                ?.let { return@withContext it }
        }
        fetchOsrmRoute(origin, destination, normMode)
    }

    private fun fetchKakaoCarRoute(apiKey: String, origin: GeoPoint, dest: GeoPoint): RoutePlan? {
        val url = "https://apis-navi.kakaomobility.com/v1/directions" +
            "?origin=${origin.lon},${origin.lat}&destination=${dest.lon},${dest.lat}&priority=RECOMMEND"
        val req = Request.Builder().url(url).header("Authorization", "KakaoAK $apiKey").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val routes = JSONObject(resp.body?.string().orEmpty()).optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val route = routes.getJSONObject(0)
            if (route.optInt("result_code", 0) != 0) return null
            val summary = route.optJSONObject("summary") ?: return null
            val dist = summary.optDouble("distance", 0.0)
            val dur = summary.optInt("duration", 0)
            val steps = ArrayList<NavStep>()
            val poly = ArrayList<GeoPoint>()
            var jamMeters = 0.0
            var delayMeters = 0.0
            var slowMeters = 0.0
            var clearMeters = 0.0
            var hasIncident = false
            val congestedByRoad = LinkedHashMap<String, Double>()
            val slowByRoad = LinkedHashMap<String, Double>()
            val sections = route.optJSONArray("sections") ?: JSONArray()
            for (s in 0 until sections.length()) {
                val sec = sections.getJSONObject(s)
                val roads = sec.optJSONArray("roads") ?: JSONArray()
                for (r in 0 until roads.length()) {
                    val roadObj = roads.getJSONObject(r)
                    val rDist = roadObj.optDouble("distance", 0.0).coerceAtLeast(0.0)
                    val rName = roadObj.optString("name").trim()
                    when (roadObj.optInt("traffic_state", 0)) {
                        1 -> {
                            jamMeters += rDist
                            if (rName.isNotEmpty()) congestedByRoad[rName] = (congestedByRoad[rName] ?: 0.0) + rDist
                        }
                        2 -> {
                            delayMeters += rDist
                            if (rName.isNotEmpty()) congestedByRoad[rName] = (congestedByRoad[rName] ?: 0.0) + rDist
                        }
                        3 -> {
                            slowMeters += rDist
                            if (rName.isNotEmpty()) slowByRoad[rName] = (slowByRoad[rName] ?: 0.0) + rDist
                        }
                        4 -> clearMeters += rDist
                        6 -> {
                            jamMeters += rDist
                            hasIncident = true
                            if (rName.isNotEmpty()) congestedByRoad[rName] = (congestedByRoad[rName] ?: 0.0) + rDist
                        }
                    }
                    val vtx = roadObj.optJSONArray("vertexes") ?: continue
                    var k = 0
                    while (k + 1 < vtx.length()) {
                        poly += GeoPoint(vtx.getDouble(k + 1), vtx.getDouble(k))
                        k += 2
                    }
                }
                val guides = sec.optJSONArray("guides") ?: JSONArray()
                for (g in 0 until guides.length()) {
                    val gd = guides.getJSONObject(g)
                    val gLat = gd.optDouble("y", Double.NaN)
                    val gLon = gd.optDouble("x", Double.NaN)
                    val guidance = gd.optString("guidance").trim()
                    val name = gd.optString("name").trim()
                    val gType = gd.optInt("type", -1)
                    if (gType == 100) continue
                    val spoken = when {
                        guidance.isNotEmpty() -> guidance
                        name.isNotEmpty() -> name
                        else -> ""
                    }
                    if (gLat.isFinite() && gLon.isFinite() && spoken.isNotEmpty()) {
                        steps += NavStep(
                            lat = gLat,
                            lon = gLon,
                            distanceMeters = gd.optDouble("distance", 0.0),
                            instructionKo = sanitizeForKoreanTts(spoken),
                        )
                    }
                }
            }
            val trafficSummary = summarizeKakaoTraffic(
                jamMeters = jamMeters,
                delayMeters = delayMeters,
                slowMeters = slowMeters,
                clearMeters = clearMeters,
                hasIncident = hasIncident,
                congestedByRoad = congestedByRoad,
                slowByRoad = slowByRoad,
            )
            return RoutePlan("kakao-navi", "car", origin, dest, dist, dur, true, steps, poly, trafficSummary)
        }
    }

    private fun summarizeKakaoTraffic(
        jamMeters: Double,
        delayMeters: Double,
        slowMeters: Double,
        clearMeters: Double,
        hasIncident: Boolean,
        congestedByRoad: Map<String, Double>,
        slowByRoad: Map<String, Double>,
    ): String {
        val knownMeters = jamMeters + delayMeters + slowMeters + clearMeters
        if (knownMeters < 100.0 && !hasIncident) return ""
        val heavyMeters = jamMeters + delayMeters
        if (heavyMeters >= 300.0 || hasIncident) {
            val topRoads = congestedByRoad.entries
                .filter { it.value >= 150.0 }
                .sortedByDescending { it.value }
                .take(2)
                .map { sanitizeForKoreanTts(it.key) }
            val roadPart = if (topRoads.isNotEmpty()) "${topRoads.joinToString(", ")} 등 " else ""
            val incPart = if (hasIncident) "사고·통제 구간 포함 " else ""
            val corePart = when {
                jamMeters >= 200.0 && delayMeters >= 200.0 ->
                    "정체 약 ${formatDistanceKo(jamMeters)}, 지체 약 ${formatDistanceKo(delayMeters)}"
                jamMeters >= 200.0 -> "정체 약 ${formatDistanceKo(jamMeters)}"
                else -> "지체 약 ${formatDistanceKo(heavyMeters)}"
            }
            val slowPart = if (slowMeters >= 500.0) ", 서행 약 ${formatDistanceKo(slowMeters)}" else ""
            return "$incPart$roadPart$corePart$slowPart"
        }
        if (slowMeters >= 500.0) {
            val topSlow = slowByRoad.entries
                .filter { it.value >= 200.0 }
                .sortedByDescending { it.value }
                .take(2)
                .map { sanitizeForKoreanTts(it.key) }
            val roadPart = if (topSlow.isNotEmpty()) "${topSlow.joinToString(", ")} 등 " else ""
            return "정체 구간은 없으며 ${roadPart}서행 약 ${formatDistanceKo(slowMeters)}"
        }
        return "전 구간 소통 원활(정체·지체 없음)"
    }

    private fun fetchGoogleRoute(apiKey: String, origin: GeoPoint, dest: GeoPoint, mode: String): RoutePlan? {
        val travelMode = if (mode == "foot") "WALK" else "DRIVE"
        val bodyObj = JSONObject()
            .put("origin", JSONObject().put("location", JSONObject().put("latLng", JSONObject().put("latitude", origin.lat).put("longitude", origin.lon))))
            .put("destination", JSONObject().put("location", JSONObject().put("latLng", JSONObject().put("latitude", dest.lat).put("longitude", dest.lon))))
            .put("travelMode", travelMode)
            .put("languageCode", "ko-KR")
            .apply {
                if (travelMode == "DRIVE") put("routingPreference", "TRAFFIC_AWARE")
            }
        val req = Request.Builder()
            .url("https://routes.googleapis.com/directions/v2:computeRoutes")
            .header("X-Goog-Api-Key", apiKey)
            .header(
                "X-Goog-FieldMask",
                "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline,routes.legs.steps.distanceMeters,routes.legs.steps.navigationInstruction,routes.legs.steps.startLocation",
            )
            .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val routes = JSONObject(resp.body?.string().orEmpty()).optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val route = routes.getJSONObject(0)
            val dist = route.optDouble("distanceMeters", 0.0)
            val dur = route.optString("duration", "0s").removeSuffix("s").toDoubleOrNull()?.toInt() ?: 0
            val encoded = route.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty()
            val poly = if (encoded.isNotEmpty()) decodePolyline(encoded) else emptyList()
            val steps = ArrayList<NavStep>()
            val legs = route.optJSONArray("legs") ?: JSONArray()
            for (l in 0 until legs.length()) {
                val legSteps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                for (st in 0 until legSteps.length()) {
                    val stepObj = legSteps.getJSONObject(st)
                    val latLng = stepObj.optJSONObject("startLocation")?.optJSONObject("latLng") ?: continue
                    val rawInstr = stepObj.optJSONObject("navigationInstruction")?.optString("instructions")?.trim().orEmpty()
                    val instr = sanitizeForKoreanTts(rawInstr)
                    if (instr.isNotEmpty()) {
                        steps += NavStep(
                            lat = latLng.optDouble("latitude"),
                            lon = latLng.optDouble("longitude"),
                            distanceMeters = stepObj.optDouble("distanceMeters", 0.0),
                            instructionKo = instr,
                        )
                    }
                }
            }
            return RoutePlan("google-routes", mode, origin, dest, dist, dur, travelMode == "DRIVE", steps, poly)
        }
    }

    private fun fetchOsrmRoute(origin: GeoPoint, dest: GeoPoint, mode: String): RoutePlan {
        val coordsPart = "${origin.lon},${origin.lat};${dest.lon},${dest.lat}?overview=full&geometries=geojson&steps=true"
        val candidates = if (mode == "foot") {
            // router.project-osrm.org/route/v1/foot returns driving routes instead of pedestrian paths.
            listOf(
                "osm-foot" to "https://routing.openstreetmap.de/routed-foot/route/v1/foot/$coordsPart",
            )
        } else {
            listOf(
                "osm-car" to "https://routing.openstreetmap.de/routed-car/route/v1/driving/$coordsPart",
                "osrm-car" to "https://router.project-osrm.org/route/v1/driving/$coordsPart",
            )
        }
        var lastErr = "OSRM unavailable"
        for ((tag, url) in candidates) {
            val plan = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "VisorSmartGlasses/1.0 (navigation)")
                    .build()
                http.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("$tag HTTP ${resp.code}")
                    val routes = JSONObject(body).optJSONArray("routes") ?: error("$tag no routes")
                    if (routes.length() == 0) error("$tag empty routes")
                    val route = routes.getJSONObject(0)
                    val dist = route.optDouble("distance", 0.0)
                    val dur = route.optDouble("duration", 0.0).toInt()
                    val poly = ArrayList<GeoPoint>()
                    val coords = route.optJSONObject("geometry")?.optJSONArray("coordinates") ?: JSONArray()
                    for (i in 0 until coords.length()) {
                        val c = coords.getJSONArray(i)
                        if (c.length() >= 2) poly += GeoPoint(c.getDouble(1), c.getDouble(0))
                    }
                    val steps = ArrayList<NavStep>()
                    val legs = route.optJSONArray("legs") ?: JSONArray()
                    for (l in 0 until legs.length()) {
                        val legSteps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                        for (i in 0 until legSteps.length()) {
                            val st = legSteps.getJSONObject(i)
                            val manObj = st.optJSONObject("maneuver") ?: continue
                            val loc = manObj.optJSONArray("location") ?: continue
                            val mType = manObj.optString("type").orEmpty()
                            val mod = manObj.optString("modifier").orEmpty()
                            val exit = manObj.optInt("exit", 0)
                            val road = st.optString("name").trim()
                            if (mType.equals("depart", true) && i == 0 && legSteps.length() > 1) continue
                            val text = maneuverToKo(mType, mod, road, exit)
                            if (loc.length() >= 2 && text.isNotEmpty()) {
                                steps += NavStep(
                                    lat = loc.getDouble(1),
                                    lon = loc.getDouble(0),
                                    distanceMeters = st.optDouble("distance", 0.0),
                                    instructionKo = text,
                                )
                            }
                        }
                    }
                    RoutePlan(tag, mode, origin, dest, dist, dur, false, steps, poly)
                }
            }.getOrElse { e ->
                lastErr = e.message ?: e.javaClass.simpleName
                null
            }
            if (plan != null) return plan
        }
        if (mode == "foot") {
            runCatching { fetchValhallaPedestrianRoute(origin, dest) }
                .onSuccess { return it }
                .onFailure { e -> lastErr = e.message ?: e.javaClass.simpleName }
        }
        error(lastErr)
    }

    private fun fetchValhallaPedestrianRoute(origin: GeoPoint, dest: GeoPoint): RoutePlan {
        val payload = JSONObject()
            .put(
                "locations",
                JSONArray()
                    .put(JSONObject().put("lat", origin.lat).put("lon", origin.lon))
                    .put(JSONObject().put("lat", dest.lat).put("lon", dest.lon)),
            )
            .put("costing", "pedestrian")
            .put("directions_options", JSONObject().put("units", "km"))
        val req = Request.Builder()
            .url("https://valhalla1.openstreetmap.de/route")
            .header("User-Agent", "VisorSmartGlasses/1.0 (navigation)")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("valhalla-foot HTTP ${resp.code}")
            val trip = JSONObject(body).optJSONObject("trip") ?: error("valhalla-foot no trip")
            val unitMeters = if (trip.optString("units").equals("miles", ignoreCase = true)) 1609.344 else 1000.0
            val summary = trip.optJSONObject("summary") ?: error("valhalla-foot no summary")
            val dist = (summary.optDouble("length", 0.0).takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0) * unitMeters
            val dur = (summary.optDouble("time", 0.0).takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0).toInt()
            val legs = trip.optJSONArray("legs") ?: error("valhalla-foot no legs")
            if (legs.length() == 0) error("valhalla-foot empty legs")
            val poly = ArrayList<GeoPoint>()
            val steps = ArrayList<NavStep>()
            for (l in 0 until legs.length()) {
                val leg = legs.getJSONObject(l)
                val shape = leg.optString("shape")
                val legPoly = if (shape.isNotEmpty()) decodePolyline(shape, precision = 1e6) else emptyList()
                poly.addAll(legPoly)
                val maneuvers = leg.optJSONArray("maneuvers") ?: continue
                for (i in 0 until maneuvers.length()) {
                    val m = maneuvers.getJSONObject(i)
                    val mType = m.optInt("type", 0)
                    if (mType in 1..3 && i == 0 && maneuvers.length() > 1) continue
                    val beginIdx = m.optInt("begin_shape_index", -1)
                    if (beginIdx !in legPoly.indices) continue
                    val pt = legPoly[beginIdx]
                    val road = m.optJSONArray("street_names")?.optString(0)?.trim().orEmpty()
                    val stepDist = (m.optDouble("length", 0.0).takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0) * unitMeters
                    val text = valhallaManeuverToKo(mType, road, m.optString("instruction").trim())
                    if (text.isNotEmpty()) {
                        steps += NavStep(
                            lat = pt.lat,
                            lon = pt.lon,
                            distanceMeters = stepDist,
                            instructionKo = text,
                        )
                    }
                }
            }
            if (poly.isEmpty()) error("valhalla-foot empty shape")
            return RoutePlan("valhalla-foot", "foot", origin, dest, dist, dur, false, steps, poly)
        }
    }

    private fun valhallaManeuverToKo(type: Int, road: String, fallback: String): String {
        val dir = when (type) {
            1, 2, 3 -> "출발"
            4, 5, 6 -> "목적지 도착"
            7, 8, 22 -> "직진"
            9 -> "우측 방향"
            10 -> "우회전"
            11 -> "급우회전"
            12, 13 -> "유턴"
            14 -> "급좌회전"
            15 -> "좌회전"
            16 -> "좌측 방향"
            18, 20 -> "우측 진입"
            19, 21 -> "좌측 진입"
            23 -> "우측 유지"
            24 -> "좌측 유지"
            25 -> "합류"
            26, 27 -> "회전교차로"
            else -> ""
        }
        val raw = when {
            dir.isEmpty() -> fallback
            type in 4..6 || road.isBlank() -> dir
            else -> "$road 방면 $dir"
        }
        return sanitizeForKoreanTts(raw)
    }

    private fun decodePolyline(encoded: String, precision: Double = 1e5): List<GeoPoint> {
        val poly = ArrayList<GeoPoint>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            var b: Int
            var shift = 0
            var result = 0
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            lat += if (result and 1 != 0) (result shr 1).inv() else (result shr 1)
            shift = 0
            result = 0
            while (index < encoded.length) {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
                if (b < 0x20) break
            }
            lng += if (result and 1 != 0) (result shr 1).inv() else (result shr 1)
            poly += GeoPoint(lat / precision, lng / precision)
        }
        return poly
    }

    private fun sanitizeForKoreanTts(raw: String): String {
        val cleaned = raw.replace('\n', ' ').replace(Regex("""\s+"""), " ").trim()
        if (cleaned.isEmpty()) return ""
        val stripped = cleaned.replace(Regex("""[^\uAC00-\uD7A3a-zA-Z0-9\s.,~/-]"""), "").replace(Regex("""\s+"""), " ").trim()
        return stripped.ifBlank { "안내 방향 이동" }.take(60)
    }

    private fun maneuverToKo(type: String, modifier: String, road: String, exit: Int = 0): String {
        val dir = when (modifier.lowercase()) {
            "left" -> "좌회전"
            "sharp left" -> "급좌회전"
            "slight left" -> "좌측 방향"
            "right" -> "우회전"
            "sharp right" -> "급우회전"
            "slight right" -> "우측 방향"
            "uturn" -> "유턴"
            "straight" -> "직진"
            else -> ""
        }
        val base = when (type.lowercase()) {
            "arrive" -> "목적지 도착"
            "depart" -> "출발"
            "roundabout", "rotary" -> if (exit > 0) "로터리에서 ${exit}번째 출구" else "로터리 진입"
            "merge" -> if (dir.isNotEmpty()) "$dir 합류" else "합류"
            "fork" -> if (dir.isNotEmpty()) "$dir 분기" else "갈림길"
            "off ramp" -> if (dir.isNotEmpty()) "$dir 출구 진출" else "출구 진출"
            "on ramp" -> if (dir.isNotEmpty()) "$dir 진입로" else "진입로"
            else -> dir.ifEmpty { "직진" }
        }
        val koreanRoad = road.takeIf { it.isNotBlank() && it.any { ch -> ch in '가'..'힣' } }?.take(20)
        return if (koreanRoad != null && !type.equals("arrive", true)) "$koreanRoad 방향 $base" else base
    }

    suspend fun getRouteSummary(
        context: Context,
        originQuery: String,
        destinationQuery: String,
        mode: String,
        fetchFix: suspend () -> Result<GeoPoint>,
    ): Pair<String, Boolean> {
        if (destinationQuery.isBlank()) return "목적지를 말씀해 주세요." to true
        val originRes = resolveOrigin(context, originQuery, fetchFix)
        val origin = originRes.getOrElse { return (it.message ?: "현재 위치를 확인할 수 없습니다.") to true }
        val cfg = cfgProvider()
        val dest = geocodePlace(context, destinationQuery, cfg, bias = origin)
            ?: return "\"$destinationQuery\" 위치를 찾지 못했습니다." to true
        val plan = runCatching { computeRoute(origin, dest, mode, cfg) }
            .getOrElse { return "경로 계산에 실패했습니다: ${it.message ?: it.javaClass.simpleName}" to true }
        val destName = dest.label.ifBlank { destinationQuery }
        val origName = origin.label.ifBlank { "현재 위치" }
        val trafficNote = if (plan.trafficAware) "실시간 교통 반영" else "예상 기준"
        val trafficDetail = when {
            plan.trafficSummaryKo.isNotBlank() -> " 도로 소통: ${plan.trafficSummaryKo}."
            plan.mode == "car" -> " 도로 소통: 구간별 정체 데이터 미제공(총 소요 시간만 제공)."
            else -> ""
        }
        val firstTurn = plan.steps.firstOrNull()?.instructionKo?.let { " 첫 안내는 $it 입니다." }.orEmpty()
        val text = "${origName}에서 ${destName}까지 ${modeLabelKo(plan.mode)} $trafficNote " +
            "약 ${formatDistanceKo(plan.distanceMeters)}, 소요 시간은 약 ${formatDurationKo(plan.durationSeconds)}입니다.$trafficDetail$firstTurn (${plan.provider})"
        logger("Nav route [${plan.provider}/${plan.mode}]: $origName -> $destName (${formatDistanceKo(plan.distanceMeters)}, ${formatDurationKo(plan.durationSeconds)})")
        return text to false
    }

    @SuppressLint("MissingPermission")
    suspend fun startGuidance(
        context: Context,
        destinationQuery: String,
        mode: String,
        fetchFix: suspend () -> Result<GeoPoint>,
    ): Pair<String, Boolean> {
        if (destinationQuery.isBlank()) return "목적지를 말씀해 주세요." to true
        val sender = cueSender ?: return "길안내 음성 채널이 아직 준비되지 않았습니다." to true
        val originRes = resolveOrigin(context, "", fetchFix)
        val origin = originRes.getOrElse { return (it.message ?: "현재 위치를 확인할 수 없어 길안내를 시작하지 못했습니다.") to true }
        val cfg = cfgProvider()
        val dest = geocodePlace(context, destinationQuery, cfg, bias = origin)
            ?: return "\"$destinationQuery\" 위치를 찾지 못했습니다." to true
        val initialPlan = runCatching { computeRoute(origin, dest, mode, cfg) }
            .getOrElse { return "경로 탐색에 실패했습니다: ${it.message ?: it.javaClass.simpleName}" to true }

        if (initialPlan.mode == "foot" && initialPlan.distanceMeters > 20_000) {
            val destLabel = dest.label.ifBlank { destinationQuery }
            return "${destLabel}까지 도보 약 ${formatDistanceKo(initialPlan.distanceMeters)}(${formatDurationKo(initialPlan.durationSeconds)})로 너무 멉니다. 목적지 이름이 잘못 인식됐을 수 있으니 다시 확인하거나 차량 안내로 요청해 주세요." to true
        }

        activeJob.getAndSet(null)?.cancel()

        val destLabel = dest.label.ifBlank { destinationQuery }
        val modeKo = modeLabelKo(initialPlan.mode)
        val trafficNote = if (initialPlan.trafficAware) "실시간 교통 기준" else "예상 기준"
        val firstCue = initialPlan.steps.firstOrNull()?.instructionKo ?: "목적지 방향 이동"
        activeState.set(
            NavState(
                active = true,
                destinationLabel = destLabel,
                mode = initialPlan.mode,
                provider = initialPlan.provider,
                remainingMeters = initialPlan.distanceMeters,
                remainingSeconds = initialPlan.durationSeconds,
                nextInstruction = firstCue,
                nextDistanceMeters = initialPlan.steps.firstOrNull()?.distanceMeters ?: initialPlan.distanceMeters,
                rerouteCount = 0,
            ),
        )

        val appCtx = context.applicationContext
        val startedAtMs = System.currentTimeMillis()
        val job = navScope.launch {
            val lm = appCtx.getSystemService(LocationManager::class.java)
            val hasLocPerm = appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                appCtx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    recordFix(location.latitude, location.longitude, timeMs = System.currentTimeMillis())
                }
            }
            val registered = if (lm != null && hasLocPerm) {
                var ok = false
                for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                    runCatching {
                        if (lm.isProviderEnabled(provider)) {
                            lm.requestLocationUpdates(provider, 1_500L, 2f, listener, Looper.getMainLooper())
                            ok = true
                        }
                    }
                }
                ok
            } else false

            var plan = initialPlan
            var steps = plan.steps.toMutableList()
            var stepIdx = 0
            var minDistToStep = Double.MAX_VALUE
            var offRouteStreak = 0
            var reroutes = 0
            var lastRerouteAtMs = 0L
            val isFoot = plan.mode == "foot"
            val farThreshold = if (isFoot) 85.0 else 500.0
            val midThreshold = if (isFoot) 30.0 else 170.0
            val nearThreshold = if (isFoot) 14.0 else 55.0
            val passThreshold = if (isFoot) 15.0 else 32.0
            val arrivalThreshold = if (isFoot) 22.0 else 42.0
            val offRouteThreshold = if (isFoot) 45.0 else 75.0

            try {
                logger("Nav start [${plan.provider}/${plan.mode}]: -> $destLabel (${formatDistanceKo(plan.distanceMeters)}, ${formatDurationKo(plan.durationSeconds)}, lm=$registered)")
                while (isActive) {
                    delay(2_000L)
                    var cur = cachedFix(maxAgeMs = 6_000L)
                    if (cur == null) {
                        cur = fetchFix().getOrNull()?.also { recordFix(it.lat, it.lon, it.label, it.timeMs) } ?: cachedFix()
                    }
                    if (cur == null) continue

                    val distToDest = distanceMeters(cur.lat, cur.lon, dest.lat, dest.lon)
                    val elapsed = System.currentTimeMillis() - startedAtMs
                    if (distToDest <= arrivalThreshold && (initialPlan.distanceMeters <= arrivalThreshold + 10.0 || elapsed >= 8_000L)) {
                        activeState.set(NavState(active = false))
                        logger("Nav arrived: $destLabel")
                        runCatching { sender("${destLabel}에 도착했습니다. 길안내를 종료합니다.") }
                        break
                    }

                    if (plan.polyline.size >= 4) {
                        val movedFromOrigin = distanceMeters(cur.lat, cur.lon, plan.origin.lat, plan.origin.lon)
                        val minMoveForReroute = if (isFoot) 25.0 else 45.0
                        val minPolyDist = plan.polyline.minOf { distanceMeters(cur.lat, cur.lon, it.lat, it.lon) }
                        if (elapsed >= 15_000L && movedFromOrigin >= minMoveForReroute && minPolyDist > offRouteThreshold) {
                            offRouteStreak++
                        } else {
                            offRouteStreak = 0
                        }
                        val nowMs = System.currentTimeMillis()
                        if (offRouteStreak >= 5 && nowMs - lastRerouteAtMs >= 25_000L) {
                            offRouteStreak = 0
                            lastRerouteAtMs = nowMs
                            val recomputed = runCatching { computeRoute(cur, dest, plan.mode, cfgProvider()) }.getOrNull()
                            if (recomputed != null) {
                                plan = recomputed
                                steps = plan.steps.toMutableList()
                                stepIdx = 0
                                minDistToStep = Double.MAX_VALUE
                                reroutes++
                                logger("Nav reroute #$reroutes [${plan.provider}]: ${formatDistanceKo(plan.distanceMeters)}")
                                runCatching { sender("경로를 이탈해 다시 안내합니다.") }
                            }
                        }
                    }

                    while (stepIdx < steps.size) {
                        val d = distanceMeters(cur.lat, cur.lon, steps[stepIdx].lat, steps[stepIdx].lon)
                        if (d < minDistToStep) minDistToStep = d
                        val passed = d <= passThreshold || (minDistToStep <= passThreshold * 2.2 && d > minDistToStep + 22.0)
                        if (passed && stepIdx < steps.lastIndex) {
                            stepIdx++
                            minDistToStep = Double.MAX_VALUE
                        } else {
                            break
                        }
                    }

                    val nextStep = steps.getOrNull(stepIdx)
                    val dNext = nextStep?.let { distanceMeters(cur.lat, cur.lon, it.lat, it.lon) } ?: distToDest
                    val remBySteps = if (nextStep != null) {
                        dNext + steps.drop(stepIdx + 1).sumOf { it.distanceMeters }
                    } else distToDest
                    val remMeters = maxOf(distToDest, remBySteps)
                    val avgSpeed = if (plan.durationSeconds > 0 && plan.distanceMeters > 0.0) {
                        (plan.distanceMeters / plan.durationSeconds.toDouble()).coerceIn(if (isFoot) 0.9 else 4.0, if (isFoot) 2.2 else 28.0)
                    } else {
                        if (isFoot) 1.3 else 11.0
                    }
                    val remSec = (remMeters / avgSpeed).toInt().coerceAtLeast(1)

                    activeState.set(
                        NavState(
                            active = true,
                            destinationLabel = destLabel,
                            mode = plan.mode,
                            provider = plan.provider,
                            remainingMeters = remMeters,
                            remainingSeconds = remSec,
                            nextInstruction = nextStep?.instructionKo ?: "목적지 방향 이동",
                            nextDistanceMeters = dNext,
                            rerouteCount = reroutes,
                        ),
                    )

                    val suppressInitialCue = stepIdx == 0 && elapsed < 10_000L
                    if (!suppressInitialCue && nextStep != null && !nextStep.instructionKo.equals("목적지 도착", true)) {
                        val st = steps[stepIdx]
                        val cue: String? = when {
                            dNext <= nearThreshold && !st.announcedNear -> {
                                steps[stepIdx] = st.copy(announcedNear = true, announcedMid = true, announcedFar = true)
                                "잠시 후 ${st.instructionKo}입니다."
                            }
                            dNext <= midThreshold && !st.announcedMid -> {
                                steps[stepIdx] = st.copy(announcedMid = true, announcedFar = true)
                                "${formatDistanceKo(dNext)} 앞 ${st.instructionKo}입니다."
                            }
                            dNext <= farThreshold && !st.announcedFar && st.distanceMeters >= farThreshold -> {
                                steps[stepIdx] = st.copy(announcedFar = true)
                                "${formatDistanceKo(dNext)} 앞 ${st.instructionKo}입니다."
                            }
                            else -> null
                        }
                        if (cue != null) runCatching { sender(cue) }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } finally {
                if (registered && lm != null) {
                    runCatching { lm.removeUpdates(listener) }
                }
            }
        }
        activeJob.set(job)

        val reply = "${destLabel}까지 $modeKo 길안내를 시작합니다. $trafficNote " +
            "약 ${formatDistanceKo(initialPlan.distanceMeters)}, 소요 시간 약 ${formatDurationKo(initialPlan.durationSeconds)}입니다. " +
            "첫 안내는 $firstCue 입니다. (${initialPlan.provider})"
        return reply to false
    }

    fun statusSummary(): String {
        val st = activeState.get()
        if (!st.active) return "현재 진행 중인 길안내가 없습니다."
        return "${st.destinationLabel}까지 ${modeLabelKo(st.mode)} 기준 약 ${formatDistanceKo(st.remainingMeters)}, " +
            "${formatDurationKo(st.remainingSeconds)} 남았습니다. 다음 안내는 ${formatDistanceKo(st.nextDistanceMeters)} 앞 ${st.nextInstruction}입니다."
    }

    fun stopGuidance(reason: String = "user"): Pair<String, Boolean> {
        activeJob.getAndSet(null)?.cancel()
        val prev = activeState.getAndSet(NavState(active = false))
        return if (prev.active) {
            logger("Nav stop ($reason): ${prev.destinationLabel}")
            ("${prev.destinationLabel} 길안내를 종료했습니다.") to true
        } else {
            "진행 중인 길안내가 없습니다." to false
        }
    }
}
