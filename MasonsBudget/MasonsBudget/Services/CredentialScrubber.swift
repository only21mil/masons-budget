import Foundation

/// Removes the legacy shared read credential only after a device-authenticated
/// query has succeeded. A failed or unbound probe leaves the token intact so a
/// pre-cutover install does not go dark.
enum CredentialScrubber {
    enum Result: Equatable, Sendable {
        case scrubbed
        case alreadyClear
        case retained(String)
    }

    static let scrubbedAtKey = "vogel_vault_read_token_scrubbed_at_ms"

    @MainActor
    static func scrubIfDeviceAuthenticated(
        viewer: FamilyMember = AppWritebackConfig.activeProfile,
        client: ConvexClient = ConvexClient(deploymentURL: ConvexConfig.deploymentURL),
        nowMs: () -> Double = { Date().timeIntervalSince1970 * 1_000 },
    ) async -> Result {
        guard !ConvexConfig.readToken.isEmpty else { return .alreadyClear }
        guard AppWritebackConfig.hasStoredCredential, AppWritebackConfig.boundProfile != nil else {
            return .retained("PROFILE_BINDING_REQUIRED")
        }
        do {
            _ = try await client.probeOwnerRevisions(viewer: viewer)
            guard ConvexConfig.hasReadToken else { return .alreadyClear }
            guard ConvexConfig.removeReadToken() else { return .retained("CREDENTIAL_STORAGE_FAILED") }
            UserDefaults.standard.set(nowMs(), forKey: scrubbedAtKey)
            return .scrubbed
        } catch let error as ConvexError {
            return .retained(error.structuredCode ?? "PROBE_FAILED")
        } catch {
            return .retained("PROBE_FAILED")
        }
    }

    /// Child devices never retain an administrator write token. This is
    /// intentionally unconditional and idempotent on every launch.
    @discardableResult
    static func scrubChildSyncTokenIfNeeded(profile: FamilyMember? = AppWritebackConfig.boundProfile) -> Bool {
        guard let profile, !profile.isAdult else { return true }
        guard !ConvexConfig.syncToken.isEmpty else { return true }
        _ = ConvexConfig.removeSyncToken()
        return ConvexConfig.syncToken.isEmpty
    }
}
