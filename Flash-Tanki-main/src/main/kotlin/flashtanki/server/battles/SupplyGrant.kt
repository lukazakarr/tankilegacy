package flashtanki.server.battles

import mu.KotlinLogging

private val mapSupplyLogger = KotlinLogging.logger("MapSupplyActivate")

/**
 * Map bonus box → always activate that supply (bypasses gray / shared delay).
 * Does not consume garage inventory.
 */
suspend fun BattleTank.activateSupplyFromMapBox(inventoryId: String) {
  val ok = supplySystem.tryActivate(
    item = inventoryId,
    consumeInventory = false,
    sendCountDecrement = false
  )
  mapSupplyLogger.info {
    "Map box $inventoryId for ${player.user.username}: ${if (ok) "activated" else "failed"}"
  }
}
