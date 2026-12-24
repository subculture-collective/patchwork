import UIKit

/// A listing as a printed page. It is laid out as text, so nothing in it is read as markup.
struct ListingPage {
    struct Block {
        var heading: String?
        let text: String
    }

    let title: String
    let blocks: [Block]

    /// Opens the system print dialog. False when this phone cannot print.
    @MainActor func present() -> Bool {
        guard UIPrintInteractionController.isPrintingAvailable else { return false }
        let printer = UIPrintInteractionController.shared
        let info = UIPrintInfo(dictionary: nil)
        info.jobName = title
        printer.printInfo = info
        let formatter = UISimpleTextPrintFormatter(attributedText: text)
        formatter.perPageContentInsets = UIEdgeInsets(top: 45, left: 45, bottom: 45, right: 45)
        printer.printFormatter = formatter
        return printer.present(animated: true, completionHandler: nil)
    }

    private var text: NSAttributedString {
        let page = NSMutableAttributedString()
        func add(_ line: String, _ font: UIFont) {
            // Black whatever the screen's appearance is: this goes on paper.
            page.append(NSAttributedString(string: line + "\n",
                                           attributes: [.font: font, .foregroundColor: UIColor.black]))
        }
        add(title, .boldSystemFont(ofSize: 18))
        for block in blocks {
            add("", .systemFont(ofSize: 11))
            if let heading = block.heading { add(heading, .boldSystemFont(ofSize: 12)) }
            add(block.text, .systemFont(ofSize: 11))
        }
        return page
    }
}
