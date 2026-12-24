import SwiftUI

struct AccountView: View {
    var body: some View {
        NavigationStack {
            List { AuthSections() }
                .navigationTitle(Text("account.title"))
        }
    }
}
