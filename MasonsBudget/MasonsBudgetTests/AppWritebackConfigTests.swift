import Foundation
import XCTest

final class AppWritebackConfigTests: XCTestCase {
    func testRetiredHouseholdPairingOriginResolvesToRestoredDeployment() {
        for oldOrigin in [
            "https://framework-desktop.tail69757d.ts.net",
            "https://framework-desktop.tail69757d.ts.net/",
        ] {
            XCTAssertEqual(
                AppWritebackConfig.resolvedBaseURL(oldOrigin),
                ConvexConfig.deploymentURL,
            )
        }
        XCTAssertNil(AppWritebackConfig.resolvedBaseURL("http://framework-desktop.tail69757d.ts.net"))
        XCTAssertNil(AppWritebackConfig.resolvedBaseURL("https://framework-desktop.tail69757d.ts.net/path"))
        XCTAssertNil(AppWritebackConfig.resolvedBaseURL("https://example.convex.cloud"))
    }

    func testPairingLinkIssuedBeforeTheMoveClaimsAgainstTheCurrentDeployment() throws {
        let retired = try XCTUnwrap(URL(string: "https://framework-desktop.tail69757d.ts.net/#pair=p.s"))
        XCTAssertEqual(AppWritebackClient.pairingBaseURL(from: retired), ConvexConfig.deploymentURL)
        let lookalike = try XCTUnwrap(URL(string: "https://framework-desktop.tail69757d.ts.net.example.test/#pair=p.s"))
        XCTAssertNil(AppWritebackClient.pairingBaseURL(from: lookalike))
        let cloud = try XCTUnwrap(URL(string: "https://example.convex.cloud/#pair=p.s"))
        XCTAssertNil(AppWritebackClient.pairingBaseURL(from: cloud))
    }

    func testPairingRefusesEveryOriginButTheHouseholdBeforeSendingTheProof() async {
        let client = AppWritebackClient(session: URLSession(configuration: .ephemeral))
        for link in [
            "https://keen-elephant-452.convex.cloud/#pair=pairid.secret",
            "https://example.convex.cloud/#pair=pairid.secret",
            "https://victors-macbook-pro.tail69757d.ts.net.example.test/#pair=pairid.secret",
            "https://pairing.example.test/#pair=pairid.secret",
        ] {
            do {
                try await client.claimPairing(pairingURL: link, deviceName: "Test", profile: .victor)
                XCTFail("Pairing must refuse \(link)")
            } catch {
                guard case AppWritebackError.invalidPairingURL = error else {
                    return XCTFail("Expected invalidPairingURL before any request for \(link), received \(error)")
                }
            }
        }
    }

    func testHouseholdReadTokenOnlyGoesToTheHouseholdDeployment() throws {
        for accepted in ["https://victors-macbook-pro.tail69757d.ts.net", "https://victors-macbook-pro.tail69757d.ts.net/"] {
            XCTAssertTrue(ConvexConfig.isHouseholdDeployment(try XCTUnwrap(URL(string: accepted))), accepted)
        }
        for refused in [
            "https://example.convex.cloud",
            "https://victors-macbook-pro.tail69757d.ts.net.example.test",
            "http://victors-macbook-pro.tail69757d.ts.net",
            "https://victors-macbook-pro.tail69757d.ts.net:8443",
            "https://framework-desktop.tail69757d.ts.net",
        ] {
            XCTAssertFalse(ConvexConfig.isHouseholdDeployment(try XCTUnwrap(URL(string: refused))), refused)
        }
    }

    override func setUp() {
        super.setUp()
        AppWritebackConfig.clear()
    }

    override func tearDown() {
        AppWritebackConfig.clear()
        super.tearDown()
    }

    func testBlankDeviceTokenCannotMixNewIdentifiersWithOldCredential() {
        let credentials = InMemoryCredentialStore()
        XCTAssertTrue(AppWritebackConfig.save(
            baseURL: ConvexConfig.deploymentURL.absoluteString,
            deviceID: "device-one",
            deviceToken: "test-device-token",
            profile: .mason,
            credentialStore: credentials,
        ))

        XCTAssertFalse(AppWritebackConfig.save(
            baseURL: "https://second.example",
            deviceID: "device-two",
            deviceToken: "   ",
            profile: .victor,
            credentialStore: credentials,
        ))

        XCTAssertEqual(AppWritebackConfig.baseURL, ConvexConfig.deploymentURL)
        XCTAssertEqual(AppWritebackConfig.deviceID, "device-one")
        XCTAssertEqual(credentials.stored, "test-device-token")
        XCTAssertEqual(AppWritebackConfig.boundProfile, .mason)
    }

