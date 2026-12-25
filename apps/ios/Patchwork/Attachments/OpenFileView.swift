import ImageIO
import PDFKit
import SwiftUI

/// An image or a PDF drawn from memory. Nothing is written, and there is no button that exports it.
struct OpenFileView: View {
    let file: PrivateFiles.Shown
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Pages(content: file.content)
                .navigationTitle(Text(verbatim: file.name))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("attachments.close") { dismiss() }.accessibilityIdentifier("attachments.close")
                    }
                }
        }
        .coveredInAppSwitcher()
    }
}

/// Scrolls and zooms. Links in a PDF do nothing.
private struct Pages: UIViewRepresentable {
    let content: Data

    func makeCoordinator() -> Links { Links() }

    func makeUIView(context: Context) -> PDFView {
        let view = PDFView()
        view.autoScales = true
        view.delegate = context.coordinator
        view.document = FileKind(content: content) == .pdf ? PDFDocument(data: content) : picture()
        return view
    }

    func updateUIView(_ view: PDFView, context: Context) {}

    /// A picture as a document of one page, no larger than the phone needs.
    private func picture() -> PDFDocument? {
        let options = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                       kCGImageSourceThumbnailMaxPixelSize: 4096] as CFDictionary
        guard let source = CGImageSourceCreateWithData(content as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options),
              let page = PDFPage(image: UIImage(cgImage: image)) else { return nil }
        let document = PDFDocument()
        document.insert(page, at: 0)
        return document
    }

    final class Links: NSObject, PDFViewDelegate {
        func pdfViewWillClick(onLink sender: PDFView, with url: URL) {}
    }
}
