import Foundation
import @Framework@

@MainActor
final class GreetingViewModel: ObservableObject {
    @Published var status: String = "Ready"
    @Published var isLoading: Bool = false

    let baseUrl: String
    private let client: GreetingClient

    init(baseUrl: String = "http://127.0.0.1:8080") {
        self.baseUrl = baseUrl
        self.client = GreetingClient(
            baseUrl: baseUrl,
            tokenProvider: { nil }
        )
    }

    func fetchGreeting() {
        isLoading = true
        status = "Loading..."
        Task {
            do {
                let response = try await client.hello(name: "iOS")
                status = "Server: \(response)"
            } catch {
                status = "Error: \(error.localizedDescription)"
            }
            isLoading = false
        }
    }

    deinit {
        client.close()
    }
}
