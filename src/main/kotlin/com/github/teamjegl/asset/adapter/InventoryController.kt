package com.github.teamjegl.asset.adapter

import com.github.teamjegl.asset.application.InventoryService
import com.github.teamjegl.asset.domain.AssetFailure
import com.github.teamjegl.asset.domain.InventoryItem
import com.github.teamjegl.asset.domain.InventoryItemPage
import com.github.teamjegl.asset.domain.ItemStatus
import com.github.teamjegl.asset.domain.parseUuidV7
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/me/inventory")
class InventoryController(
    private val inventoryService: InventoryService,
) {
    @GetMapping
    fun listMyInventory(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
        @RequestParam(required = false) status: String?,
    ): ResponseEntity<InventoryItemPage> {
        val ownerId = parseUuidV7(jwt.subject)
        val parsedStatus =
            status?.let { raw ->
                ItemStatus.entries.firstOrNull { it.name == raw } ?: throw AssetFailure("VALIDATION_FAILED")
            }
        val page = inventoryService.listMyInventory(ownerId, cursor, limit, parsedStatus)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page)
    }

    @GetMapping("/{itemId}")
    fun getMyItem(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable itemId: String,
    ): ResponseEntity<InventoryItem> {
        val item = inventoryService.getMyItem(parseUuidV7(jwt.subject), parseUuidV7(itemId))
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(item)
    }

    @PostMapping("/{itemId}/lock")
    fun lockMyItem(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable itemId: String,
    ): ResponseEntity<InventoryItem> {
        val item = inventoryService.lockMyItem(parseUuidV7(jwt.subject), parseUuidV7(itemId))
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(item)
    }

    @DeleteMapping("/{itemId}/lock")
    fun unlockMyItem(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable itemId: String,
    ): ResponseEntity<InventoryItem> {
        val item = inventoryService.unlockMyItem(parseUuidV7(jwt.subject), parseUuidV7(itemId))
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(item)
    }
}
