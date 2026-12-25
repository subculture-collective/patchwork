import AVFoundation
import SwiftUI
import UIKit

/// The system's camera, for one photo. The photo stays in memory and is not added to the photo library.
struct CameraPicker: UIViewControllerRepresentable {
    /// Nil when the person closed the camera without a photo.
    let ended: (UIImage?) -> Void

    /// Why the camera cannot be opened. This asks for the permission when the person has not answered yet.
    static func problem() async -> CameraProblem? {
        guard UIImagePickerController.isSourceTypeAvailable(.camera) else { return .missing }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: return nil
        case .notDetermined: return await AVCaptureDevice.requestAccess(for: .video) ? nil : .denied
        case .restricted: return .restricted
        default: return .denied
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(ended) }

    func makeUIViewController(context: Context) -> UIImagePickerController {
        CameraNote.onThisPhone.opened()
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ picker: UIImagePickerController, context: Context) {}

    /// Also when the screen under the camera goes away, as when the session ends.
    static func dismantleUIViewController(_ picker: UIImagePickerController, coordinator: Coordinator) {
        CameraNote.onThisPhone.closed()
    }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        private let ended: (UIImage?) -> Void

        init(_ ended: @escaping (UIImage?) -> Void) { self.ended = ended }

        func imagePickerController(_ picker: UIImagePickerController,
                                   didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            CameraNote.onThisPhone.closed()
            ended(info[.originalImage] as? UIImage)
        }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
            CameraNote.onThisPhone.closed()
            ended(nil)
        }
    }
}

/// The camera's picture as a file to send.
enum CameraPhoto {
    private static let longestSide: CGFloat = 4096

    /// The picture is drawn again, upright and no more than 4096 pixels a side, so that it is within the
    /// server's limits and holds nothing that the camera wrote about it. The server keeps the name, which
    /// says when the photo was taken and nothing else.
    static func file(from image: UIImage, at date: Date = Date()) throws -> PickedFile {
        let pixels = CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
        let ratio = min(1, longestSide / max(pixels.width, pixels.height, 1))
        let size = CGSize(width: (pixels.width * ratio).rounded(), height: (pixels.height * ratio).rounded())
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let data = UIGraphicsImageRenderer(size: size, format: format).jpegData(withCompressionQuality: 0.85) { _ in
            image.draw(in: CGRect(origin: .zero, size: size))
        }
        let names = DateFormatter()
        names.locale = Locale(identifier: "en_US_POSIX")
        names.dateFormat = "yyyy-MM-dd-HHmmss"
        return try PickedFile.checked(data, name: "photo-\(names.string(from: date)).jpg")
    }
}