    func testFailedCredentialReplacementPreservesPreviousPairing() {
        let credentials = InMemoryCredentialStore()
        XCTAssertTrue(AppWritebackConfig.save(
            baseURL: ConvexConfig.deploymentURL.absoluteString,
            deviceID: "device-one",
            deviceToken: "old-token",
            profile: .rachel,
            credentialStore: credentials,
        ))
        credentials.refuseWrites = true

        XCTAssertFalse(AppWritebackConfig.save(
            baseURL: "https://second.example",
            deviceID: "device-two",
            deviceToken: "new-token",
            profile: .victor,
            credentialStore: credentials,
        ))

        XCTAssertEqual(AppWritebackConfig.baseURL, ConvexConfig.deploymentURL)
        XCTAssertEqual(AppWritebackConfig.deviceID, "device-one")
        XCTAssertEqual(credentials.stored, "old-token")
        XCTAssertEqual(AppWritebackConfig.boundProfile, .rachel)
    }

    func testClearRemovesStoredCredentialAndIdentifiers() {
        AppWritebackConfig.save(
            baseURL: "https://example.com",
            deviceID: "device-one",
            deviceToken: "test-device-token",
            profile: .maddox,
        )

        AppWritebackConfig.clear()

        XCTAssertNil(AppWritebackConfig.baseURL)
        XCTAssertTrue(AppWritebackConfig.deviceID.isEmpty)
        XCTAssertFalse(AppWritebackConfig.hasDeviceToken)
        XCTAssertNil(AppWritebackConfig.boundProfile)
    }

    func testChildPairingAdoptsServerProfileFromFreshVictorInstall() {
        UserDefaults.standard.set(FamilyMember.victor.rawValue, forKey: ConvexSyncService.selectedMemberKey)
        XCTAssertEqual(AppWritebackConfig.activeProfile, .victor)
        XCTAssertFalse(AppWritebackConfig.profileSwitcherIsLocked)
        XCTAssertTrue(AppWritebackConfig.save(
            baseURL: ConvexConfig.deploymentURL.absoluteString,
            deviceID: "child-device",
            deviceToken: "child-device-token",
            profile: .mason,
            credentialStore: InMemoryCredentialStore(),
        ))
        AppWritebackConfig.adoptBoundProfile(.mason)
        XCTAssertEqual(AppWritebackConfig.activeProfile, .mason)
        XCTAssertTrue(AppWritebackConfig.profileSwitcherIsLocked)
    }

    // MARK: - Child admin-token scrub (SB2-N1 / SB2-O1 / SB2-S1 / CT2-N2)

    func testChildAdminTokenScrubSuccessClearsTheDiagnostic() {
        for child in [FamilyMember.mason, .maddox] {
            var token = "admin-token"
            var removals = 0
            let scrubbed = CredentialScrubber.scrubChildSyncTokenIfNeeded(
                profile: child,
                readToken: { token },
                removeToken: { removals += 1; token = ""; return true },
            )
            XCTAssertTrue(scrubbed, child.rawValue)
            XCTAssertEqual(removals, 1, child.rawValue)
            XCTAssertEqual(token, "", child.rawValue)
            XCTAssertNil(CredentialScrubber.adminTokenDiagnostic(childScrubbed: scrubbed))
            XCTAssertEqual(CredentialScrubber.pairingStatusMessage(childScrubbed: scrubbed), "Device pairing saved.")
        }
    }

    func testChildAdminTokenScrubFailureRaisesTheDiagnostic() {
        let scrubbed = CredentialScrubber.scrubChildSyncTokenIfNeeded(
            profile: .mason,
            readToken: { "admin-token" },
            removeToken: { false },
        )
        XCTAssertFalse(scrubbed)
        XCTAssertEqual(
            CredentialScrubber.adminTokenDiagnostic(childScrubbed: scrubbed),
            "Admin token still present — contact Victor",
        )
        XCTAssertEqual(
            CredentialScrubber.pairingStatusMessage(childScrubbed: scrubbed),
            "Device pairing saved. Admin token still present.",
        )
    }

