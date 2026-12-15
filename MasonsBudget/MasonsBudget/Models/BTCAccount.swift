// Mason's Budget App — BTC account model
// Mirrors Bitcoin account rows and the surviving balance-snapshot blob.
// Each account: Strike, River, CashApp, Multisig, Zeus, etc.

import Foundation
import SwiftData

@Model
final class BTCAccount {
    /// SwiftData identity is the same composite used by the server. Keeping
    /// `key` bare preserves the wire contract and the picker display.
    var identity: String = ""
    var key: String
    var label: String
    var custody: BTCCustody
    var btc: Decimal
    var fiat: Decimal
    var owner: String
    var lastUpdated: Date

    func usdValue(liveBTCPrice: Decimal? = BTCPriceService.storedPrice) -> Decimal {
        if let liveBTCPrice, liveBTCPrice > 0 {
            return btc * liveBTCPrice
        }
        return fiat > 0 ? fiat : 0
    }

    init(
        key: String,
        label: String,
        custody: BTCCustody,
        btc: Decimal,
        fiat: Decimal = 0,
        owner: FamilyMember,
        lastUpdated: Date = .now,
    ) {
        identity = Self.identity(owner: owner, key: key)
        self.key = key
        self.label = label
        self.custody = custody
        self.btc = btc
        self.fiat = fiat
        self.owner = owner.rawValue
        self.lastUpdated = lastUpdated
    }

    static func identity(owner: FamilyMember, key: String) -> String {
        "\(owner.rawValue):\(key)"
    }

    var ownerMember: FamilyMember {
        get { FamilyMember(rawValue: owner) ?? .victor }
        set {
            owner = newValue.rawValue
            identity = Self.identity(owner: newValue, key: key)
        }
    }
}
