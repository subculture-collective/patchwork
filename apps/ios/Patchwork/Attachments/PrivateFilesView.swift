import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// The member's private files for one purpose: what is there, adding one, opening and deleting. The
/// pickers are the system's own, so the app asks for no access to photos or files. Evidence can also
/// be photographed, and only then does the app ask for the camera.
struct PrivateFilesView: View {
    @State private var model: PrivateFiles
    @State private var photo: PhotosPickerItem?
    @State private var choosingFile = false
    @State private var deleting: Attachment?
    @State private var takingPhoto = false
    @State private var cameraProblem: CameraProblem?
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL

    init(member: Member, purpose: FilePurpose, canAdd: Bool = true) {
        _model = State(initialValue: PrivateFiles(api: AttachmentsAPI(api: member.api), purpose: purpose, canAdd: canAdd))
    }

    private var evidence: Bool { model.purpose == .evidence }

    var body: some View {
        List {
            Section {
                if evidence {
                    Text("verification.filesHelp")
                    Text("verification.filesRemoval").font(.footnote)
                } else {
                    Text("attachments.help")
                    Text("attachments.removedWithPost").font(.footnote)
                }
                if let notice = model.notice {
                    Text(FileCopy.notice(notice)).accessibilityIdentifier("attachments.notice")
                }
                if let code = model.loadFailure {
                    Text(FileCopy.failure(code)).accessibilityIdentifier("attachments.error")
                }
                if model.busy && model.choice?.step != .sending {
                    let waiting: LocalizedStringKey = model.reading ? "attachments.reading" : "attachments.loading"
                    ProgressView(waiting)
                }
                Button("attachments.refresh") { model.reload() }
                    .disabled(model.busy)
                    .accessibilityIdentifier("attachments.refresh")
            }
            if let choice = model.choice {
                chosen(choice)
            } else if model.canAdd && model.list != nil {
                adding
            }
            if let list = model.list {
                if list.isEmpty {
                    let empty: LocalizedStringKey = evidence ? "verification.filesEmpty" : "attachments.empty"
                    Section { Text(empty).accessibilityIdentifier("attachments.empty") }
                }
                ForEach(list) { row($0) }
            }
        }
        .navigationTitle(Text(evidence ? "verification.files" : "attachments.title"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
        // Once: coming back from the camera keeps what it said.
        .task { if model.list == nil { model.reload() } }
        .onDisappear { PickerCopies.delete() }
        .onChange(of: photo) { _, item in
            guard let item else { return }
            photo = nil
            model.choose {
                defer { PickerCopies.delete() }
                guard let data = try await item.loadTransferable(type: Data.self) else { throw FileProblem.unreadable }
                return try PickedFile.checked(data)
            }
        }
        .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.pdf, .jpeg, .png, .gif, .webP]) { result in
            if let url = try? result.get() { choose(url) }
        }
        .sheet(item: Binding { model.shown } set: { model.shown = $0 }) { OpenFileView(file: $0) }
        .fullScreenCover(isPresented: $takingPhoto) {
            CameraPicker { image in
                if let image { model.choose { try CameraPhoto.file(from: image) } }
                takingPhoto = false
            }
            .ignoresSafeArea()
            // The picture that was just taken stays out of the app switcher.
            .coveredInAppSwitcher()
        }
        // The alert names the file, so it does not stay for the app switcher's picture.
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { deleting = nil }
        }
        .alert("attachments.deleteQuestion", isPresented: Binding { deleting != nil } set: { if !$0 { deleting = nil } },
               presenting: deleting) { file in
            Button("attachments.deleteConfirm", role: .destructive) { model.delete(file) }
            Button("attachments.deleteCancel", role: .cancel) {}
        } message: { file in
            if evidence {
                Text("verification.deleteExplained \(file.filename)")
            } else {
                Text("attachments.deleteExplained \(file.filename)")
            }
        }
    }

    private var adding: some View {
        Section {
            if model.isFull {
                Text("attachments.full").accessibilityIdentifier("attachments.full")
            } else {
                PhotosPicker(selection: $photo, matching: .images, preferredItemEncoding: .compatible) {
                    Text("attachments.chooseImage")
                }
                .accessibilityIdentifier("attachments.chooseImage")
                Button("attachments.chooseFile") {
                    if let path = AppConfiguration.current.testChosenFile {
                        choose(URL(fileURLWithPath: path))
                    } else {
                        choosingFile = true
                    }
                }
                .accessibilityIdentifier("attachments.chooseFile")
                if evidence { camera }
            }
        } footer: {
            Text("attachments.privacy")
        }
        .disabled(model.busy)
    }

    @ViewBuilder private var camera: some View {
        Button("attachments.takePhoto") {
            Task {
                if let test = AppConfiguration.current.testCameraProblem {
                    cameraProblem = test
                } else {
                    cameraProblem = await CameraPicker.problem()
                }
                takingPhoto = cameraProblem == nil
            }
        }
        .accessibilityIdentifier("attachments.takePhoto")
        if let cameraProblem {
            Text(FileCopy.camera(cameraProblem)).accessibilityIdentifier("attachments.cameraProblem")
            if cameraProblem == .denied, let settings = URL(string: UIApplication.openSettingsURLString) {
                Button("attachments.openSettings") { openURL(settings) }
            }
        }
    }

    private func chosen(_ choice: PrivateFiles.Choice) -> some View {
        let send: LocalizedStringKey = choice.step == .unconfirmed ? "attachments.sendAgain" : "attachments.send"
        return Section {
            VStack(alignment: .leading) {
                Text(verbatim: choice.file.name).font(.headline)
                Text(Int64(choice.file.content.count), format: .byteCount(style: .file))
            }
            switch choice.step {
            case .chosen: Text("attachments.notSent").accessibilityIdentifier("attachments.step")
            case .sending: ProgressView("attachments.sending").accessibilityIdentifier("attachments.step")
            case .unconfirmed: Text("attachments.unconfirmed").accessibilityIdentifier("attachments.step")
            case .rejected: Text("attachments.rejected").accessibilityIdentifier("attachments.step")
            }
            if let code = choice.problem, choice.step != .rejected {
                Text(FileCopy.failure(code)).foregroundStyle(.red).accessibilityIdentifier("attachments.problem")
            }
            if choice.step != .rejected {
                Button(send) { model.send() }
                    .accessibilityIdentifier("attachments.send")
            }
            Button("attachments.drop") { model.drop() }
                .accessibilityIdentifier("attachments.drop")
        }
        .disabled(model.busy)
    }

    private func row(_ file: Attachment) -> some View {
        let state = model.state(of: file)
        return Section {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: file.filename).font(.headline)
                Text(Int64(file.byteSize), format: .byteCount(style: .file))
                Text(FileCopy.state(state))
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("attachments.file")
            if state == .ready {
                Button("attachments.open \(file.filename)") { model.open(file) }
                    .accessibilityIdentifier("attachments.open")
            }
            if state != .removing {
                Button("attachments.delete \(file.filename)", role: .destructive) { deleting = file }
                    .accessibilityIdentifier("attachments.delete")
            }
        }
        .disabled(model.busy)
    }

    private func choose(_ url: URL) {
        model.choose {
            defer { PickerCopies.delete() }
            return try PickedFile.read(url)
        }
    }
}

