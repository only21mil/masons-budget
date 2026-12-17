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
    ///
    /// Returns false only when a child-bound device still holds the token after
    /// the removal attempt. Adult and unbound devices return true: adult phones
    /// intentionally keep their administrator token (Contract 5 section 5.5).
    @discardableResult
    static func scrubChildSyncTokenIfNeeded(
        profile: FamilyMember? = AppWritebackConfig.boundProfile,
        readToken: () -> String = { ConvexConfig.syncToken },
        removeToken: () -> Bool = { ConvexConfig.removeSyncToken() },
    ) -> Bool {
        guard let profile, !profile.isAdult else { return true }
        guard !readToken().isEmpty else { return true }
        _ = removeToken()
        return readToken().isEmpty
    }

    /// The red launch banner. It fires only for a child-bound device whose
    /// administrator token survived the scrub, never for an adult phone.
    static func adminTokenDiagnostic(childScrubbed: Bool) -> String? {
        childScrubbed ? nil : "Admin token still present — contact Victor"
    }

    /// Pairing confirmation, gated by the same child-only scrub result.
    static func pairingStatusMessage(childScrubbed: Bool) -> String {
        childScrubbed ? "Device pairing saved." : "Device pairing saved. Admin token still present."
    }
}
