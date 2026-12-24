import SwiftUI

/// The member's own requests and offers, and what can be done with each.
struct MyPostsView: View {
    @State private var model: MyPosts
    @State private var confirmingClose = false
    @State private var confirmingDelete = false
    private let member: Member

    init(member: Member) {
        self.member = member
        _model = State(initialValue: MyPosts(posts: PostsAPI(api: member.api, did: member.did)) {
            try PublicGeography(directory: Bundle.main.resourceURL ?? Bundle.main.bundleURL)
        })
    }

    var body: some View {
        List {
            if model.notice != nil || model.busy || model.loadFailure != nil {
                Section {
                    if let notice = model.notice {
                        Text(PostCopy.notice(notice)).accessibilityIdentifier("posts.notice")
                    }
                    if model.busy { ProgressView("posts.loading").accessibilityIdentifier("posts.loading") }
                    if let code = model.loadFailure {
                        Text(PostCopy.failure(code)).accessibilityIdentifier("posts.error")
                    }
                }
            }
            if let open = model.open, let edit = model.edit {
                editor(open, edit)
            } else {
                Section {
                    Button("posts.refresh") { model.reload() }
                        .disabled(model.busy)
                        .accessibilityIdentifier("posts.refresh")
                }
                if let open = model.open {
                    detail(open)
                } else if let list = model.list {
                    rows(list)
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("posts.title"))
        .navigationBarTitleDisplayMode(.inline)
        // An open post goes back to the list, not to the Account tab.
        .navigationBarBackButtonHidden(model.open != nil)
        .toolbar {
            if model.open != nil {
                ToolbarItem(placement: .topBarLeading) {
                    Button { model.show(nil) } label: { Label("posts.back", systemImage: "chevron.backward") }
                        .disabled(model.busy)
                        .accessibilityIdentifier("posts.back")
                }
            }
        }
        .coveredInAppSwitcher(typed: false)
        // An edit that was open stays.
        .task { if model.edit == nil { model.reload() } }
        .alert("posts.closeQuestion", isPresented: $confirmingClose) {
            Button("posts.close") { model.close() }
            Button("posts.keepOpen", role: .cancel) {}
        } message: {
            Text("posts.closeHelp")
        }
        .alert("posts.deleteQuestion", isPresented: $confirmingDelete) {
            Button("posts.delete", role: .destructive) { model.delete() }
            Button("posts.deleteCancel", role: .cancel) {}
        } message: {
            Text("posts.deleteExplained")
        }
    }

    @ViewBuilder private func rows(_ list: PublicationPage) -> some View {
        Section {
            if list.requests.isEmpty { Text("posts.empty").accessibilityIdentifier("posts.empty") }
            ForEach(list.requests, id: \.uri) { row in
                Button { model.show(row) } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(row.title).font(.headline)
                        status(row)
                    }
                    .foregroundStyle(Color.primary)
                }
                .disabled(model.busy)
                .accessibilityIdentifier("posts.row")
            }
        }
        if list.page > 1 || list.hasNextPage {
            Section {
                if list.page > 1 {
                    Button("posts.previous") { model.show(page: list.page - 1) }
                        .accessibilityIdentifier("posts.previous")
                }
                if list.hasNextPage {
                    Button("posts.next") { model.show(page: list.page + 1) }
                        .accessibilityIdentifier("posts.next")
                }
            }
            .disabled(model.busy)
        }
    }

    @ViewBuilder private func status(_ row: PublicationPage.Request) -> some View {
        Text(PostCopy.kind(row.postType))
        Text(PostCopy.status(row.status))
        Text(PostCopy.publication(row.publicationState)).font(.footnote)
    }

    @ViewBuilder private func detail(_ open: MyPosts.Open) -> some View {
        Section {
            Text(open.post?.record.title ?? open.row.title).font(.title2).accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("posts.detailTitle")
            VStack(alignment: .leading) { status(open.row) }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("posts.status")
            if let post = open.post {
                Text(post.record.description)
                Text("posts.area \(post.area)").accessibilityIdentifier("posts.area")
            }
        }
        Section {
            let title: LocalizedStringKey = open.row.postType == "offer" ? "offers.reviewAsks" : "offers.review"
            NavigationLink(title) { PostOffersView(member: member, uri: open.row.uri) }
                .disabled(model.busy)
                .accessibilityIdentifier("posts.offers")
            NavigationLink("attachments.title") {
                PrivateFilesView(member: member, purpose: .post(open.row.uri), canAdd: open.canAddFiles)
            }
            .disabled(model.busy)
            .accessibilityIdentifier("posts.files")
        }
        if let post = open.post, let lifecycle = open.lifecycle {
            let needsSync = lifecycle.needsSync(post), canClose = lifecycle.canClose(post)
            if needsSync || !post.closed || canClose {
                Section {
                    if needsSync {
                        if model.notice != .publicPending {
                            Text("posts.publicPending").accessibilityIdentifier("posts.syncNeeded")
                        }
                        Button("posts.sync") { model.sync() }.accessibilityIdentifier("posts.sync")
                    }
                    if !post.closed {
                        if post.draft != nil {
                            Button("posts.edit") { model.startEdit() }.accessibilityIdentifier("posts.edit")
                        } else {
                            Text("posts.editUnknown").accessibilityIdentifier("posts.editUnknown")
                        }
                    }
                    if canClose {
                        Button("posts.close") { confirmingClose = true }.accessibilityIdentifier("posts.close")
                    }
                } footer: {
                    if canClose { Text("posts.closeHelp") }
                }
                .disabled(model.busy)
            }
            Section {
                Button("posts.delete", role: .destructive) { confirmingDelete = true }
                    .disabled(model.busy)
                    .accessibilityIdentifier("posts.delete")
            }
        }
    }

    @ViewBuilder private func editor(_ open: MyPosts.Open, _ edit: MyPosts.Edit) -> some View {
        Section {
            Text("posts.editAbout")
            if let post = open.post, post.countyId != nil {
                Text("posts.editCounty \(post.area)").accessibilityIdentifier("posts.county")
            }
        }
        PostFields(draft: Binding { model.edit?.draft ?? edit.draft } set: { model.change($0) }, area: edit.area)
            .disabled(model.busy)
        Section {
            if !edit.issues.isEmpty { PostIssues(issues: edit.issues).accessibilityIdentifier("posting.result") }
            if let refusal = edit.refusal {
                Text(PostCopy.refusal(refusal)).foregroundStyle(.red).accessibilityIdentifier("posting.refusal")
            }
            Button("posts.save") { model.saveEdit() }.accessibilityIdentifier("posts.save")
            Button("posts.cancelEdit") { model.cancelEdit() }.accessibilityIdentifier("posts.cancelEdit")
        }
        .disabled(model.busy)
    }
}
