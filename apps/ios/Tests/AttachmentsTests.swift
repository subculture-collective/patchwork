import ImageIO
import XCTest
@testable import PatchworkCore

private let postURI = "at://did:plc:alice/app.patchwork.aid.post/3abc"
private let ready = "00000006-1111-4111-8111-111111111111"
private let granted = "00000009-1111-4111-8111-111111111111"
private let note = "FICTIONAL-NOTE-7421"
private let pdf = Data("%PDF-1.4 fictional".utf8)

/// A small real picture, made as a camera or an editor would.
private func picture(_ type: String, width: Int = 4, height: Int = 2, properties: [CFString: Any] = [:]) throws -> Data {
    let context = try XCTUnwrap(CGContext(
        data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
        space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue))
    let data = NSMutableData()
    let destination = try XCTUnwrap(CGImageDestinationCreateWithData(data, type as CFString, 1, nil))
    CGImageDestinationAddImage(destination, try XCTUnwrap(context.makeImage()), properties as CFDictionary)
    XCTAssertTrue(CGImageDestinationFinalize(destination))
    return data as Data
}

private func properties(of data: Data) throws -> [CFString: Any] {
    let source = try XCTUnwrap(CGImageSourceCreateWithData(data as CFData, nil))
    XCTAssertNotNil(CGImageSourceCreateImageAtIndex(source, 0, nil), "The picture no longer opens")
    return try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any])
}

private func problem(_ data: Data) -> FileProblem? {
    do {
        _ = try PickedFile.checked(data)
        return nil
    } catch { return error as? FileProblem }
}

private let place: [CFString: Any] = [
    kCGImagePropertyGPSDictionary: [kCGImagePropertyGPSLatitude: 41.5, kCGImagePropertyGPSLatitudeRef: "N",
                                    kCGImagePropertyGPSLongitude: 87.5, kCGImagePropertyGPSLongitudeRef: "W"]
]

final class PickedFileTests: XCTestCase {
    func testTheContentDecidesTheKindAndNotTheName() throws {
        XCTAssertEqual(try PickedFile.checked(pdf, name: "photo.jpg").kind, .pdf)
        XCTAssertEqual(try PickedFile.checked(try picture("public.png"), name: "scan.pdf").kind, .png)
        XCTAssertEqual(problem(Data("fictional text".utf8)), .wrongKind)
        XCTAssertEqual(problem(Data()), .empty)
    }

    func testRefusesWhatTheServerWouldRefuse() throws {
        var large = pdf
        large.append(Data(count: PickedFile.maximumBytes - pdf.count))
        XCTAssertNil(problem(large))
        large.append(0)
        XCTAssertEqual(problem(large), .tooLarge)
        XCTAssertEqual(problem(try picture("public.png", width: 8000, height: 5001)), .tooManyPixels)
        XCTAssertEqual(problem(Data([0xFF, 0xD8, 0xFF, 0x00, 0x01])), .unreadable)

        let data = NSMutableData()
        var box = CGRect(x: 0, y: 0, width: 10, height: 10)
        let context = try XCTUnwrap(CGContext(consumer: try XCTUnwrap(CGDataConsumer(data: data)), mediaBox: &box,
                                              [kCGPDFContextOwnerPassword: "fictional-owner",
                                               kCGPDFContextUserPassword: "fictional"] as CFDictionary))
        context.beginPDFPage(nil)
        context.endPDFPage()
        context.closePDF()
        XCTAssertEqual(problem(data as Data), .lockedPDF)
    }

    func testAJPEGNoLongerSaysWhereItWasTakenAndStillStandsTheSameWayUp() throws {
        var notes = place
        notes[kCGImagePropertyOrientation] = 6
        notes[kCGImagePropertyExifDictionary] = [kCGImagePropertyExifUserComment: note]
        var taken = try picture("public.jpeg", properties: notes)
        XCTAssertNotNil(try properties(of: taken)[kCGImagePropertyGPSDictionary])
        // Cameras append a second picture, with notes of its own, after the first.
        taken.append(Data(note.utf8))

        let sent = try PickedFile.checked(taken, name: "fictional.jpg").content
        let left = try properties(of: sent)
        XCTAssertNil(left[kCGImagePropertyGPSDictionary])
        XCTAssertEqual(left[kCGImagePropertyOrientation] as? Int, 6)
        XCTAssertEqual(left[kCGImagePropertyPixelWidth] as? Int, 4)
        XCTAssertNil(sent.range(of: Data(note.utf8)))
    }

