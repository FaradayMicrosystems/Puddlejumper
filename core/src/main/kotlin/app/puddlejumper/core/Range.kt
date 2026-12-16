package app.puddlejumper.core

/** The app shows distances in kilometres only. */
object Km {
    fun toMeters(km: Double) = km * 1000.0
    fun fromMeters(meters: Double) = meters / 1000.0
    fun format(meters: Double) = "%.0f km".format(fromMeters(meters))
}

/**
 * @param fullRangeMeters range on a 100% charge, set by the user.
 * @param reservePercent battery share the driver does not want to dip into.
 */
data class RangeSettings(
    val fullRangeMeters: Double,
    val reservePercent: Int = 10,
    val chargeToFullAtEachStop: Boolean = true,
) {
    init {
        require(fullRangeMeters > 0) { "fullRangeMeters must be positive" }
        require(reservePercent in 0..90) { "reservePercent must be 0..90" }
    }

    val reserveMeters: Double get() = fullRangeMeters * reservePercent / 100.0
}

data class LegReport(
    val legIndex: Int,
    val distanceMeters: Double,
    val departRangeMeters: Double,
    val arriveRangeMeters: Double,
    /** True when the driver arrives with at least the reserve left. */
    val reachable: Boolean,
)

object RangePlanner {
    /**
     * Range left on arrival at each stop. Starts on a full charge. When [RangeSettings.chargeToFullAtEachStop]
     * is false, range carries over between legs (pass-through waypoints), except at stops listed in
     * [chargeAtStops] (stop numbers from 0, e.g. charging stops the app added), where you charge to full.
     */
    fun plan(legDistancesMeters: List<Double>, settings: RangeSettings, chargeAtStops: Set<Int> = emptySet()): List<LegReport> {
        var range = settings.fullRangeMeters
        return legDistancesMeters.mapIndexed { i, leg ->
            if (i > 0 && (settings.chargeToFullAtEachStop || i in chargeAtStops)) range = settings.fullRangeMeters
            val depart = range
            range = depart - leg
            LegReport(i, leg, depart, range, range >= settings.reserveMeters)
        }
    }
}
