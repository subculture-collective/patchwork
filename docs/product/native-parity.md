# Web features in the native apps

The owner asked on 2026-12-23 for iOS and Android apps with full parity to the
web app. Parity means that anything a person can do on a Patchwork web page
they can also do in both apps. The screens do not have to look the same.

This table is the record of that. `apps/web/src/app/native-parity.test.ts`
fails when a web page or an API path has no row here, so a new web feature
needs a decision about the apps in the same pull request. API paths come from
[command ownership](../architecture/command-ownership.md).

Each app column holds one of these:

- `#123`: planned, and the issue that builds it. Some of its code may exist.
- `done: Screen, Test`: merged, with the source file and the test that covers it.
- `web`: stays on the web. The last column says why.

A page or path can have more than one row. The apps are complete only when no
issue numbers are left. [#499](https://github.com/subculture-collective/patchwork/issues/499)
and [#500](https://github.com/subculture-collective/patchwork/issues/500)
check that on real phones before a store release.

| Feature | Web pages | API paths | iOS | Android | Notes |
| --- | --- | --- | --- | --- | --- |
| **Finding help** | | | | | |
| Browse requests, offers, places, volunteers and organizations | /feed /resources /volunteer /organizations | /query/feed /query/directory /query/directory-resource /query/volunteers /organizations | done: BrowseView.swift, DiscoveryJourneyTests.swift | done: DiscoveryPanel.kt, DiscoveryJourneyTest.kt | Works offline from a 24-hour cache |
| Filter and search near a ZIP or the phone's position | /feed /resources /map | /query/feed /query/directory | done: DiscoveryFilterSection.swift, FilterJourneyTests.swift | done: DiscoveryPanel.kt, FilterJourneyTest.kt | |
| Map of requests and offers | /map | /query/map | done: RequestMapSections.swift, RequestMapJourneyTests.swift | done: RequestMapPanel.kt, MapJourneyTest.kt | Both apps count all areas and have no "search this area" button. A county shows its ZIPs, and "Search around" it is a radius search |
| Map of places | /map /resources | /query/resource-map | done: PlaceMapSections.swift, PlaceMapJourneyTests.swift | done: PlaceMapPanel.kt, PlaceMapJourneyTest.kt | Both apps start with the whole country or the searched ZIP or county. The phone's position is not sent or drawn; the web sends an approximate one |
| Home screen: nearby help and crisis lines | / | /query/feed /query/directory | done: HomeView.swift, HomeJourneyTests.swift | done: HomePanel.kt, HomeJourneyTest.kt | Both apps link to the map of places instead of showing it |
| Terms, privacy, guidelines and support contact | /legal/terms /legal/privacy /legal/community-guidelines | — | done: HomeView.swift, HomeJourneyTests.swift | done: HomePanel.kt, HomeJourneyTest.kt | Both open the web pages in the browser and the contact in the mail app |
| Full listing with contact, directions, share and print | /places /resources | /query/directory-resource | done: ResourceListingView.swift, ListingJourneyTests.swift | done: ListingPanel.kt, ListingJourneyTest.kt | "Ask the community for help": ListingPanel.kt on Android (#267), AskNeighbors.swift on iOS (#265) |
| Service details and eligibility check | /places /resources | /query/directory-resource | done: ServiceDetailsSections.swift, ServiceDetailsJourneyTests.swift | done: ServiceDetails.kt, ServiceDetailsJourneyTest.kt | Both apps also name the next opening and each part's confirmation date |
| Saved listings, saved searches and daily alerts | /resources | /account/saved-discovery /account/saved-discovery/alerts | done: SavedView.swift, SavedJourneyTests.swift | done: SavedPanel.kt, SavedJourneyTest.kt | Android saves searches for places only, as the web does; a search near the phone keeps a point rounded to about 1 km |
| Report a wrong listing and follow the report | /resources /places | /resource-corrections /resource-corrections/status /resource-corrections/respond | done: CorrectionsViews.swift, CorrectionsJourneyTests.swift | done: CorrectionsPanel.kt, CorrectionsJourneyTest.kt | Both apps also list a member's own reports, which the web page does not |
| Travel planner | /resources /places | /travel/plan | done: TripPlannerSections.swift, TravelJourneyTests.swift | done: TravelPanel.kt, TravelJourneyTest.kt | Both apps start from the approximate position (about 1 km), take and show Chicago time, name each leg's start time and name known modes in the chosen language |
| Provider confirms a listing from a link | /confirm-listing | /resource-corrections/links/open /resource-corrections/links/answer | web | web | The provider has no account and no app, and opens the link once |
| **Requests and offers** | | | | | |
| Write, edit and close a post | /posting /requests/mine | /at/aid-posts /at/aid-posts/close /at/aid-posts/status/reconcile /account/requests | done: MyPostsView.swift, PostsJourneyTests.swift | done: MyPostsPanel.kt, PostsJourneyTest.kt | Drafts: #263 on Android, #262 on iOS. Writing and publishing: PostingPanel.kt (PostingJourneyTest.kt) and PostingView.swift (PostingJourneyTests.swift). Private files are added after publishing: AttachmentsPanel.kt on Android, PrivateFilesView.swift on iOS |
| Open a request, respond, decide offers and pickups | /requests/view /feed | /query/aid-post /aid/post/lifecycle /aid/post/transition /aid/post/assign /aid/post/accept /aid/post/decline /aid/post/handoff /coordination/offers /coordination/offer-decisions /coordination/pickups | done: PostOffersView.swift, OffersJourneyTests.swift | done: OffersPanel.kt, OffersJourneyTest.kt | Android closes a post in MyPostsPanel.kt and iOS in MyPostsView.swift. The owner's other status buttons (/aid/post/transition) are on the web only |
| Suggested helpers | /feed /volunteer | /coordination/matches | done: PostOffersView.swift, OffersJourneyTests.swift | done: OffersPanel.kt, OffersJourneyTest.kt | No route sends a request to a suggested volunteer, so no client can ask one directly |
| Volunteer profile | /volunteer | /at/volunteer-profile | done: VolunteerProfileView.swift, ProfileJourneyTests.swift | done: VolunteerProfilePanel.kt, ProfileJourneyTest.kt | |
| Inbox and accepted connections | /inbox | /inbox /inbox/read /coordination/mine /coordination/connections /identity/handles | done: InboxView.swift, InboxJourneyTests.swift | done: InboxPanel.kt, InboxJourneyTest.kt | Both apps answer and decide offers on their offers screens |
| Agree on a time | /scheduling | /coordination/windows /coordination/window-decisions | done: SchedulingSection.swift, SchedulingJourneyTests.swift | done: SchedulingPanel.kt, SchedulingJourneyTest.kt | On both phones it is part of the accepted connection in the inbox |
| Outcomes and feedback | /inbox | /outcomes /outcomes/mine | done: OutcomeSections.swift, OutcomesJourneyTests.swift | done: OutcomePanel.kt, OutcomesJourneyTest.kt | Both apps also show the member what they recorded; the web page only says that it is recorded |
| Exchange exact location | /inbox | /location/session /location/consent /location/signal /location/revoke | #286 | done: LocationPanel.kt, LocationJourneyTest.kt | iOS has the consent, the encrypted connection and its end (#285), but it neither sends nor shows a position; that is #286. No relay is configured, so both apps say that sharing is not available and nobody can use it yet. Android sends a position at most every 10 seconds after a separate press, where the website sends one for each press. Real phones and the privacy and security review are #290 and #310 |
| **Chat and groups** | | | | | |
| Chat with an accepted connection | /chat | /chat/conversations /chat/messages /chat/read /chat/messages/redactions /chat/reports | done: ChatScreen.swift, ChatJourneyTests.swift | done: ChatPanel.kt, ChatJourneyTest.kt | |
| Join and leave groups | /groups | /groups /groups/details /groups/join-requests /groups/join-decisions /groups/invitation-responses /groups/departures | done: GroupsView.swift, GroupsJourneyTests.swift | done: GroupsPanel.kt, GroupsJourneyTest.kt | |
| Manage members, invitations and ownership | /groups | /groups/invitations /groups/invitation-revocations /groups/join-decisions /groups/member-removals /groups/role-changes /groups/ownership-transfers /identity/resolve | done: GroupAdminView.swift, GroupAdminJourneyTests.swift | done: GroupAdmin.kt, GroupAdminJourneyTest.kt | |
| Create groups, rooms and linked requests | /groups | /groups /groups/rooms /groups/room-closures /groups/closures /groups/linkable-requests | done: GroupAdminView.swift, GroupRoomsJourneyTests.swift | done: GroupRooms.kt, GroupRoomsJourneyTest.kt | |
| Group and join-request chat | /groups /chat | /chat/conversations /chat/messages | done: ChatScreen.swift, GroupChatJourneyTests.swift | done: ChatPanel.kt, GroupChatJourneyTest.kt | |
| **Account and safety** | | | | | |
| Sign in and accept the policies | /login /auth/callback | /auth/native/start /auth/native/exchange /auth/session /auth/refresh /account/onboarding /account/consent | done: AuthSections.swift, AuthJourneyTests.swift | done: AuthPanel.kt, AuthJourneyTest.kt | |
| Create an account | /signup | /auth/signup | done: SignupView.swift, SignupJourneyTests.swift | done: SignupPanel.kt, SignupJourneyTest.kt | An invitation link is pasted into the form. Links open on the web |
| Preferences | /settings | /account/preferences | done: PreferencesView.swift, ProfileJourneyTests.swift | done: PreferencesPanel.kt, ProfileJourneyTest.kt | |
| English and Spanish | — | — | done: SettingsView.swift, LocalizationTests.swift | done: MainActivity.kt, LocalizationTest.kt | |
| Export, deactivate and delete an account | /settings /account/delete | /account/export /account/deactivate /account/delete | done: AccountPrivacyView.swift, AccountPrivacyJourneyTests.swift | done: AccountPrivacyPanel.kt, AccountPrivacyJourneyTest.kt | |
| Notification list, channels and email | /notifications | /notifications /notifications/read /notifications/read-all /notifications/archive /notifications/channels /notifications/email /notifications/email/confirm | #300 | #301 | |
| Push notifications | /notifications | /notifications/push /notifications/installations | #300 | #301 | Browsers use the first path. The apps register phones on the second (#291). Sending: #294 and #295 |
| Report, block and restricted states | /feed /settings | /reports /blocks /status /maintenance | done: SafetyView.swift, SafetyJourneyTests.swift | done: SafetyPanel.kt, SafetyJourneyTest.kt | The server has no route to list blocks or undo one, so the web and the apps offer neither. The apps say so (#577). A person is reported through a post, a profile or a chat message, not as an account |
| Private files | /chat /verification | /attachments /attachments/uploads /attachments/uploads/:attachmentId /attachments/:attachmentId /attachments/access /attachments/content/:attachmentId | done: PrivateFilesView.swift, AttachmentsJourneyTests.swift | done: AttachmentsPanel.kt, AttachmentsJourneyTest.kt | Files of the member's own posts, and on iOS the verification evidence with the camera (#479). On Android that evidence is in VerificationPanel.kt. Chat: #277 |
| **Organizations** | | | | | |
| Create organizations and manage members | /organizations | /organizations /organizations/profile /organizations/mine /organizations/audit /organizations/invitations /organizations/members /organizations/members/role /organization-invitations /organization-invitations/accept | done: OrganizationsView.swift, OrganizationsJourneyTests.swift | done: OrganizationsPanel.kt, OrganizationsJourneyTest.kt | The web shows no audit or invitation list and offers no way to leave, so neither app has these |
| Claim listings and reconfirm them | /organizations /resources | /organizations/resource-claims /organizations/stewardships /organizations/stewardships/reconfirm /organizations/resources | done: StewardshipView.swift, StewardshipJourneyTests.swift | done: StewardshipPanel.kt, StewardshipJourneyTest.kt | The apps show a person only the claims they submitted; reviewers decide claims in Listing review. iOS does not show the evidence again once it is sent |
| Edit a listing | /organizations | /organizations/public-resource | done: ListingEditorView.swift, ListingEditorJourneyTests.swift | done: ListingEditorPanel.kt, ListingEditorJourneyTest.kt | Android opens the editor from the listing page and from an approved claim. Like the web, it has no address field |
| Add and manage your own directory listings | /resources | /at/directory-resources | #210 | #210 | No app issue covers this yet |
| Edit service details | /organizations | /organizations/public-resource | done: ServiceFormView.swift, ServiceEditorJourneyTests.swift | done: ServiceEditor.kt, ServiceEditorJourneyTest.kt | Both apps edit them in the listing editor, one value per line in lists, and keep what they cannot show |
| Apply for verification and appeal | /verification | /verification/mine /verification/applications /verification/appeals /verification/exact-address/requests | done: VerificationView.swift, VerificationJourneyTests.swift | done: VerificationPanel.kt, VerificationJourneyTest.kt | Both apps also show the answer to an appeal and to an address request. The server does not tell an applicant why an application was decided as it was |
| **Giving** | | | | | |
| Ways to give, gift history and recognition | /support | /support/tiers /support/recipients /support/badges /support/supporters /account/support /account/support/recognition | #481 | #482 | Store rules: #461 |
| Start a payment, manage billing and set up donations | /support /support/thanks /support/cancelled /organizations | /support/checkout /support/portal /organizations/payments /organizations/payments/onboarding | #481 | #482 | The apps start it; the payment page opens in the phone's browser |
| **Moderation and administration** | | | | | |
| Safety queue, audit trail and shutdown | /moderation | /moderation/queue /moderation/state /moderation/audit /moderation/policy/apply /maintenance/declare /maintenance/resume | done: ModerationView.swift, ModerationJourneyTests.swift | done: ModerationPanel.kt, ModerationJourneyTest.kt | Both apps ask for the phone's unlock and a confirmation, and a decision is refused when the case changed after it was opened. The web has none of these. The pause is one switch for all of Patchwork |
| Decide verification, files and exact addresses | /verification /moderation | /verification/review /verification/decisions /verification/appeal-decisions /verification/exact-address/review /verification/exact-address/decisions /attachments/review | done: EvidenceCaseView.swift, EvidenceReviewJourneyTests.swift | #492 | |
| Decide corrections, claims and service details | /moderation /resources /organizations | /resource-corrections/review /organizations/resource-claims/decision /admin/source-refresh/directory-evidence /admin/source-refresh/directory-evidence/services /admin/source-refresh/directory-evidence/decisions | done: ReviewItemView.swift, ListingReviewJourneyTests.swift | done: ListingReviewPanel.kt, ListingReviewJourneyTest.kt | Both apps decide one fact at a time, without the web button that accepts several; every decision asks for a confirmation and the phone unlock |
| Decide changes from public sources | /moderation | /admin/source-refresh/candidates /admin/source-refresh/candidates/apply-contact /admin/source-refresh/candidates/dismiss | done: SourceReviewView.swift, SourceReviewJourneyTests.swift | #496 | |
| Invitations, provider links and payment recipients | /admin/invites /moderation /resources | /admin/signup-invitations /admin/signup-invitations/revoke /resource-corrections/links /resource-corrections/links/revoke /moderation/payment-recipients /moderation/payment-recipients/suspend /moderation/payment-recipients/restore | #497 | #498 | |
| **Not used by people** | | | | | |
| Browser sign-in redirects | — | /oauth/login /oauth/callback /oauth/client-metadata.json | web | web | The apps use the native sign-in paths above |
| Pages for search engines | — | /pages/place /pages/sitemap-places | web | web | Read by crawlers |
| Provider callbacks | — | /internal/notifications/provider-feedback /internal/payments/stripe/webhook /internal/payments/stripe/connect-webhook | web | web | Called by other servers |
| Health and monitoring | — | /health /health/ready /metrics /contracts | web | web | Called by monitoring and tests |
