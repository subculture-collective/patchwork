import SwiftUI

/// Catalog keys for what posting shows. A value the app does not know is named as unknown, never shown
/// as a known one.
enum PostCopy {
    static func issue(_ issue: PostingIssue) -> LocalizedStringKey {
        switch issue {
        case .title: "posting.issueTitle"
        case .details: "posting.issueDescription"
        case .location: "posting.issueLocation"
        case .unsupportedZIP: "posting.issueZip"
        case .timeOrder: "posting.issueTime"
        }
    }

    static func refusal(_ refusal: PostRefusal) -> LocalizedStringKey {
        switch refusal {
        case .area: "posting.refusedArea"
        case .privateDetails: "posting.refusedPrivate"
        case .emergency: "posting.refusedEmergency"
        case .tooLong: "posting.refusedLong"
        case .review: "posting.refusedReview"
        case .invalid: "posting.refusedInvalid"
        case .safetyUnavailable: "posting.safetyUnavailable"
        case .unsaved: "posting.publishUnsaved"
        case .other(let code): failure(code)
        }
    }

    static func failure(_ code: String) -> LocalizedStringKey {
        switch code {
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        default: "member.failed"
        }
    }

    static func notice(_ notice: MyPosts.Notice) -> LocalizedStringKey {
        switch notice {
        case .saved: "posts.saved"
        case .closed: "posts.closed"
        case .deleted: "posts.deleted"
        case .gone: "posts.gone"
        case .unconfirmed: "posts.unconfirmed"
        case .changedElsewhere: "posts.changedElsewhere"
        case .cannotClose: "posts.cannotClose"
        case .activeHelpers: "posts.activeHelpers"
        case .forbidden: "posts.forbidden"
        case .publicPending: "posts.publicPending"
        case .failed(let code): failure(code)
        }
    }

    static func kind(_ postType: String) -> LocalizedStringKey {
        switch postType {
        case "request": "posts.request"
        case "offer": "posts.offer"
        default: "discovery.typeUnknown"
        }
    }

    static func status(_ value: String) -> LocalizedStringKey {
        switch value {
        case "triaged": "posts.statusTriaged"
        case "assigned": "posts.statusAssigned"
        case "in_progress": "status.inProgress"
        case "archived": "status.closed"
        default: LocalizedStringKey(DiscoveryCopy.status(value))
        }
    }

    /// Whether the public list shows the post as it is now.
    static func publication(_ state: PublicationPage.Request.State) -> LocalizedStringKey {
        switch state {
        case .projected: "posts.projected"
        case .indexing: "posts.indexing"
        case .syncPending: "posts.syncPending"
        case .failed: "posts.syncFailed"
        case .conflict: "posts.syncConflict"
        case .unknown: "posts.publicationUnknown"
        }
    }
}
