package com.github.teamjegl.asset

import org.springframework.boot.context.properties.ConfigurationProperties
import java.util.UUID

/**
 * Configuration properties for asset-service.
 *
 * Pending policy decisions (x-pending-decision: Q-26, Q-36, D-B16) are never hardcoded in domain logic;
 * feature flags default to false (OFF) and allowlists default to empty.
 */
@ConfigurationProperties("asset")
data class AssetProperties(
    val security: SecurityProperties = SecurityProperties(),
    val adminItemGrant: AdminItemGrantProperties = AdminItemGrantProperties(),
    val currency: CurrencyProperties = CurrencyProperties(),
    val wallet: WalletProperties = WalletProperties(),
) {
    data class SecurityProperties(
        val issuer: String = "",
        val jwkSetUri: String = "",
        val audience: String = "asset-service",
    )

    data class AdminItemGrantProperties(
        /** Feature flag `asset.admin-item-grant` (D-V41-99). Default OFF. */
        val enabled: Boolean = false,
        /** Server allowlist of grantable definition IDs (Q-36 pending). Default empty. */
        val allowedDefinitionIds: Set<UUID> = emptySet(),
    )

    data class CurrencyProperties(
        /** Internal base currency identifier (D-V41-116: keep POINT internally). */
        val defaultCode: String = "POINT",
        /** Display name of the base currency (D-V41-116 / Q-26: G). */
        val defaultDisplayName: String = "G",
    )

    data class WalletPermission(
        val clientId: String,
        val currencyId: String,
        val reasonCode: String,
    )

    data class WalletProperties(
        val issuancePermissions: Set<WalletPermission> = emptySet(),
        val debitPermissions: Set<WalletPermission> = emptySet(),
        val internalApi: FeatureFlag = FeatureFlag(),
        /** D-V41-118 (Q-36): real-currency transfer remains OFF; only 0-amount virtual ledger is permitted. */
        val realCurrencyTransfer: FeatureFlag = FeatureFlag(),
    ) {
        /** Balance-changing commands run only while both wallet flags are ON (asset-core-v0.2.0). */
        fun mutationsEnabled(): Boolean = internalApi.enabled && realCurrencyTransfer.enabled
    }

    data class FeatureFlag(
        val enabled: Boolean = false,
    )
}
