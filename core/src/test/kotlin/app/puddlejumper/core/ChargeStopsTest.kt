package app.puddlejumper.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChargeStopsTest {
    private val km = 1000.0
    private val start = LatLon(-37.0, 140.0)

    /** A straight leg heading due east, [lengthKm] long, with geometry every km. */
    private fun eastLeg(from: LatLon, lengthKm: Int): RouteLeg {
        val pts = (0..lengthKm).map { Geo.destination(from, 90.0, it * km) }
        return RouteLeg(lengthKm * km, 0.0, listOf(RouteStep("go", lengthKm * km, from, geometry = pts)))
    }

    private fun charger(id: String, alongKm: Double, offKm: Double = 0.0, kw: Double = 150.0,
                        status: ChargerStatus = ChargerStatus.OPERATIONAL): ChargingStation {
        val onRoute = Geo.destination(start, 90.0, alongKm * km)
        val loc = if (offKm == 0.0) onRoute else Geo.destination(onRoute, 0.0, offKm * km)
        return ChargingStation(id, "test", id, "", loc, null, status, ChargerSpeed.DC_FAST, kw,
            0, 0, 2, emptyList(), null, null, null)
    }

    @Test fun noStopsWhenLegFits() {
        val plan = ChargeStopPlanner.plan(listOf(eastLeg(start, 300)), listOf(charger("a", 150.0)), RangeSettings(400 * km))
        assertTrue(plan.stops.isEmpty())
        assertTrue(plan.unsolvedLegs.isEmpty())
    }

    @Test fun picksFurthestReachableCharger() {
        // 400 km range, 10% reserve -> 360 km budget. 600 km leg needs one stop.
        val chargers = listOf(charger("near", 100.0), charger("best", 340.0), charger("tooFar", 370.0))
        val plan = ChargeStopPlanner.plan(listOf(eastLeg(start, 600)), chargers, RangeSettings(400 * km))
        assertEquals(listOf("best"), plan.stops.map { it.station.id })
        assertEquals(340.0, plan.stops[0].alongMeters / km, 1.0)
        assertTrue(plan.unsolvedLegs.isEmpty())
    }

    @Test fun skipsBrokenAndOffRouteChargers() {
        val chargers = listOf(
            charger("down", 340.0, status = ChargerStatus.OUT_OF_SERVICE),
            charger("offRoute", 330.0, offKm = 20.0),
            charger("ok", 300.0),
        )
        val plan = ChargeStopPlanner.plan(listOf(eastLeg(start, 600)), chargers, RangeSettings(400 * km))
        assertEquals(listOf("ok"), plan.stops.map { it.station.id })
    }

    @Test fun prefersFiftyKwOverSlowFurtherOne() {
        val chargers = listOf(charger("slow", 340.0, kw = 25.0), charger("fast", 320.0, kw = 120.0))
        val plan = ChargeStopPlanner.plan(listOf(eastLeg(start, 600)), chargers, RangeSettings(400 * km))
        assertEquals(listOf("fast"), plan.stops.map { it.station.id })
    }

    @Test fun chainsSeveralStopsAndReportsGaps() {
        val chargers = listOf(charger("a", 300.0), charger("b", 600.0), charger("c", 900.0))
        val plan = ChargeStopPlanner.plan(listOf(eastLeg(start, 1000)), chargers, RangeSettings(400 * km))
        assertEquals(listOf("a", "b", "c"), plan.stops.map { it.station.id })

        val gap = ChargeStopPlanner.plan(listOf(eastLeg(start, 1000)), listOf(charger("a", 300.0)), RangeSettings(400 * km))
        assertEquals(listOf(0), gap.unsolvedLegs)
    }

    @Test fun insertsStopsInDrivingOrder() {
        val legs = listOf(eastLeg(start, 600), eastLeg(Geo.destination(start, 90.0, 600 * km), 100))
        val plan = ChargeStopPlan(
            listOf(ChargeStop(0, charger("y", 400.0), 400 * km, 0.0), ChargeStop(0, charger("x", 200.0), 200 * km, 0.0)),
            emptyList(),
        )
        assertEquals(listOf("A", "x", "y", "B", "C"), ChargeStopPlanner.insert(listOf("A", "B", "C"), plan) { it.id })
        assertEquals(2, legs.size)
    }

    @Test fun encodesPolylineLikeGoogle() {
        // Example from Google's polyline algorithm documentation.
        val pts = listOf(LatLon(38.5, -120.2), LatLon(40.7, -120.95), LatLon(43.252, -126.453))
        assertEquals("_p~iF~ps|U_ulLnnqC_mqNvxq`@", EncodedPolyline.encode(pts))
    }
}