    func testAPNGNoLongerCarriesItsNotes() throws {
        var notes = place
        notes[kCGImagePropertyPNGDictionary] = [kCGImagePropertyPNGDescription: note]
        let sent = try PickedFile.checked(try picture("public.png", properties: notes)).content
        XCTAssertNil(try properties(of: sent)[kCGImagePropertyGPSDictionary])
        XCTAssertNil(sent.range(of: Data(note.utf8)))
    }

    func testAWebPKeepsItsPictureAndLosesItsNotes() throws {
        func chunk(_ type: String, _ content: [UInt8]) -> [UInt8] {
            var chunk = [UInt8](type.utf8)
            chunk += [UInt8(content.count), 0, 0, 0]
            chunk += content
            if content.count % 2 == 1 { chunk.append(0) }
            return chunk
        }
        func webp(_ chunks: [UInt8]) -> Data {
            var file = [UInt8]("RIFF".utf8)
            file += [UInt8(chunks.count + 4), 0, 0, 0]
            file += [UInt8]("WEBP".utf8)
            return Data(file + chunks)
        }
        let pixels = chunk("VP8 ", [1, 2, 3])
        let taken = webp(chunk("VP8X", [0x1C, 0, 0, 0, 0, 0, 0, 0, 0, 0]) + pixels
            + chunk("EXIF", Array(note.utf8)) + chunk("XMP ", Array(note.utf8)))
        XCTAssertEqual(try PickedFile.checked(taken).content,
                       webp(chunk("VP8X", [0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0]) + pixels))
    }

    func testAGIFKeepsItsFramesAndLosesItsNotes() throws {
        func blocks(_ content: String) -> [UInt8] { [UInt8(content.utf8.count)] + Array(content.utf8) }
        let head: [UInt8] = [UInt8]("GIF89a".utf8) + [1, 0, 1, 0, 0, 0, 0]
        let repeats: [UInt8] = [0x21, 0xFF] + blocks("NETSCAPE2.0") + [3, 1, 0, 0, 0]
        let frame: [UInt8] = [0x21, 0xF9, 4, 0, 10, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4C, 0x01, 0]
        let comment: [UInt8] = [0x21, 0xFE] + blocks(note) + [0]
        let application: [UInt8] = [0x21, 0xFF] + blocks("XMP DataXMP") + blocks(note) + [0]
        var taken = Data(head + comment)
        taken.append(contentsOf: repeats + application)
        taken.append(contentsOf: frame + [0x3B])
        taken.append(Data(note.utf8))
        XCTAssertEqual(try PickedFile.checked(taken).content, Data(head + repeats + frame + [0x3B]))
    }

    func testReadsAChosenFileAndKeepsItsNameFitToSend() throws {
        XCTAssertEqual(try PickedFile.checked(pdf, name: " fictional\u{0}\n list.pdf ").name, "fictional list.pdf")
        XCTAssertEqual(try PickedFile.checked(pdf, name: "  ").name, "file.pdf")
        XCTAssertEqual(try PickedFile.checked(pdf, name: String(repeating: "a", count: 300)).name.count, 255)

        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let file = directory.appendingPathComponent("fictional-schedule.pdf")
        try pdf.write(to: file)
        XCTAssertEqual(try PickedFile.read(file), PickedFile(name: "fictional-schedule.pdf", kind: .pdf, content: pdf))
        try (pdf + Data(count: PickedFile.maximumBytes)).write(to: file)
        XCTAssertThrowsError(try PickedFile.read(file)) { XCTAssertEqual($0 as? FileProblem, .tooLarge) }

        // What the system's pickers leave behind goes, folders and all.
        PickerCopies.delete(in: directory)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: directory.path), [])
    }
}

@MainActor
final class PrivateFilesTests: XCTestCase {
    /// What the fake server does besides answering with the shared fixtures.
    private var listed: [[String: Any]] = []
    private var refuse: [String: (Int, String)] = [:]

    override func setUp() async throws {
        StubServer.calls = []
        listed = try XCTUnwrap(object("attachment-list")["attachments"] as? [[String: Any]])
        refuse = [:]
        StubServer.answer = { [unowned self] call in try answer(call) }
    }

