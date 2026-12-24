import SwiftUI

struct ContentView: View {
    @StateObject private var viewModel = GreetingViewModel()

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("@name@")
                .font(.title2)
                .bold()
            Text("Endpoint: \(viewModel.baseUrl)")
                .font(.footnote)
                .foregroundStyle(.secondary)
            Text(viewModel.status)
                .font(.body)
            Button(action: viewModel.fetchGreeting) {
                Text(viewModel.isLoading ? "Loading..." : "Call Backend")
            }
            .buttonStyle(.borderedProminent)
            .disabled(viewModel.isLoading)
            Spacer()
        }
        .padding(24)
    }
}
