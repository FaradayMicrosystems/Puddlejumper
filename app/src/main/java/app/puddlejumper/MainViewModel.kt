package app.puddlejumper

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.puddlejumper.core.ChargeStopPlan
import app.puddlejumper.core.ChargeStopPlanner
import app.puddlejumper.core.ChargerSource
import app.puddlejumper.core.ChargingStation
import app.puddlejumper.core.Km
import app.puddlejumper.core.Forecast
import app.puddlejumper.core.LatLon
import app.puddlejumper.core.LegReport
import app.puddlejumper.core.MapboxRouter
import app.puddlejumper.core.NavProgress
import app.puddlejumper.core.NominatimGeocoder
import app.puddlejumper.core.NrelSource
import app.puddlejumper.core.OpenMeteo
import app.puddlejumper.core.OpenChargeMapSource
import app.puddlejumper.core.OsrmRouter
import app.puddlejumper.core.PhotonGeocoder
import app.puddlejumper.core.Place
import app.puddlejumper.core.RangePlanner
import app.puddlejumper.core.RangeSettings
import app.puddlejumper.core.ReachProfile
import app.puddlejumper.core.RoadReachSampler
import app.puddlejumper.core.Route
import app.puddlejumper.core.Router
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class Waypoint(
    val name: String,
    val location: LatLon,
    val isCurrentLocation: Boolean = false,
    /** A charging stop: you charge to full here even when "Charge to full at each stop" is off. */
    val isCharger: Boolean = false,
)

/** Stop numbers (from 0) where the driver charges. */
private fun List<Waypoint>.chargeStops(): Set<Int> = indices.filter { this[it].isCharger }.toSet()

/** Turn-by-turn guidance in progress. */
data class NavUi(
    /** The route being driven; replaced after each reroute. */
    val route: Route,
    /** Latest position on the route; null until the first GPS reading. */
    val progress: NavProgress? = null,
    val rerouting: Boolean = false,
    val muted: Boolean = false,
    /** Number of the stop the driver is heading to, as shown on the map (stop 1 is the start). */
    val nextStopNumber: Int = 2,
    /** Direction of travel from GPS, once moving; used to turn the map heading-up. */
    val headingDeg: Double? = null,
    /** Latest GPS position (not snapped to the route). */
    val position: LatLon? = null,
)