    func testAdultAndUnboundDevicesKeepTheAdminTokenWithoutADiagnostic() {
        // Contract 5 section 5.5: adult phones intentionally retain the token.
        let profiles: [FamilyMember?] = [.victor, .rachel, nil]
        for profile in profiles {
            var removals = 0
            let scrubbed = CredentialScrubber.scrubChildSyncTokenIfNeeded(
                profile: profile,
                readToken: { "admin-token" },
                removeToken: { removals += 1; return true },
            )
            XCTAssertTrue(scrubbed, profile?.rawValue ?? "unbound")
            XCTAssertEqual(removals, 0, profile?.rawValue ?? "unbound")
            XCTAssertNil(CredentialScrubber.adminTokenDiagnostic(childScrubbed: scrubbed))
            XCTAssertEqual(CredentialScrubber.pairingStatusMessage(childScrubbed: scrubbed), "Device pairing saved.")
        }
    }

    // MARK: - Profile switching follows the device binding

    func testAdultBoundDeviceCanReturnFromAChildProfile() throws {
        XCTAssertTrue(AppWritebackConfig.save(
            baseURL: ConvexConfig.deploymentURL.absoluteString,
            deviceID: "adult-phone",
            deviceToken: "adult-device-token",
            profile: .rachel,
            credentialStore: InMemoryCredentialStore(),
        ))
        XCTAssertEqual(AppWritebackConfig.boundProfile, .rachel)
        XCTAssertTrue(AppAuthenticationState.allowsTarget(.rachel, from: .mason, boundProfile: .rachel))
        XCTAssertTrue(AppAuthenticationState.allowsTarget(.victor, from: .maddox, boundProfile: .rachel))

        var state = AppAuthenticationState(profileRaw: FamilyMember.rachel.rawValue, lockEnabled: true)
        _ = state.transition(to: .active)
        let unlock = try XCTUnwrap(state.begin(.unlock))
        XCTAssertEqual(state.complete(unlock, success: true, at: 100), .unlocked)
        let toChild = try XCTUnwrap(state.begin(.switchProfile(.mason)))
        XCTAssertEqual(state.complete(toChild, success: true, at: 101), .switched(.mason))
        let back = try XCTUnwrap(state.begin(.switchProfile(.rachel)), "an adult-bound device must be able to leave the child profile")
        XCTAssertEqual(state.complete(back, success: true, at: 102), .switched(.rachel))
        XCTAssertEqual(state.profileRaw, FamilyMember.rachel.rawValue)
    }

    func testChildBoundDeviceStaysOnItsOwnProfile() throws {
        XCTAssertTrue(AppWritebackConfig.save(
            baseURL: ConvexConfig.deploymentURL.absoluteString,
            deviceID: "child-phone",
            deviceToken: "child-device-token",
            profile: .mason,
            credentialStore: InMemoryCredentialStore(),
        ))
        var state = AppAuthenticationState(profileRaw: FamilyMember.mason.rawValue, lockEnabled: true)
        _ = state.transition(to: .active)
        let unlock = try XCTUnwrap(state.begin(.unlock))
        XCTAssertEqual(state.complete(unlock, success: true, at: 100), .unlocked)
        for target in [FamilyMember.victor, .rachel, .maddox] {
            XCTAssertFalse(AppAuthenticationState.allowsTarget(target, from: .mason, boundProfile: .mason))
            XCTAssertNil(state.begin(.switchProfile(target)), target.rawValue)
        }
    }

    func testBundledPairingStopsAfterNonRetryableFailure() {
        XCTAssertFalse(AppWritebackClient.shouldTryNextBundledPairing(after: AppWritebackError.unexpectedResponse))
        XCTAssertFalse(AppWritebackClient.shouldTryNextBundledPairing(after: AppWritebackError.remote(.ownerMismatch)))
        XCTAssertTrue(AppWritebackClient.shouldTryNextBundledPairing(after: AppWritebackError.remote(.pairingExpired)))
    }

    func testQueryWithUnboundCredentialFallsBackToReadToken() {
        let args = ConvexClient.queryAuthenticationArguments(
            args: ["viewer": "victor"],
            deviceID: "device",
            deviceToken: "device-token",
            boundProfile: nil,
            readToken: "shared-token",
            baseURL: ConvexConfig.deploymentURL,
        )
        XCTAssertEqual(args["token"] as? String, "shared-token")
        XCTAssertNil(args["deviceId"])
        XCTAssertNil(args["deviceToken"])
    }

