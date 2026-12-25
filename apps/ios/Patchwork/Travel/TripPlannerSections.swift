import SwiftUI

/// The web planner's form and results, on a listing with a published address. Only its plan button reads
/// the phone's position or sends anything.
struct TripPlannerSections: View {
    @Bindable var planner: TripPlanner
    let uri: String
    let address: ListingAddress
    /// Opens that address in the phone's map app.
    let directions: URL
    @Environment(\.locale) private var locale
    @Environment(\.calendar) private var calendar
    @Environment(\.openURL) private var openURL
    // Not private: that would make the memberwise initializer private too.
    /// No app on this phone could open the directions.
    @State var unopened = false

    var body: some View {
        // The server plans trips in one area only, so elsewhere the position is not asked for.
        if CoveredArea.covers(latitude: address.latitude, longitude: address.longitude) {
            form
            trips
        } else {
            Section {
                heading
                problem(.outsideArea)
            }
        }
    }

    private var heading: some View {
        Text("travel.title").font(.headline).accessibilityAddTraits(.isHeader)
    }

    private var form: some View {
        Section {
            heading
            Text("travel.privacy")
            Text("travel.zone").font(.footnote)
            Group {
                Picker("travel.mode", selection: $planner.choices.walkOnly) {
                    Text("travel.transit").tag(false)
                    Text("travel.walk").tag(true)
                }
                .accessibilityIdentifier("travel.mode")
                Toggle("travel.arriveBy", isOn: $planner.choices.arriveBy)
                    .accessibilityIdentifier("travel.arriveBy")
                DatePicker(selection: $planner.choices.time) {
                    Text(planner.choices.arriveBy ? "travel.arriveAt" : "travel.departAt")
                }
                .environment(\.timeZone, travelZone)
                .environment(\.calendar, travelCalendar)
                .accessibilityIdentifier("travel.time")
                Toggle("travel.wheelchair", isOn: $planner.choices.wheelchair)
                    .accessibilityIdentifier("travel.wheelchair")
                Button { planner.plan(to: uri) } label: { Text(planLabel) }
                    .accessibilityIdentifier("travel.plan")
                    // VoiceOver would not otherwise notice lines that appear further down the list.
                    .onChange(of: planner.problem) { _, problem in
                        if let problem { announce(problem.copy) }
                    }
                    .onChange(of: planner.trips) { _, trips in
                        if !trips.isEmpty { announce("travel.options") }
                    }
            }
            .disabled(planner.step != .idle)
            if let found = planner.problem { problem(found) }
        }
    }

    @ViewBuilder private var trips: some View {
        ForEach(Array(planner.trips.enumerated()), id: \.offset) { index, trip in
            Section {
                if index == 0 {
                    Text("travel.options").font(.headline).accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier("travel.options")
                }
                Text("travel.option \(index + 1)").bold().accessibilityAddTraits(.isHeader)
                Text("travel.summary \(clock(trip.start)) \(clock(trip.end)) \(minutes(trip.durationSeconds))")
                    .accessibilityIdentifier("travel.trip.\(index)")
                ForEach(Array(trip.legs.enumerated()), id: \.offset) { step, leg in
                    Text(verbatim: line(leg)).accessibilityIdentifier("travel.leg.\(index).\(step)")
                }
            }
        }
    }

    /// Why there is no trip, with the way that still works.
    @ViewBuilder private func problem(_ problem: TripProblem) -> some View {
        Text(LocalizedStringKey(problem.copy)).accessibilityIdentifier("travel.problem")
        if case .location(let location) = problem, location.canChangeInSettings {
            Button("filters.openSettings") {
                if let settings = URL(string: UIApplication.openSettingsURLString) { openURL(settings) }
            }
            .accessibilityIdentifier("travel.openSettings")
        }
        Button("travel.directions") { openURL(directions) { accepted in unopened = !accepted } }
            .accessibilityIdentifier("travel.directions")
        if unopened { Text("listing.unopened \(address.street)").textSelection(.enabled) }
    }

    private var planLabel: LocalizedStringKey {
        switch planner.step {
        case .idle: "travel.useLocation"
        case .locating: "travel.locating"
        case .planning: "travel.planning"
        }
    }

    private var travelCalendar: Calendar {
        var calendar = calendar
        calendar.timeZone = travelZone
        return calendar
    }

    private func text(_ copy: String.LocalizationValue) -> String {
        String(localized: LocalizedStringResource(copy, locale: locale))
    }

    private func announce(_ key: String) {
        AccessibilityNotification.Announcement(text(String.LocalizationValue(key))).post()
    }

    private func clock(_ time: Date) -> String {
        time.formatted(Date.FormatStyle(date: .omitted, time: .shortened, locale: locale, timeZone: travelZone))
    }

    private func minutes(_ seconds: Int) -> Int { Int((Double(seconds) / 60).rounded()) }

    private func line(_ leg: TripLeg) -> String {
        let mode = switch leg.mode {
        case "WALK": text("travel.modeWalk")
        case "BUS": text("travel.modeBus")
        case "SUBWAY": text("travel.modeSubway")
        case "RAIL": text("travel.modeRail")
        case "TRAM": text("travel.modeTram")
        case "FERRY": text("travel.modeFerry")
        default: text("travel.modeOther")
        }
        return [clock(leg.start), leg.route.isEmpty ? mode : "\(mode) \(leg.route)",
                text("travel.minutes \(minutes(leg.durationSeconds))"), text("travel.fromTo \(leg.from) \(leg.to)")]
            .joined(separator: " · ")
    }
}
