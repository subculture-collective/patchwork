package org.example.patchwork.shell.discovery

/** A point to measure from. It never prints its coordinates, so it cannot reach a log by accident. */
class GeoPoint(val latitude: Double, val longitude: Double) {
    override fun toString() = "GeoPoint"

    companion object {
        /** The web app's rounding: two decimals, about 1 km. Nothing finer is kept or sent. */
        fun coarse(latitude: Double, longitude: Double) =
            GeoPoint(Math.round(latitude * 100) / 100.0, Math.round(longitude * 100) / 100.0)
    }
}

/** Why the phone's position could not be used. ZIP search works after every one of them. */
enum class LocationProblem { DENIED, BLOCKED, OFF, UNAVAILABLE, TIMEOUT, AIRPLANE }

class LocationFailure(val problem: LocationProblem) : Exception(problem.name)

/** Great-circle distance, with the same radius and formula as the web app. */
fun kilometersBetween(from: GeoPoint, latitude: Double, longitude: Double): Double {
    val half = { degrees: Double -> Math.sin(Math.toRadians(degrees) / 2) }
    val h = half(latitude - from.latitude).let { it * it } + Math.cos(Math.toRadians(from.latitude)) *
        Math.cos(Math.toRadians(latitude)) * half(longitude - from.longitude).let { it * it }
    return 2 * 6371.0 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h))
}