    func testBoundQueryUsesDeviceCredentialWithoutReadToken() {
        let args = ConvexClient.queryAuthenticationArguments(
            args: ["viewer": "mason"],
            deviceID: "device",
            deviceToken: "device-token",
            boundProfile: .mason,
            readToken: "shared-token",
            baseURL: ConvexConfig.deploymentURL,
        )
        XCTAssertEqual(args["deviceId"] as? String, "device")
        XCTAssertEqual(args["deviceToken"] as? String, "device-token")
        XCTAssertNil(args["token"])
    }

    func testChildDiagnosticsArePresenceOnlyAndReadOnly() {
        let rows = SyncSetupView.diagnosticReadouts(
            deploymentURL: ConvexConfig.deploymentURL,
            boundProfile: .mason,
            hasReadToken: false,
            hasStoredCredential: true,
            adminTokenPresent: true,
        )
        XCTAssertEqual(rows[0], "Server host: \(ConvexConfig.deploymentURL.host!)")
        XCTAssertEqual(rows[1], "Read: device credential · read token: none")
        XCTAssertEqual(rows[2], "Admin token: present")
        XCTAssertFalse(rows.joined(separator: " ").contains("secret"))
    }

    func testHalfConfiguredDeviceCredentialDoesNotClaimDeviceReads() {
        func readLine(boundProfile: FamilyMember?, hasStoredCredential: Bool, hasReadToken: Bool) -> String {
            SyncSetupView.diagnosticReadouts(
                deploymentURL: ConvexConfig.deploymentURL,
                boundProfile: boundProfile,
                hasReadToken: hasReadToken,
                hasStoredCredential: hasStoredCredential,
                adminTokenPresent: false,
            )[1]
        }

        // (a) Bound profile, but no stored credential.
        XCTAssertEqual(
            readLine(boundProfile: .victor, hasStoredCredential: false, hasReadToken: true),
            "Read: shared token · read token: present",
        )
        XCTAssertEqual(
            readLine(boundProfile: .victor, hasStoredCredential: false, hasReadToken: false),
            "Read: none · read token: none",
        )
        // (b) Stored credential, but no bound profile.
        XCTAssertEqual(
            readLine(boundProfile: nil, hasStoredCredential: true, hasReadToken: true),
            "Read: shared token · read token: present",
        )
        XCTAssertEqual(
            readLine(boundProfile: nil, hasStoredCredential: true, hasReadToken: false),
            "Read: none · read token: none",
        )
        // Both halves present: the device credential is what reads use.
        XCTAssertEqual(
            readLine(boundProfile: .victor, hasStoredCredential: true, hasReadToken: true),
            "Read: device credential · read token: present",
        )
        XCTAssertEqual(
            readLine(boundProfile: .victor, hasStoredCredential: true, hasReadToken: false),
            "Read: device credential · read token: none",
        )
    }

    func testTaskCredentialMustHaveAndMatchAProfileBinding() {
        XCTAssertNil(AppWritebackClient.taskProfileBindingError(
            hasStoredCredential: false,
            boundProfile: nil,
            activeProfile: .mason,
        ))
        XCTAssertEqual(
            AppWritebackClient.taskProfileBindingError(
                hasStoredCredential: true,
                boundProfile: nil,
                activeProfile: .mason,
            ),
            .profileBindingRequired,
        )
        XCTAssertEqual(
            AppWritebackClient.taskProfileBindingError(
                hasStoredCredential: true,
                boundProfile: .victor,
                activeProfile: .mason,
            ),
            .ownerMismatch,
        )
        XCTAssertNil(AppWritebackClient.taskProfileBindingError(
            hasStoredCredential: true,
            boundProfile: .mason,
            activeProfile: .mason,
        ))
    }

