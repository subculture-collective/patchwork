package org.example.patchwork.shell.discovery

/** The same lists the web app offers. `resourceServices` and `resourcePrograms` mirror packages/shared. */
val resourceServices = listOf("food", "housing", "health", "legal", "clothing", "hygiene", "benefits", "transport",
    "disability", "employment", "youth", "reentry", "community")
val resourcePrograms = listOf("wic", "snap", "tanf", "medicaid", "social-security", "va-benefits", "vet-center",
    "public-housing", "housing-vouchers", "housing-counseling")
val directoryCategories = listOf("food-bank", "shelter", "clinic", "legal-aid", "hotline", "library", "other")
val aidCategories = listOf("food", "shelter", "medical", "transport", "childcare", "other")

/** How far a ZIP or position search reaches. The default is the web app's. */
val distanceChoicesKm = listOf(5, 10, 20, 50, 100, 250)
const val DEFAULT_DISTANCE_KM = 20

/** Requests and offers start on open ones, as the web app's do. */
fun defaultQuery(kind: DiscoveryKind) = DiscoveryQuery(kind, status = if (kind.isPosts) "open" else "")

/** One filter the person can see and take off. The words and the area have their own fields. */
enum class DiscoveryFilter { TYPE, CATEGORY, SERVICE, PROGRAM, LIBRARIES, DISTANCE, URGENCY, AGE, STATUS, DATASET }

fun DiscoveryQuery.activeFilters(): List<DiscoveryFilter> = DiscoveryFilter.entries.filter {
    when (it) {
        DiscoveryFilter.TYPE -> kind.postType != null
        DiscoveryFilter.CATEGORY -> category.isNotEmpty()
        DiscoveryFilter.SERVICE -> service.isNotEmpty()
        DiscoveryFilter.PROGRAM -> program.isNotEmpty()
        DiscoveryFilter.LIBRARIES -> includeLibraries
        DiscoveryFilter.DISTANCE -> radiusKm > 0
        DiscoveryFilter.URGENCY -> urgency > 0
        DiscoveryFilter.AGE -> maxAgeHours > 0
        DiscoveryFilter.STATUS -> status.isNotEmpty()
        DiscoveryFilter.DATASET -> dataset != "all"
    }
}

fun DiscoveryQuery.without(filter: DiscoveryFilter): DiscoveryQuery = when (filter) {
    DiscoveryFilter.TYPE -> copy(kind = DiscoveryKind.POSTS)
    DiscoveryFilter.CATEGORY -> copy(category = "")
    DiscoveryFilter.SERVICE -> copy(service = "")
    DiscoveryFilter.PROGRAM -> copy(program = "")
    DiscoveryFilter.LIBRARIES -> copy(includeLibraries = false)
    DiscoveryFilter.DISTANCE -> copy(radiusKm = 0)
    DiscoveryFilter.URGENCY -> copy(urgency = 0)
    DiscoveryFilter.AGE -> copy(maxAgeHours = 0)
    DiscoveryFilter.STATUS -> copy(status = "")
    DiscoveryFilter.DATASET -> copy(dataset = "all")
}.copy(page = 1)

/** Takes every filter off. As on the web, the resources reset also empties the words; the feed's keeps them. */
fun DiscoveryQuery.cleared(): DiscoveryQuery = activeFilters().fold(copy(page = 1)) { query, filter -> query.without(filter) }
    .let { if (it.kind == DiscoveryKind.RESOURCES) it.copy(search = "") else it }