data class UiState(
    val waypoints: List<Waypoint> = emptyList(),
    val route: Route? = null,
    val legs: List<LegReport> = emptyList(),
    /** Suggested fast-charger stops for legs that run below the reserve; null when none were needed or looked up. */
    val chargePlan: ChargeStopPlan? = null,
    val chargers: List<ChargingStation> = emptyList(),
    val settings: RangeSettings,
    /** Draw extra rings at 2 and 3 full charges around each stop. */
    val multiJumpView: Boolean = false,
    /** True once the user has tapped Chargers; the map then reloads chargers as it moves. */
    val chargersOn: Boolean = false,
    /** Weather layer: forecasts at the map centre and at every stop. */
    val weatherOn: Boolean = false,
    /** Forecast at the map centre, once loaded. */
    val centerForecast: Forecast? = null,
    /** Forecasts at stops, keyed by the stop's position. */
    val stopForecasts: Map<LatLon, Forecast> = emptyMap(),
    /**
     * Road-network reach around each stop, keyed by the stop's position. A stop without one
     * (still loading, offline) falls back to a straight-line circle.
     */
    val reach: Map<LatLon, ReachProfile> = emptyMap(),
    val loading: Boolean = false,
    /** Non-null while navigating. */
    val nav: NavUi? = null,
    /** One-shot message for a snackbar; cleared by [MainViewModel.messageShown]. */
    val message: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val prefs = Prefs(app)
    /** Mapbox when this build has a token (repository secret MAPBOX_ACCESS_TOKEN), else the OSRM test server. */
    private val router: Router =
        BuildConfig.MAPBOX_ACCESS_TOKEN.takeIf { it.isNotBlank() }?.let { MapboxRouter(it) } ?: OsrmRouter()
    val routerName: String get() = router.name

    private val _state = MutableStateFlow(
        UiState(
            settings = RangeSettings(prefs.fullRangeMeters, prefs.reservePercent, prefs.chargeAtEachStop),
            // Stops from the last session. GPS adds "My location" in front once it has a fix.
            waypoints = prefs.savedStops,
            multiJumpView = prefs.multiJumpView,
            weatherOn = prefs.weatherOn,
        )
    )
    val state: StateFlow<UiState> = _state

    fun addWaypoint(name: String, location: LatLon, isCharger: Boolean = false) = _state.update {
        // Route no longer matches the stops; keep the old line hidden until the user re-routes.
        it.copy(waypoints = it.waypoints + Waypoint(name, location, isCharger = isCharger), route = null, legs = emptyList(), chargePlan = null)
    }

    /** Adds a stop from a tap-and-hold on the map, then names it by its street address in the background. */
    fun dropPin(location: LatLon) {
        val label = "Pin %.4f, %.4f".format(location.lat, location.lon)
        addWaypoint(label, location)
        viewModelScope.launch {
            val name = runCatching { NominatimGeocoder.parseReverse(Http.get(NominatimGeocoder.reverseUrl(location))) }
                .getOrNull() ?: return@launch
            _state.update { s ->
                s.copy(waypoints = s.waypoints.map { if (it.location == location && it.name == label) it.copy(name = name) else it })
            }
        }
    }

    fun removeWaypoint(index: Int) = _state.update {
        it.copy(waypoints = it.waypoints.filterIndexed { i, _ -> i != index }, route = null, legs = emptyList(), chargePlan = null)
    }

    /** Last known GPS position; it becomes stop 1 automatically. */
    private var currentLocation: LatLon? = null

    /** Makes [location] stop 1, unless a current-location stop is already in the list. */
    fun setCurrentLocation(location: LatLon) {
        currentLocation = location
        _state.update {
            if (it.waypoints.any { w -> w.isCurrentLocation }) it
            else it.copy(
                waypoints = listOf(currentLocationStop(location)) + it.waypoints,
                route = null,
                legs = emptyList(),
                chargePlan = null,
            )
        }
    }

    private fun currentLocationStop(location: LatLon) = Waypoint("My location", location, isCurrentLocation = true)

    /** Removes all stops except your current location, which stays as stop 1. */
    fun clear() = _state.update {
        it.copy(
            waypoints = listOfNotNull(currentLocation?.let(::currentLocationStop)),
            route = null,
            legs = emptyList(),
            chargePlan = null,
            chargers = emptyList(),
            chargersOn = false,
        )
    }

    fun setFullRange(km: Double) = updateSettings { it.copy(fullRangeMeters = Km.toMeters(km)) }

    fun setChargeAtEachStop(on: Boolean) = updateSettings { it.copy(chargeToFullAtEachStop = on) }

    fun setReservePercent(p: Int) = updateSettings { it.copy(reservePercent = p) }

    fun setMultiJumpView(on: Boolean) {
        prefs.multiJumpView = on
        _state.update { it.copy(multiJumpView = on) }
    }

    fun setWeatherOn(on: Boolean) {
        prefs.weatherOn = on
        _state.update { if (on) it.copy(weatherOn = true) else it.copy(weatherOn = false, centerForecast = null, stopForecasts = emptyMap()) }
    }

    /** Map centre for the weather layer; set after every pan or zoom. */
    private var weatherCenter: LatLon? = null

    fun setWeatherCenter(center: LatLon) {
        weatherCenter = center
        if (_state.value.weatherOn) refreshWeather()
    }

    /** Forecasts by rounded position (about 10 km, near the forecast models' grid), with the time they were fetched. */
    private val forecastCache = HashMap<String, Pair<Long, Forecast>>()
    private var weatherJob: Job? = null

    private fun cacheKey(p: LatLon) = "%.1f,%.1f".format(java.util.Locale.ROOT, p.lat, p.lon)

    /** Loads forecasts for the map centre and every stop. Failures are skipped; the layer shows what loaded. */
    private fun refreshWeather() {
        val center = weatherCenter
        val stops = _state.value.waypoints.map { it.location }
        val points = listOfNotNull(center) + stops
        weatherJob?.cancel()
        weatherJob = viewModelScope.launch {
            val now = System.currentTimeMillis()
            forecastCache.values.removeAll { now - it.first > FORECAST_MAX_AGE_MS }
            points.filter { cacheKey(it) !in forecastCache }
                .distinctBy(::cacheKey)
                .map { p -> async { p to runCatching { OpenMeteo.parse(Http.get(OpenMeteo.forecastUrl(p)), p) }.getOrNull() } }
                .awaitAll()
                .forEach { (p, f) -> if (f != null) forecastCache[cacheKey(p)] = now to f }
            if (!_state.value.weatherOn) return@launch
            fun at(p: LatLon) = forecastCache[cacheKey(p)]?.second?.copy(location = p)
            _state.update {
                it.copy(
                    centerForecast = center?.let(::at),
                    stopForecasts = stops.mapNotNull { p -> at(p)?.let { f -> p to f } }.toMap(),
                )
            }
        }
    }

    private val reachSampler = RoadReachSampler()

    /**
     * Fetches road-network reach for stops that have none, or whose profile was sampled for a range more
     * than 25% away from the current one. Smaller slider moves just rescale the existing profile.
     * One request per stop, spaced out to respect the public OSRM server's usage policy.
     */
    private suspend fun refreshReach(stops: List<LatLon>, rangeM: Double) {
        _state.update { s -> s.copy(reach = s.reach.filterKeys { it in stops }) }
        for (p in stops.distinct()) {
            if (_state.value.reach[p]?.fits(rangeM) == true) continue
            val profile = try {
                reachSampler.parse(Http.get(reachSampler.tableUrl(p, rangeM)), p, rangeM)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null // keep the circle (or the older profile) for this stop
            }
            if (profile != null) _state.update { s -> s.copy(reach = s.reach + (p to profile)) }
            delay(REACH_REQUEST_GAP_MS)
        }
    }

    // Declared after the weather and reach fields it uses, so they exist when it first runs.
    init {
        // Stops or range changed: refresh road reach. collectLatest drops work for stale input,
        // and the short wait lets the range slider settle before any request goes out.
        viewModelScope.launch {
            _state.map { it.waypoints.map { w -> w.location } to it.settings.fullRangeMeters }
                .distinctUntilChanged()
                .collectLatest { (stops, range) ->
                    delay(REACH_DEBOUNCE_MS)
                    refreshReach(stops, range)
                }
        }
        // Save stops whenever they change, so they are still there after the app is closed.
        viewModelScope.launch {
            _state.map { it.waypoints }
                .distinctUntilChanged()
                .collect { prefs.savedStops = it }
        }
        // Stops added, removed or moved: fetch weather for them too.
        viewModelScope.launch {
            _state.map { it.weatherOn to it.waypoints.map { w -> w.location } }
                .distinctUntilChanged()
                .collect { (on, _) -> if (on) refreshWeather() }
        }
    }

    private fun updateSettings(change: (RangeSettings) -> RangeSettings) {
        val s = change(_state.value.settings)
        prefs.fullRangeMeters = s.fullRangeMeters
        prefs.reservePercent = s.reservePercent
        prefs.chargeAtEachStop = s.chargeToFullAtEachStop
        _state.update {
            val route = it.route
            it.copy(
                settings = s,
                legs = route?.let { r -> plan(r, s) }.orEmpty(),
                // Re-pick charging stops for the new range from the chargers already loaded (no network).
                chargePlan = if (route != null && route === chargeCandidates?.first) {
                    ChargeStopPlanner.plan(route.legs, chargeCandidates!!.second, s, it.waypoints.chargeStops()).takeIf { p -> p.stops.isNotEmpty() || p.unsolvedLegs.isNotEmpty() }
                } else null,
            )
        }
    }

    private fun plan(route: Route, s: RangeSettings) =
        RangePlanner.plan(route.legs.map { it.distanceMeters }, s, _state.value.waypoints.chargeStops())

    fun computeRoute() {
        val stops = _state.value.waypoints
        if (stops.size < 2) return say("Add at least two stops first.")
        launchLoading {
            val route = router.parse(Http.get(router.routeUrl(stops.map { it.location })))
            _state.update { it.copy(route = route, legs = plan(route, it.settings), chargePlan = null) }
            if (_state.value.legs.any { !it.reachable }) suggestChargeStops(route)
        }
    }

    /**
     * Finds DC fast chargers along [route] and picks stops so no leg runs below the reserve.
     * One charger lookup for the whole route; the picking itself is offline ([ChargeStopPlanner]).
     */
    private suspend fun suggestChargeStops(route: Route) {
        val source = chargerSource() ?: return
        val stations = when (source) {
            is OpenChargeMapSource -> source.parse(Http.get(source.alongRouteUrl(route.geometry, ChargeStopPlanner.MAX_OFF_ROUTE_M)))
            is NrelSource -> source.parse(Http.postForm(source.nearbyRouteUrl, source.routeForm(route.geometry, ChargeStopPlanner.MAX_OFF_ROUTE_M)))
            else -> return
        }
        val s = _state.value
        if (s.route !== route) return // stops changed while loading
        chargeCandidates = route to stations
        val plan = ChargeStopPlanner.plan(route.legs, stations, s.settings, s.waypoints.chargeStops())
        val shown = (plan.stops.map { it.station } + s.chargers).distinctBy { it.id }
        _state.update { it.copy(chargePlan = plan, chargers = shown) }
        when {
            plan.stops.isEmpty() -> say("No fast charger found within reach on the short legs. Try a lower reserve or add a stop.")
            plan.unsolvedLegs.isNotEmpty() -> say("Found ${plan.stops.size} charging stop(s), but some legs still have no fast charger in reach.")
            else -> say("${plan.stops.size} charging stop(s) suggested. Tap Add to put them in your route.")
        }
    }

    /** Fast chargers found along the current route, kept so range changes can re-plan offline. */
    private var chargeCandidates: Pair<Route, List<ChargingStation>>? = null

    /** Puts the suggested chargers into the stop list in driving order, then routes again. */
    fun addChargeStops() {
        val plan = _state.value.chargePlan?.takeIf { it.stops.isNotEmpty() } ?: return
        _state.update {
            it.copy(
                waypoints = ChargeStopPlanner.insert(it.waypoints, plan) { st -> Waypoint("⚡ ${st.name}", st.location, isCharger = true) },
                route = null,
                legs = emptyList(),
                chargePlan = null,
            )
        }
        computeRoute()
    }

    // ---- Turn-by-turn navigation (runs in NavSession + NavigationService so it survives the screen) ----

    init {
        viewModelScope.launch { NavSession.state.collect { n -> _state.update { it.copy(nav = n) } } }
        viewModelScope.launch { NavSession.messages.collect { say(it) } }
    }

    fun startNavigation() {
        val s = _state.value
        val route = s.route ?: return say("Plan a route first.")
        NavSession.start(getApplication(), route, s.waypoints.drop(1).map { it.location }, router, prefs.voiceMuted)
        if (router is OsrmRouter) say("Using the OSRM test server: this build has no Mapbox token.")
    }

    fun stopNavigation() = NavSession.stop(getApplication())

    fun setVoiceMuted(muted: Boolean) {
        prefs.voiceMuted = muted
        NavSession.setMuted(muted)
    }

    /** Loads chargers along the route when there is one (NREL), otherwise around [center]. */
    private fun chargerSource(): ChargerSource? = when (prefs.chargerSource) {
        ChargerSourceType.NREL -> NrelSource(prefs.nrelKey)
        ChargerSourceType.OPEN_CHARGE_MAP -> prefs.ocmKey.takeIf { it.isNotBlank() }?.let { OpenChargeMapSource(it) }
    }

    private var refreshJob: Job? = null

    /**
     * Quietly loads chargers for the visible map after a pan or zoom, adding them to those already shown.
     * Does nothing until the user has turned chargers on with the Chargers button.
     */
    fun refreshChargersForView(center: LatLon, radiusMeters: Double) {
        if (!_state.value.chargersOn) return
        val source = chargerSource() ?: return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val found = try {
                source.parse(Http.get(source.nearbyUrl(center, radiusMeters, limit = MAX_PER_REQUEST)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch // a failed background refresh keeps what is already on the map
            }
            _state.update { s ->
                val merged = (found + s.chargers).distinctBy { it.id }
                // Keep the newest results when the map has collected a lot of markers.
                s.copy(chargers = merged.take(MAX_SHOWN))
            }
        }
    }

    fun loadChargers(center: LatLon, radiusMeters: Double) {
        val source = chargerSource() ?: return say("This build has no Open Charge Map key.")
        val route = _state.value.route
        _state.update { it.copy(chargersOn = true) }
        launchLoading {
            val stations = if (source is NrelSource && route != null) {
                source.parse(Http.postForm(source.nearbyRouteUrl, source.routeForm(route.geometry, CORRIDOR_M)))
            } else {
                source.parse(Http.get(source.nearbyUrl(center, radiusMeters, limit = MAX_PER_REQUEST)))
            }
            _state.update { it.copy(chargers = stations) }
            val where = if (route != null && source is NrelSource) " along your route" else ""
            val demo = if (source is NrelSource && prefs.nrelKey == "DEMO_KEY") " (shared demo key)" else ""
            say("${stations.size} chargers from ${source.name}$where$demo")
        }
    }

    fun search(query: String, onResult: (List<Place>) -> Unit) {
        if (query.isBlank()) return
        launchLoading {
            val places = NominatimGeocoder.parse(Http.get(NominatimGeocoder.searchUrl(query)))
            if (places.isEmpty()) say("No places found for \"$query\"") else onResult(places)
        }
    }

    /** Search-as-you-type suggestions, nearest to [near] first. Throws on network errors; callers ignore them. */
    suspend fun suggest(query: String, near: LatLon?): List<Place> =
        PhotonGeocoder.parse(Http.get(PhotonGeocoder.autocompleteUrl(query, near)))

    fun messageShown() = _state.update { it.copy(message = null) }

    private fun say(msg: String) = _state.update { it.copy(message = msg) }

    private fun launchLoading(block: suspend () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.message ?: e.javaClass.simpleName)
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    companion object {
        /** Chargers within 8 km of the route line. */
        const val CORRIDOR_M = 8_000.0
        const val MAX_PER_REQUEST = 500
        const val MAX_SHOWN = 1_500
        const val FORECAST_MAX_AGE_MS = 60 * 60 * 1000L
        const val REACH_DEBOUNCE_MS = 700L
        const val REACH_REQUEST_GAP_MS = 1_100L
    }
}
