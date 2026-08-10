package flashtanki.server.commands.handlers

import mu.KotlinLogging
import org.koin.core.component.KoinComponent
import flashtanki.server.HibernateUtils
import flashtanki.server.battles.BattleProperty
import flashtanki.server.client.UserSocket
import flashtanki.server.client.send
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandHandler
import flashtanki.server.commands.CommandName
import flashtanki.server.commands.ICommandHandler
import flashtanki.server.garage.ServerGarageUserItemSupply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Garage hotkeys + map bonus pickup entry points.
 * All cooldown / HUD timing lives in [flashtanki.server.battles.supply.TankSupplySystem].
 */
class BattleSupplyHandler : ICommandHandler, KoinComponent {
  private val logger = KotlinLogging.logger { }

  @CommandHandler(CommandName.ActivateItem)
  suspend fun activateItem(socket: UserSocket, item: String) {
    val user = socket.user ?: throw Exception("No User")
    val player = socket.battlePlayer ?: throw Exception("No BattlePlayer")
    val tank = player.tank ?: throw Exception("No Tank")

    if (player.battle.properties[BattleProperty.WithoutSupplies]) return

    val supplyItem = user.items.singleOrNull { userItem ->
      userItem is ServerGarageUserItemSupply && userItem.id.itemName == item
    } as? ServerGarageUserItemSupply

    if (supplyItem == null || supplyItem.count <= 0) {
      Command(CommandName.SetItemCount, item, (supplyItem?.count ?: 0).toString()).send(socket)
      return
    }

    val ok = tank.supplySystem.tryActivate(
      item = item,
      consumeInventory = true,
      sendCountDecrement = true
    )
    if (!ok) return

    supplyItem.count -= 1
    val entityManager = HibernateUtils.createEntityManager()
    try {
      entityManager.transaction.begin()
      withContext(Dispatchers.IO) {
        entityManager
          .createQuery("UPDATE ServerGarageUserItemSupply SET count = :count WHERE id = :id")
          .setParameter("count", supplyItem.count)
          .setParameter("id", supplyItem.id)
          .executeUpdate()
      }
      entityManager.transaction.commit()
    } catch (error: Exception) {
      entityManager.transaction.rollback()
      throw Exception("Error while updating supply item count", error)
    } finally {
      entityManager.close()
    }
  }

  @CommandHandler(CommandName.ThrowSmoke)
  suspend fun throwSmoke(socket: UserSocket, x: String, y: String, z: String) {
    // Throw-smoke supply removed — keep command registered.
  }

  @CommandHandler(CommandName.TryActivateBonus)
  suspend fun tryActivateBonus(socket: UserSocket, key: String) {
    val player = socket.battlePlayer ?: throw Exception("No BattlePlayer")
    val tank = player.tank ?: throw Exception("No Tank")
    val battle = player.battle

    val type = key.substringBeforeLast("_")
    val id = key.substringAfterLast("_").toInt()

    val bonus = battle.bonusProcessor.bonuses[id]
    if (bonus == null) {
      logger.warn { "Attempt to activate missing bonus: $type@$id" }
      return
    }

    if (bonus.type.bonusKey != type) {
      logger.warn { "Attempt to activate bonus ($id) with wrong type. Actual: ${bonus.type}, received $type" }
    }

    battle.bonusProcessor.activate(bonus, tank)
  }
}
