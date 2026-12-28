package com.macedonga.visor.core.assistant

import android.content.Context
import android.location.Geocoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

internal data class GeoPoint(val lat: Double, val lon: Double, val label: String = "")

internal data class NavStep(
    val lat: Double,
    val lon: Double,
    val distanceMeters: Double,
    val instructionKo: String,
    val announcedFar: Boolean = false,
    val announcedMid: Boolean = false,
    val announcedNear: Boolean = false,
)

internal data class RoutePlan(
    val provider: String,
    val mode: String,
    val origin: GeoPoint,
    val destination: GeoPoint,
    val distanceMeters: Double,
    val durationSeconds: Int,
    val steps: List<NavStep>,
    val polyline: List<GeoPoint>,
)

internal data class NavState(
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

internal object NavigationEngine {
    private val http = OkHttpClient.Builder()
        .callTimeout(java.time.Duration.ofSeconds(12))
        .connectTimeout(java.time.Duration.ofSeconds(6))
        .readTimeout(java.time.Duration.ofSeconds(10))
        .build()

    private val lastFix = AtomicReference<GeoPoint?>(null)
    private val activeJob = AtomicReference<Job?>(null)
    private val activeState = AtomicReference(NavState(active = false))

    fun recordFix(lat: Double, lon: Double, label: String = "") {
        if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
            lastFix.set(GeoPoint(lat, lon, label))
        }
    }

    fun cachedFix(): GeoPoint? = lastFix.get()
    fun currentState(): NavState = activeState.get()

    fun isKorea(lat: Double, lon: Double): Boolean = lat in 33.0..38.9 && lon in 124.5..132.0

    fun isStopNavigationCommand(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return Regex(
            """^(?:.*?\s)?(?:네비|내비|길\s*안내|길안내|경로\s*안내)(?:\s*(?:을|를))?\s*(?:꺼|끄|종료|중지|그만|취소|끝)(?:해|줘|주세요|요|자|기)?[.!?,~。？！\s]*$""",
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
        return if (mins >= 60) "${mins / 60}시간 ${mins % 60}분" else "${mins}분"
    }

    fun formatDistanceKo(meters: Double): String =
        if (meters >= 1_000.0) String.format(Locale.US, "%.1f킬로미터", meters / 1_000.0)
        else "${((meters + 5.0) / 10.0).toInt() * 10}미터"

    suspend fun resolveOrigin(context: Context, rawOrigin: String, handset: Handset): GeoPoint? {
        val trimmed = rawOrigin.trim()
        val isCurrentAlias = trimmed.isEmpty() ||
            trimmed.equals("here", true) ||
            trimmed.equals("current", true) ||
            trimmed in setOf("현재 위치", "내 위치", "여기", "지금 여기", "출발지", "현위치")
        if (!isCurrentAlias) {
            return geocodePlace(context, trimmed, bias = lastFix.get())
        }
        lastFix.get()?.let { return it }
        val locDone = runCatching { handset.location() }.getOrNull() ?: return null
        if (locDone.failed) return null
        val coordMatch = Regex("""(-?\d+\.\d+)\s*,\s*(-?\d+\.\d+)""").find(locDone.text) ?: return null
        val lat = coordMatch.groupValues[1].toDoubleOrNull() ?: return null
        val lon = coordMatch.groupValues[2].toDoubleOrNull() ?: return null
        val pt = GeoPoint(lat, lon, locDone.text.substringBefore(" (").trim())
        lastFix.set(pt)
        return pt
    }

    suspend fun geocodePlace(context: Context, query: String, bias: GeoPoint? = null): GeoPoint? = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext null
        val latLonMatch = Regex("""^\s*(-?\d+\.\d+)\s*,\s*(-?\d+\.\d+)\s*$""").find(q)
        if (latLonMatch != null) {
            val lat = latLonMatch.groupValues[1].toDoubleOrNull()
            val lon = latLonMatch.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) return@withContext GeoPoint(lat, lon, q)
        }
        // 1) Android Geocoder (uses Google Play Services / platform index worldwide)
        val geoPt = runCatching {
            @Suppress("DEPRECATION")
            val geocoder = Geocoder(context, Locale.KOREA)
            val list = if (bias != null) {
                geocoder.getFromLocationName(
                    q,
                    3,
                    bias.lat - 0.45,
                    bias.lon - 0.45,
                    bias.lat + 0.45,
                    bias.lon + 0.45,
                ).orEmpty().ifEmpty { geocoder.getFromLocationName(q, 3).orEmpty() }
            } else {
                geocoder.getFromLocationName(q, 3).orEmpty()
            }
            list.firstOrNull()?.let { addr ->
                GeoPoint(addr.latitude, addr.longitude, addr.featureName ?: addr.locality ?: q)
            }
        }.getOrNull()
        if (geoPt != null) return@withContext geoPt

        // 2) OpenStreetMap Nominatim fallback (biased near current GPS when available)
        val encoded = URLEncoder.encode(q, "UTF-8")
        val viewbox = bias?.let { "&viewbox=${it.lon - 0.5},${it.lat + 0.5},${it.lon + 0.5},${it.lat - 0.5}" }.orEmpty()
        val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=ko,en&q=$encoded$viewbox"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "VisorSmartGlasses/1.0 (navigation)")
            .build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val arr = JSONArray(body)
                if (arr.length() == 0) return@use null
                val obj = arr.getJSONObject(0)
                val lat = obj.optDouble("lat", Double.NaN)
                val lon = obj.optDouble("lon", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) return@use null
                GeoPoint(lat, lon, obj.optString("display_name").substringBefore(",").ifBlank { q })
            }
        }.getOrNull()
    }

    suspend fun computeRoute(
        cfg: AssistantConfig,
        origin: GeoPoint,
        destination: GeoPoint,
        mode: String = "car",
    ): RoutePlan = withContext(Dispatchers.IO) {
        val normMode = if (mode.lowercase() in setOf("walk", "foot", "walking", "도보", "걷기")) "foot" else "car"
        val korea = isKorea(origin.lat, origin.lon) && isKorea(destination.lat, destination.lon)

        if (korea && normMode == "car" && cfg.kakaoRestApiKey.isNotBlank()) {
            val kakaoPlan = runCatching { fetchKakaoCarRoute(cfg.kakaoRestApiKey.trim(), origin, destination) }.getOrNull()
            if (kakaoPlan != null) return@withContext kakaoPlan
        }
        if (!korea && cfg.googleMapsApiKey.isNotBlank()) {
            val googlePlan = runCatching { fetchGoogleRoute(cfg.googleMapsApiKey.trim(), origin, destination, normMode) }.getOrNull()
            if (googlePlan != null) return@withContext googlePlan
        }
        fetchOsrmRoute(origin, destination, normMode)
    }

    private fun fetchKakaoCarRoute(apiKey: String, origin: GeoPoint, dest: GeoPoint): RoutePlan? {
        val url = "https://apis-navi.kakaomobility.com/v1/directions" +
            "?origin=${origin.lon},${origin.lat}&destination=${dest.lon},${dest.lat}&priority=RECOMMEND"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "KakaoAK $apiKey")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val json = JSONObject(resp.body?.string().orEmpty())
            val routes = json.optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val route = routes.getJSONObject(0)
            if (route.optInt("result_code", 0) != 0) return null
            val summary = route.optJSONObject("summary") ?: return null
            val dist = summary.optDouble("distance", 0.0)
            val dur = summary.optInt("duration", 0)
            val steps = ArrayList<NavStep>()
            val poly = ArrayList<GeoPoint>()
            val sections = route.optJSONArray("sections") ?: JSONArray()
            for (s in 0 until sections.length()) {
                val roads = sections.getJSONObject(s).optJSONArray("roads") ?: continue
                for (r in 0 until roads.length()) {
                    val vtx = roads.getJSONObject(r).optJSONArray("vertexes") ?: continue
                    var k = 0
                    while (k + 1 < vtx.length()) {
                        poly += GeoPoint(vtx.getDouble(k + 1), vtx.getDouble(k))
                        k += 2
                    }
                }
                val guides = sections.getJSONObject(s).optJSONArray("guides") ?: continue
                for (g in 0 until guides.length()) {
                    val gd = guides.getJSONObject(g)
                    val gLat = gd.optDouble("y", Double.NaN)
                    val gLon = gd.optDouble("x", Double.NaN)
                    val guidance = gd.optString("guidance").trim()
                    if (gLat.isFinite() && gLon.isFinite() && guidance.isNotEmpty()) {
                        steps += NavStep(
                            lat = gLat,
                            lon = gLon,
                            distanceMeters = gd.optDouble("distance", 0.0),
                            instructionKo = guidance,
                        )
                    }
                }
            }
            return RoutePlan("kakao-navi", "car", origin, dest, dist, dur, steps, poly)
        }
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
            .header("X-Goog-FieldMask", "routes.duration,routes.distanceMeters,routes.legs.steps.navigationInstruction,routes.legs.steps.startLocation")
            .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val routes = JSONObject(resp.body?.string().orEmpty()).optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val route = routes.getJSONObject(0)
            val dist = route.optDouble("distanceMeters", 0.0)
            val durStr = route.optString("duration", "0s").removeSuffix("s")
            val dur = durStr.toDoubleOrNull()?.toInt() ?: 0
            val steps = ArrayList<NavStep>()
            val legs = route.optJSONArray("legs") ?: JSONArray()
            for (l in 0 until legs.length()) {
                val legSteps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                for (st in 0 until legSteps.length()) {
                    val stepObj = legSteps.getJSONObject(st)
                    val latLng = stepObj.optJSONObject("startLocation")?.optJSONObject("latLng") ?: continue
                    val instr = stepObj.optJSONObject("navigationInstruction")?.optString("instructions")?.trim().orEmpty()
                    if (instr.isNotEmpty()) {
                        steps += NavStep(
                            lat = latLng.optDouble("latitude"),
                            lon = latLng.optDouble("longitude"),
                            distanceMeters = 0.0,
                            instructionKo = instr,
                        )
                    }
                }
            }
            return RoutePlan("google-routes", mode, origin, dest, dist, dur, steps, emptyList())
        }
    }

    private fun fetchOsrmRoute(origin: GeoPoint, dest: GeoPoint, mode: String): RoutePlan {
        val profile = if (mode == "foot") "foot" else "driving"
        val url = "https://router.project-osrm.org/route/v1/$profile/" +
            "${origin.lon},${origin.lat};${dest.lon},${dest.lat}?overview=full&geometries=geojson&steps=true"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "VisorSmartGlasses/1.0 (navigation)")
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("OSRM HTTP ${resp.code}")
            val routes = JSONObject(body).optJSONArray("routes") ?: error("no OSRM routes")
            if (routes.length() == 0) error("empty OSRM routes")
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
                    val loc = st.optJSONObject("maneuver")?.optJSONArray("location") ?: continue
                    val maneuver = st.optJSONObject("maneuver")?.optString("type").orEmpty()
                    val modifier = st.optJSONObject("maneuver")?.optString("modifier").orEmpty()
                    val road = st.optString("name").trim()
                    val text = maneuverToKo(maneuver, modifier, road)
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
            return RoutePlan("osrm", mode, origin, dest, dist, dur, steps, poly)
        }
    }

    private fun maneuverToKo(type: String, modifier: String, road: String): String {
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
            "roundabout", "rotary" -> "로터리 진입"
            "merge" -> "합류"
            "fork" -> if (dir.isNotEmpty()) "$dir 분기" else "갈림길"
            else -> dir.ifEmpty { "이동" }
        }
        val safeRoad = road.takeIf { it.isNotBlank() && !it.any { ch -> ch.code >= 0x3040 } }
        return if (safeRoad != null && type != "arrive") "$safeRoad $base" else base
    }

    fun startGuidance(
        scope: CoroutineScope,
        context: Context,
        cfgProvider: () -> AssistantConfig,
        handset: Handset,
        destinationQuery: String,
        mode: String,
        speakGuidance: suspend (String) -> Unit,
        onResult: (String, Boolean) -> Unit,
    ) {
        activeJob.getAndSet(null)?.cancel()
        scope.launch(Dispatchers.IO) {
            try {
                val origin = resolveOrigin(context, "", handset)
                if (origin == null) {
                    onResult("현재 위치를 확인할 수 없어 길안내를 시작하지 못했습니다.", true)
                    return@launch
                }
                val dest = geocodePlace(context, destinationQuery, bias = origin)
                if (dest == null) {
                    onResult(""$destinationQuery" 위치를 찾지 못했습니다.", true)
                    return@launch
                }
                val cfg = cfgProvider()
                var plan = computeRoute(cfg, origin, dest, mode)
                var steps = plan.steps.toMutableList()
                var reroutes = 0
                val destLabel = dest.label.ifBlank { destinationQuery }

                val summary = "${destLabel}까지 ${plan.mode} 경로 안내를 시작합니다. " +
                    "예상 거리 ${formatDistanceKo(plan.distanceMeters)}, 소요 시간 ${formatDurationKo(plan.durationSeconds)}입니다."
                activeState.set(
                    NavState(
                        active = true,
                        destinationLabel = destLabel,
                        mode = plan.mode,
                        provider = plan.provider,
                        remainingMeters = plan.distanceMeters,
                        remainingSeconds = plan.durationSeconds,
                        nextInstruction = steps.firstOrNull()?.instructionKo ?: "목적지 방향 이동",
                        nextDistanceMeters = steps.firstOrNull()?.distanceMeters ?: plan.distanceMeters,
                        rerouteCount = reroutes,
                    )
                )
                onResult("$summary (경로 엔진: ${plan.provider})", false)
                runCatching { speakGuidance(summary) }

                val job = scope.launch(Dispatchers.IO) {
                    var stepIdx = 0
                    var offRouteStreak = 0
                    val farThreshold = if (plan.mode == "foot") 90.0 else 550.0
                    val midThreshold = if (plan.mode == "foot") 35.0 else 180.0
                    val nearThreshold = if (plan.mode == "foot") 15.0 else 60.0
                    val offRouteThreshold = if (plan.mode == "foot") 45.0 else 80.0

                    while (isActive) {
                        delay(2_000L)
                        val cur = lastFix.get() ?: continue
                        val distToDest = distanceMeters(cur.lat, cur.lon, dest.lat, dest.lon)
                        if (distToDest <= 25.0) {
                            activeState.set(NavState(active = false))
                            runCatching { speakGuidance("${destLabel}에 도착했습니다. 길안내를 종료합니다.") }
                            break
                        }

                        if (plan.polyline.size >= 4) {
                            val minPolyDist = plan.polyline.minOf { distanceMeters(cur.lat, cur.lon, it.lat, it.lon) }
                            if (minPolyDist > offRouteThreshold) {
                                offRouteStreak++
                            } else {
                                offRouteStreak = 0
                            }
                            if (offRouteStreak >= 4) {
                                offRouteStreak = 0
                                reroutes++
                                plan = runCatching { computeRoute(cfgProvider(), cur, dest, plan.mode) }.getOrElse { plan }
                                steps = plan.steps.toMutableList()
                                stepIdx = 0
                                runCatching { speakGuidance("경로를 이탈해 다시 안내합니다.") }
                            }
                        }

                        while (stepIdx < steps.size) {
                            val d = distanceMeters(cur.lat, cur.lon, steps[stepIdx].lat, steps[stepIdx].lon)
                            if (d < 12.0 && stepIdx < steps.lastIndex) stepIdx++ else break
                        }

                        val nextStep = steps.getOrNull(stepIdx)
                        val dNext = nextStep?.let { distanceMeters(cur.lat, cur.lon, it.lat, it.lon) } ?: distToDest
                        val speedMps = if (plan.mode == "foot") 1.3 else 11.0
                        val remSec = (distToDest / speedMps).toInt().coerceAtLeast(1)

                        activeState.set(
                            NavState(
                                active = true,
                                destinationLabel = destLabel,
                                mode = plan.mode,
                                provider = plan.provider,
                                remainingMeters = distToDest,
                                remainingSeconds = remSec,
                                nextInstruction = nextStep?.instructionKo ?: "목적지 방향 이동",
                                nextDistanceMeters = dNext,
                                rerouteCount = reroutes,
                            )
                        )

                        if (nextStep != null) {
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
                                dNext <= farThreshold && !st.announcedFar -> {
                                    steps[stepIdx] = st.copy(announcedFar = true)
                                    "${formatDistanceKo(dNext)} 앞 ${st.instructionKo}입니다."
                                }
                                else -> null
                            }
                            if (cue != null) runCatching { speakGuidance(cue) }
                        }
                    }
                }
                activeJob.set(job)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                activeState.set(NavState(active = false))
                onResult("길안내 시작 실패: ${e.message ?: e.javaClass.simpleName}", true)
            }
        }
    }

    fun stopGuidance(reason: String = "stopped"): String {
        activeJob.getAndSet(null)?.cancel()
        val prev = activeState.getAndSet(NavState(active = false))
        return if (prev.active) "${prev.destinationLabel} 길안내를 종료했습니다 ($reason)." else "진행 중인 길안내가 없습니다."
    }
}