    func testTaskCreatePayloadUsesDeviceRouteAndOmitsRevision() throws {
        XCTAssertEqual(AppWritebackClient.todoUpsertPath, "tables:upsertTodoFromDevice")
        XCTAssertEqual(AppWritebackClient.todoDeletePath, "tables:deleteTodoFromDevice")
        XCTAssertEqual(AppWritebackClient.todoRestorePath, "tables:restoreTodoFromDevice")
        let payload = try TodoDeviceWritePayload(LegacyTodoDTO(
            id: "fresh-task",
            title: "Pack lunch",
            project: "School",
            area: "Family",
            dueDate: "2026-08-26",
            priority: 2,
            flag: true,
            owner: FamilyMember.mason.rawValue,
            createdAt: "2026-08-26T12:00:00.000Z",
            updatedAt: "2026-08-26T12:00:00.000Z",
        ))
        let args = try AppWritebackClient.todoUpsertArguments(
            payload,
            activeProfile: .mason,
            operation: .create,
            baseUpdatedAtMs: nil,
            deviceID: "device-id",
            deviceToken: "device-token",
        )

        XCTAssertEqual(args["activeProfile"] as? String, "mason")
        XCTAssertEqual(args["owner"] as? String, "mason")
        XCTAssertEqual(args["sourceFile"] as? String, "todos")
        XCTAssertEqual(args["operation"] as? String, "create")
        XCTAssertNil(args["baseUpdatedAtMs"])
        let todo = try XCTUnwrap(args["todo"] as? [String: Any])
        XCTAssertEqual(
            Set(todo.keys),
            Set([
                "id", "owner", "title", "done", "flagged", "project", "area", "due", "priority",
                "createdAt", "updatedAt",
            ]),
        )
        XCTAssertEqual(
            todo["priority"] as? [String: String],
            ConvexTaggedInt64Encoder.encode(2),
        )
        XCTAssertNil(todo["category"])
        XCTAssertNil(todo["assignee"])
        XCTAssertNil(todo["updatedAtMs"])
    }

    func testTaskUpdateRequiresAndEchoesExactAuthoritativeRevision() throws {
        let revision = 1_777_777_777_777.0
        let payload = try TodoDeviceWritePayload(LegacyTodoDTO(
            id: "existing-task",
            title: "Updated",
            owner: FamilyMember.rachel.rawValue,
            updatedAtMs: revision,
        ))
        let args = try AppWritebackClient.todoUpsertArguments(
            payload,
            activeProfile: .rachel,
            operation: .update,
            baseUpdatedAtMs: revision,
            deviceID: "device-id",
            deviceToken: "device-token",
        )

        XCTAssertEqual(args["operation"] as? String, "update")
        XCTAssertEqual(args["baseUpdatedAtMs"] as? Double, revision)
        XCTAssertThrowsError(try AppWritebackClient.todoUpsertArguments(
            payload,
            activeProfile: .rachel,
            operation: .update,
            baseUpdatedAtMs: nil,
            deviceID: "device-id",
            deviceToken: "device-token",
        )) { error in
            Self.assertRemoteCode(error, .revisionRequired)
        }
        XCTAssertThrowsError(try AppWritebackClient.todoUpsertArguments(
            payload,
            activeProfile: .rachel,
            operation: .update,
            baseUpdatedAtMs: 1.5,
            deviceID: "device-id",
            deviceToken: "device-token",
        )) { error in
            Self.assertRemoteCode(error, .validationFailed)
        }
    }

    func testDeleteAndRestoreSendOnlyIdentityEchoesAndRevision() throws {
        let revision = 1_888_888_888_888.0
        let delete = try AppWritebackClient.todoDeleteArguments(
            id: "task-1",
            activeProfile: .maddox,
            owner: .maddox,
            baseUpdatedAtMs: revision,
            deviceID: "device-id",
            deviceToken: "device-token",
        )
        let restore = try AppWritebackClient.todoRestoreArguments(
            id: "task-1",
            activeProfile: .maddox,
            owner: .maddox,
            baseUpdatedAtMs: revision,
            deviceID: "device-id",
            deviceToken: "device-token",
        )

        let expectedKeys = Set([
            "deviceId", "deviceToken", "activeProfile", "owner", "sourceFile", "entityId", "baseUpdatedAtMs",
        ])
        XCTAssertEqual(Set(delete.keys), expectedKeys)
        XCTAssertEqual(Set(restore.keys), expectedKeys)
        XCTAssertNil(restore["todo"], "Restore must use the server-owned capsule.")
        XCTAssertEqual(restore["baseUpdatedAtMs"] as? Double, revision)
    }