    private func object(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any])
    }

    /// `refuse` is keyed by the method and the start of the path, and used once.
    private func answer(_ call: StubServer.Call) throws -> (Int, String) {
        let key = call.method + " " + (call.path.hasPrefix("/api/attachments/uploads/") ? "upload"
            : String(call.path.dropFirst(5).prefix { $0 != "/" && $0 != "?" }))
        if let (status, code) = refuse.removeValue(forKey: key) {
            return (status, #"{"error":{"code":"\#(code)","message":"fictional"}}"#)
        }
        switch (call.method, call.path) {
        case ("GET", "/api/attachments"):
            return (200, String(decoding: try JSONSerialization.data(withJSONObject: ["attachments": listed]), as: UTF8.self))
        case ("POST", "/api/attachments/uploads"):
            return (201, try StubServer.fixture("attachment-authorized"))
        case ("PUT", "/api/attachments/uploads/\(granted)"):
            listed.append(try XCTUnwrap(object("attachment-uploaded")["attachment"] as? [String: Any]))
            return (200, try StubServer.fixture("attachment-uploaded"))
        case ("POST", "/api/attachments/access"):
            return (200, try StubServer.fixture("attachment-access"))
        case ("DELETE", "/api/attachments/\(ready)"):
            listed.removeAll { $0["id"] as? String == ready }
            return (202, try StubServer.fixture("attachment-deleted"))
        default:
            return call.path.hasPrefix("/api/attachments/content/\(ready)?") ? (200, "%PDF-1.4 fictional")
                : (404, #"{"error":{"code":"NOT_FOUND","message":"fictional"}}"#)
        }
    }

    /// The screen of a post with one file that is ready.
    private func files() async -> PrivateFiles {
        listed = listed.filter { $0["id"] as? String == ready }
        let model = PrivateFiles(api: AttachmentsAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})),
                              purpose: .post(postURI))
        model.reload()
        await model.working?.value
        return model
    }

    private func choose(_ model: PrivateFiles) async {
        let file = PickedFile(name: "fictional-flyer.png", kind: .png, content: Data([1, 2, 3]))
        model.choose { file }
        await model.working?.value
    }

    private func finish(_ model: PrivateFiles, _ step: () -> Void) async {
        step()
        await model.working?.value
    }

    private func made(_ method: String, _ path: String) -> [StubServer.Call] {
        StubServer.calls.filter { $0.method == method && $0.path.hasPrefix(path) }
    }

    func testEveryStateHasItsOwnWordsAndOnlyThisPostsFilesAreListed() async throws {
        let all = listed
        let model = await files()
        listed = all
        await finish(model) { model.reload() }
        let list = try XCTUnwrap(model.list)
        XCTAssertEqual(list.map { $0.state(at: Date(timeIntervalSince1970: 1_800_000_000)) },
                       [.notUploaded, .expired, .waiting, .scanning, .retry, .ready, .quarantined])
        XCTAssertTrue(model.isFull)
        XCTAssertFalse(model.canChoose)
        let first = list[0]
        let odd = Attachment(id: first.id, purpose: first.purpose, subjectRef: first.subjectRef, filename: first.filename,
                             byteSize: first.byteSize, status: "new-state", uploadExpiresAt: first.uploadExpiresAt)
        XCTAssertEqual(model.state(of: odd), .unknown)
        // Only a ready file is opened.
        await finish(model) { model.open(list[6]) }
        XCTAssertEqual(made("POST", "/api/attachments/access").count, 0)
    }

    func testSendsAChosenFileUnderTheNameAndKindThatWereChecked() async throws {
        let model = await files()
        await choose(model)
        XCTAssertEqual(model.choice?.step, .chosen)
        XCTAssertEqual(StubServer.calls.count, 1, "Nothing is sent before the person says so")
        await finish(model) { model.send() }

        let asked = try XCTUnwrap(made("POST", "/api/attachments/uploads").first)
        XCTAssertEqual(asked.body as NSDictionary, ["filename": "fictional-flyer.png", "declaredMime": "image/png",
                                                    "byteSize": 3, "purpose": "aid-post", "subjectRef": postURI])
        let sent = try XCTUnwrap(made("PUT", "/api/attachments/uploads/\(granted)").first)
        XCTAssertEqual(sent.bytes, Data([1, 2, 3]))
        XCTAssertEqual(sent.headers["Content-Type"], "image/png")
        XCTAssertEqual(sent.headers["x-patchwork-upload-token"], "fictional-upload-token-000000000000000000000")
        XCTAssertEqual(sent.headers["Authorization"], "Bearer session")
        XCTAssertNil(model.choice)
        XCTAssertEqual(model.notice, .uploaded)
        XCTAssertEqual(model.list?.count, 2)
    }

    func testALostUploadIsNotShownAsSentAndIsRetriedUnderTheSamePermission() async {
        let model = await files()
        await choose(model)
        refuse["PUT upload"] = (503, "ATTACHMENT_SERVICE_UNAVAILABLE")
        await finish(model) { model.send() }
        XCTAssertEqual(model.choice?.step, .unconfirmed)
        XCTAssertNil(model.notice)
        await finish(model) { model.send() }
        XCTAssertEqual(made("POST", "/api/attachments/uploads").count, 1)
        XCTAssertEqual(made("PUT", "/api/attachments/uploads/").count, 2)
        XCTAssertEqual(model.notice, .uploaded)
    }

    func testAFileThatArrivedIsNotSentTwice() async throws {
        let model = await files()
        await choose(model)
        // The upload went through, but neither its answer nor the list could be read.
        refuse["PUT upload"] = (503, "ATTACHMENT_SERVICE_UNAVAILABLE")
        refuse["GET attachments"] = (503, "ATTACHMENT_SERVICE_UNAVAILABLE")
        await finish(model) { model.send() }
        XCTAssertEqual(model.choice?.step, .unconfirmed)
        listed.append(try XCTUnwrap(object("attachment-uploaded")["attachment"] as? [String: Any]))
        await finish(model) { model.send() }
        XCTAssertEqual(made("PUT", "/api/attachments/uploads/").count, 1)
        XCTAssertNil(model.choice)
        XCTAssertEqual(model.notice, .uploaded)
    }

    func testALostPermissionIsAskedForAgainWithTheSameKey() async {
        let model = await files()
        await choose(model)
        refuse["POST attachments"] = (500, "REQUEST_FAILED")
        await finish(model) { model.send() }
        XCTAssertEqual(model.choice?.step, .chosen)
        await finish(model) { model.send() }
        let keys = made("POST", "/api/attachments/uploads").map { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 2)
        XCTAssertEqual(keys.first, keys.last)
    }

    func testARefusedFileCannotBeSentAgain() async {
        let model = await files()
        await choose(model)
        refuse["PUT upload"] = (400, "ATTACHMENT_CONTENT_MISMATCH")
        await finish(model) { model.send() }
        XCTAssertEqual(model.choice?.step, .rejected)
        await finish(model) { model.send() }
        XCTAssertEqual(made("PUT", "/api/attachments/uploads/").count, 1)
    }

    func testReadsAFileWithAShortLivedAddressFromItsOwnServerOnly() async throws {
        let model = await files()
        await finish(model) { model.open(model.list![0]) }
        XCTAssertEqual(model.shown?.content, Data("%PDF-1.4 fictional".utf8))
        let read = try XCTUnwrap(made("GET", "/api/attachments/content/").first)
        XCTAssertEqual(read.path, "/api/attachments/content/\(ready)?expires=1766232060&signature=fictional-signature-00000000000000000000000")
        XCTAssertEqual(read.headers["Authorization"], "Bearer session")

        model.shown = nil
        refuse["POST attachments"] = (409, "ATTACHMENT_NOT_CLEAN")
        await finish(model) { model.open(model.list![0]) }
        XCTAssertNil(model.shown)
        XCTAssertEqual(model.notice, .failed("ATTACHMENT_NOT_CLEAN"))
    }

    func testADeleteIsShownOnlyWhenTheServerNoLongerHasTheFile() async {
        let model = await files()
        let file = model.list![0]
        refuse["DELETE attachments"] = (500, "REQUEST_FAILED")
        await finish(model) { model.delete(file) }
        XCTAssertEqual(model.notice, .deleteFailed)
        refuse["DELETE attachments"] = (500, "REQUEST_FAILED")
        refuse["GET attachments"] = (500, "REQUEST_FAILED")
        await finish(model) { model.delete(file) }
        XCTAssertEqual(model.notice, .deleteUnconfirmed)
        XCTAssertNil(model.list)
        await finish(model) { model.delete(file) }
        XCTAssertEqual(model.notice, .deleted)
        XCTAssertEqual(model.list?.count, 0)
        let keys = made("DELETE", "/api/attachments/").map { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(Set(keys).count, 1)
    }

    func testNothingIsSentOnceTheSessionEnded() async {
        listed = []
        var token: String? = "session"
        let model = PrivateFiles(api: AttachmentsAPI(api: MemberAPI(http: StubServer.http(), token: { token }, refused: {})),
                              purpose: .post(postURI))
        model.reload()
        await model.working?.value
        await choose(model)
        token = nil
        let before = StubServer.calls.count
        await finish(model) { model.send() }
        XCTAssertEqual(StubServer.calls.count, before)
        XCTAssertEqual(model.choice?.problem, "SESSION_EXPIRED")
    }
}
