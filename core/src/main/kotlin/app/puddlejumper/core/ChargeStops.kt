package app.puddlejumper.core

/** A charger suggested as a new stop inside leg [legIndex], [alongMeters] from the leg's start. */
data class ChargeStop(
    val legIndex: Int,
    val station: ChargingStation,
    val alongMeters: Double,
    /** Straight-line distance from the route to the charger. */
    val offRouteMeters: Double,
)

data class ChargeStopPlan(
    val stops: List<ChargeStop>,
    /** Legs where no usable fast charger was found in range: the driver still runs short there. */
    val unsolvedLegs: List<Int>,
)

/**
 * Picks DC fast chargers along a route so every leg arrives above the reserve.
 * Greedy, like a driver would: on each leg that is too long, drive as far as the battery safely allows and stop
 * at the last good fast charger before that point, then repeat on a full charge.
 *
 * Pure geometry, no extra network calls: road distance to a charger is estimated as distance along the route
 * plus [DETOUR_FACTOR] x its straight-line distance off the route (there and back).
 */
object ChargeStopPlanner {
    /** Chargers further than this from the route line are ignored. */
    const val MAX_OFF_ROUTE_M = 5_000.0
    /** Roads wind: a 2 km straight-line hop is about 2.6 km by road. */
    const val DETOUR_FACTOR = 1.3
    /** A charge stop must move you at least this far along, or it is not worth stopping. */
    const val MIN_PROGRESS_M = 20_000.0
    /** Slower "DC fast" sites (e.g. 25 kW) are only used when nothing quicker fits. */
    const val PREFERRED_KW = 50.0

    fun usable(s: ChargingStation): Boolean =
        (s.maxSpeed == ChargerSpeed.DC_FAST || (s.maxPowerKw ?: 0.0) >= 40.0) &&
            s.status != ChargerStatus.OUT_OF_SERVICE && s.status != ChargerStatus.PLANNED

    /**
     * @param legs the routed legs, in order. Their step geometry is used to place chargers along each leg.
     * @param chargers candidate stations (anything; unusable ones are filtered out here).
     */
    fun plan(
        legs: List<RouteLeg>,
        chargers: List<ChargingStation>,
        settings: RangeSettings,
        chargeAtStops: Set<Int> = emptySet(),
    ): ChargeStopPlan {
        val candidates = chargers.filter(::usable)
        val stops = mutableListOf<ChargeStop>()
        val unsolved = mutableListOf<Int>()
        var range = settings.fullRangeMeters
        legs.forEachIndexed { legIndex, leg ->
            if (legIndex > 0 && (settings.chargeToFullAtEachStop || legIndex in chargeAtStops)) {
                range = settings.fullRangeMeters
            }
            val line = Polyline(legLine(leg))
            // Scale geometry length to the router's reported road distance.
            val scale = if (line.length > 0) leg.distanceMeters / line.length else 1.0
            val placed = candidates.mapNotNull { c ->
                val (along, off) = line.project(c.location)
                if (off <= MAX_OFF_ROUTE_M) Placed(c, along * scale, off) else null
            }
            var pos = 0.0
            while (leg.distanceMeters - pos > range - settings.reserveMeters) {
                val budget = range - settings.reserveMeters
                val reachable = placed.filter {
                    it.along > pos + MIN_PROGRESS_M && it.along - pos + it.off * DETOUR_FACTOR <= budget
                }
                // Prefer proper fast chargers; within those, the furthest along. Ties: more power.
                val pick = reachable.filter { (it.station.maxPowerKw ?: 0.0) >= PREFERRED_KW }
                    .ifEmpty { reachable }
                    .maxWithOrNull(compareBy<Placed> { it.along }.thenBy { it.station.maxPowerKw ?: 0.0 })
                if (pick == null) {
                    unsolved += legIndex
                    range -= leg.distanceMeters - pos
                    return@forEachIndexed
                }
                stops += ChargeStop(legIndex, pick.station, pick.along, pick.off)
                // Arrive at the charger, charge to full, drive back to the route.
                range = settings.fullRangeMeters - pick.off * DETOUR_FACTOR
                pos = pick.along
            }
            range -= leg.distanceMeters - pos
        }
        return ChargeStopPlan(stops, unsolved)
    }

    /**
     * Inserts the plan's chargers into [waypoints] (one more stop than legs) in driving order.
     */
    fun <T> insert(waypoints: List<T>, plan: ChargeStopPlan, toWaypoint: (ChargingStation) -> T): List<T> {
        val byLeg = plan.stops.groupBy { it.legIndex }
        val out = mutableListOf<T>()
        waypoints.forEachIndexed { i, w ->
            out += w
            byLeg[i]?.sortedBy { it.alongMeters }?.forEach { out += toWaypoint(it.station) }
        }
        return out
    }

    private fun legLine(leg: RouteLeg): List<LatLon> {
        val pts = mutableListOf<LatLon>()
        for (s in leg.steps) {
            val g = s.geometry.ifEmpty { listOf(s.location) }
            for (p in g) if (pts.isEmpty() || pts.last() != p) pts += p
        }
        return pts
    }

    private data class Placed(val station: ChargingStation, val along: Double, val off: Double)
}

/** A line with cumulative distances, for projecting points onto it. */
internal class Polyline(points: List<LatLon>) {
    private val pts = Geo.thin(points, 200.0)
    private val cum = DoubleArray(pts.size).also { c ->
        for (i in 1 until pts.size) c[i] = c[i - 1] + Geo.distanceMeters(pts[i - 1], pts[i])
    }
    val length: Double get() = if (cum.isEmpty()) 0.0 else cum.last()

    /** (distance along the line to the closest point, distance from [p] to that point). */
    fun project(p: LatLon): Pair<Double, Double> {
        if (pts.isEmpty()) return 0.0 to Double.MAX_VALUE
        if (pts.size == 1) return 0.0 to Geo.distanceMeters(pts[0], p)
        var bestAlong = 0.0
        var bestOff = Double.MAX_VALUE
        val cosLat = Math.cos(Math.toRadians(p.lat))
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            // Local flat projection; fine for segments a few hundred metres long.
            val ax = (a.lon - p.lon) * cosLat; val ay = a.lat - p.lat
            val bx = (b.lon - p.lon) * cosLat; val by = b.lat - p.lat
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val q = LatLon(a.lat + t * (b.lat - a.lat), a.lon + t * (b.lon - a.lon))
            val off = Geo.distanceMeters(p, q)
            if (off < bestOff) {
                bestOff = off
                bestAlong = cum[i] + t * (cum[i + 1] - cum[i])
            }
        }
        return bestAlong to bestOff
    }
}

/** Google encoded polyline (precision 5), used by Open Charge Map's along-route search. */
object EncodedPolyline {
    fun encode(points: List<LatLon>): String {
        val sb = StringBuilder()
        var lastLat = 0L
        var lastLon = 0L
        for (p in points) {
            val lat = Math.round(p.lat * 1e5)
            val lon = Math.round(p.lon * 1e5)
            put(sb, lat - lastLat)
            put(sb, lon - lastLon)
            lastLat = lat
            lastLon = lon
        }
        return sb.toString()
    }

    private fun put(sb: StringBuilder, value: Long) {
        var v = if (value < 0) (value shl 1).inv() else value shl 1
        while (v >= 0x20) {
            sb.append(((0x20 or (v and 0x1f).toInt()) + 63).toChar())
            v = v shr 5
        }
        sb.append((v + 63).toInt().toChar())
    }
}