    func testLegacyRevisionlessDeleteAndRestoreFailClosed() {
        for builder in [AppWritebackClient.todoDeleteArguments, AppWritebackClient.todoRestoreArguments] {
            XCTAssertThrowsError(try builder(
                "legacy-task",
                .victor,
                .victor,
                nil,
                "device-id",
                "device-token",
            )) { error in
                Self.assertRemoteCode(error, .revisionRequired)
            }
        }
    }

    func testTaskOwnerEchoMustMatchTheActiveProfile() throws {
        let payload = try TodoDeviceWritePayload(LegacyTodoDTO(
            id: "private-task",
            title: "Private",
            owner: FamilyMember.mason.rawValue,
        ))
        XCTAssertThrowsError(try AppWritebackClient.todoUpsertArguments(
            payload,
            activeProfile: .victor,
            operation: .create,
            baseUpdatedAtMs: nil,
            deviceID: "device-id",
            deviceToken: "device-token",
        )) { error in
            Self.assertRemoteCode(error, .ownerMismatch)
        }
    }

    func testTaskRemoteErrorsKeepSecurityAndConflictCodes() {
        XCTAssertEqual(
            AppWritebackClient.remoteErrorCode(from: [
                "code": "PROFILE_BINDING_REQUIRED",
                "message": "masked",
            ]),
            .profileBindingRequired,
        )
        XCTAssertEqual(
            AppWritebackClient.remoteErrorCode(from: "{\"code\":\"REVISION_REQUIRED\",\"message\":\"masked\"}"),
            .revisionRequired,
        )
        XCTAssertNil(AppWritebackClient.remoteErrorCode(from: ["code": "UNKNOWN_SERVER_CODE"]))

        XCTAssertEqual(
            ConvexWriteResult.classify(AppWritebackError.remote(.profileBindingRequired)).diagnosticCode,
            "PROFILE_BINDING_REQUIRED",
        )
        XCTAssertEqual(
            ConvexWriteResult.classify(AppWritebackError.remote(.revisionRequired)).diagnosticCode,
            "REVISION_REQUIRED",
        )
        XCTAssertEqual(
            ConvexWriteResult.classify(AppWritebackError.remote(.entityConflict)),
            .failed(.staleWrite),
        )
    }

    @MainActor
    func testTaskContractFailuresAreNeverRetried() async {
        let errors: [(AppWritebackError, ConvexWriteResult)] = [
            (.remote(.profileBindingRequired), .failed(.profileBindingRequired)),
            (.remote(.revisionRequired), .failed(.revisionRequired)),
            (.remote(.entityConflict), .failed(.staleWrite)),
        ]
        for (error, expected) in errors {
            var attempts = 0
            let result = await AppWriteSyncService.withRetry(
                label: "task contract",
                maxRetryCount: 2,
                retryDelayNanoseconds: 0,
            ) {
                attempts += 1
                throw error
            }
            XCTAssertEqual(result, expected)
            XCTAssertEqual(attempts, 1)
        }
    }

    @MainActor
    func testTransportRetryKeepsTheSameTaskPayloadAndRevision() async throws {
        let payload = try TodoDeviceWritePayload(LegacyTodoDTO(
            id: "retry-task",
            title: "Retry exactly",
            owner: FamilyMember.mason.rawValue,
        ))
        let arguments = try AppWritebackClient.todoUpsertArguments(
            payload,
            activeProfile: .mason,
            operation: .update,
            baseUpdatedAtMs: 42,
            deviceID: "device-id",
            deviceToken: "device-token",
        )
        var attempts: [[String: Any]] = []
        let result = await AppWriteSyncService.withRetry(
            label: "task retry",
            maxRetryCount: 1,
            retryDelayNanoseconds: 0,
        ) {
            attempts.append(arguments)
            if attempts.count == 1 { throw URLError(.timedOut) }
        }

        XCTAssertEqual(result, .ok)
        XCTAssertEqual(attempts.count, 2)
        XCTAssertEqual(
            try JSONSerialization.data(withJSONObject: attempts[0]),
            try JSONSerialization.data(withJSONObject: attempts[1]),
        )
    }

    private static func assertRemoteCode(
        _ error: Error,
        _ expected: AppWritebackRemoteErrorCode,
        file: StaticString = #filePath,
        line: UInt = #line,
    ) {
        guard case let AppWritebackError.remote(actual) = error else {
            return XCTFail("Expected remote task error, received \(error)", file: file, line: line)
        }
        XCTAssertEqual(actual, expected, file: file, line: line)
    }
}