/// Catalog keys for what the files screen shows.
enum FileCopy {
    static func state(_ state: Attachment.State) -> LocalizedStringKey {
        switch state {
        case .notUploaded: "attachments.statusNotUploaded"
        case .expired: "attachments.statusExpired"
        case .waiting: "attachments.statusWaiting"
        case .scanning: "attachments.statusScanning"
        case .retry: "attachments.statusRetry"
        case .ready: "attachments.statusReady"
        case .quarantined: "attachments.statusQuarantined"
        case .removing: "attachments.statusRemoving"
        case .unknown: "attachments.statusUnknown"
        }
    }

    static func notice(_ notice: PrivateFiles.Notice) -> LocalizedStringKey {
        switch notice {
        case .uploaded: "attachments.uploaded"
        case .deleted: "attachments.deleted"
        case .deleteFailed: "attachments.deleteFailed"
        case .deleteUnconfirmed: "attachments.deleteUnconfirmed"
        case .cannotShow: "attachments.cannotShow"
        case .problem(let problem): Self.problem(problem)
        case .failed(let code): failure(code)
        }
    }

    static func problem(_ problem: FileProblem) -> LocalizedStringKey {
        switch problem {
        case .empty: "attachments.emptyFile"
        case .wrongKind: "attachments.wrongType"
        case .tooLarge: "attachments.tooLarge"
        case .tooManyPixels: "attachments.tooManyPixels"
        case .lockedPDF: "attachments.lockedPDF"
        case .unreadable: "attachments.unreadable"
        }
    }

    static func camera(_ problem: CameraProblem) -> LocalizedStringKey {
        switch problem {
        case .denied: "attachments.cameraDenied"
        case .restricted: "attachments.cameraRestricted"
        case .missing: "attachments.cameraMissing"
        }
    }

    static func failure(_ code: String) -> LocalizedStringKey {
        switch code {
        case "ATTACHMENT_SERVICE_UNAVAILABLE": "attachments.unavailable"
        case "ATTACHMENT_QUOTA_EXCEEDED": "attachments.quota"
        case "ATTACHMENT_SUBJECT_FORBIDDEN": "attachments.postClosed"
        case "ATTACHMENT_UPLOAD_EXPIRED": "attachments.uploadExpired"
        case "ATTACHMENT_NOT_CLEAN": "attachments.notReady"
        case "ATTACHMENT_ACCESS_EXPIRED": "attachments.accessExpired"
        case "ATTACHMENT_OWNER_REQUIRED", "ATTACHMENT_ACCESS_FORBIDDEN": "attachments.forbidden"
        case "ATTACHMENT_NOT_FOUND": "attachments.gone"
        default: PostCopy.failure(code)
        }
    }
}
