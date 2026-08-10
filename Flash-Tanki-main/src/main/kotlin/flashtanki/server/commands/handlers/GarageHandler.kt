package flashtanki.server.commands.handlers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mu.KotlinLogging
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import flashtanki.server.HibernateUtils
import flashtanki.server.battles.BattleProperty
import java.util.*
import flashtanki.server.client.*
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandHandler
import flashtanki.server.commands.CommandName
import flashtanki.server.commands.ICommandHandler
import flashtanki.server.ISocketServer
import flashtanki.server.garage.*
import flashtanki.server.garage.lootbox.LootboxPrizeService

/*
Switch to garage from battle:
-> switch_garage
<- change_layout_state [GARAGE]
<- unload_battle
-> i_exit_from_battle
<- init_messages
* load garage resources *
<- init_garage_items [{"items":[...]}]
-> get_garage_data
<- init_market [{"items":[...]}]
<- end_layout_switch [garage, garage]
<- init_mounted_item [hunter_m0, 227169]
<- init_mounted_item [railgun_m0, 906685]
<- init_mounted_item [green_m0, 966681]
*/

class GarageHandler : ICommandHandler, KoinComponent {
  private val logger = KotlinLogging.logger { }

  private val marketRegistry by inject<IGarageMarketRegistry>()
  private val socketServer by inject<ISocketServer>()
  private val userRepository by inject<IUserRepository>()

  @CommandHandler(CommandName.TryMountPreviewItem)
  suspend fun tryMountPreviewItem(socket: UserSocket, item: String) {
    Command(CommandName.MountItem, item, false.toString()).send(socket)
  }

  @CommandHandler(CommandName.TryMountItem)
  suspend fun tryMountItem(socket: UserSocket, rawItem: String) {
    val user = socket.user ?: throw Exception("No User")

    val item = rawItem.substringBeforeLast("_")
    val marketItem = marketRegistry.get(item)
    val currentItem = user.items.firstOrNull { userItem -> userItem.marketItem.id == item }

    logger.debug { "Trying to mount ${marketItem.id}..." }

    if(currentItem == null) {
      logger.debug { "Player ${user.username} (${user.id}) tried to mount not owned item: ${marketItem.id}" }
      return
    }

    when(currentItem) {
      is ServerGarageUserItemWeapon -> user.equipment.weapon = currentItem
      is ServerGarageUserItemHull   -> user.equipment.hull = currentItem
      is ServerGarageUserItemPaint  -> user.equipment.paint = currentItem
      is ServerGarageUserItemResistance  -> user.equipment.resistance = currentItem

      else                          -> {
        logger.debug { "Player ${user.username} (${user.id}) tried to mount invalid item: ${marketItem.id} (${currentItem::class.simpleName})" }
        return
      }
    }

    val entityManager = HibernateUtils.createEntityManager()
    try {
      entityManager.transaction.begin()
      withContext(Dispatchers.IO) {
        entityManager
          .createQuery("UPDATE User SET equipment = :equipment WHERE id = :id")
          .setParameter("equipment", user.equipment)
          .setParameter("id", user.id)
          .executeUpdate()
      }
      entityManager.transaction.commit()
    } catch(error: Exception) {
      if(entityManager.transaction.isActive) {
        entityManager.transaction.rollback()
      }
      throw error
    } finally {
      if(entityManager.isOpen) {
        entityManager.close()
      }
    }

    val player = socket.battlePlayer
    if(player != null) {
      if(!player.battle.properties[BattleProperty.RearmingEnabled]) {
        logger.warn { "Player ${player.user.username} attempted to change equipment in battle with disabled rearming" }
        return
      }
      when(currentItem) {
        is ServerGarageUserItemWeapon -> socket.weaponDelayMount = 15.minutes.inWholeSeconds.toInt()
        is ServerGarageUserItemHull   -> socket.hullDelayMount = 15.minutes.inWholeSeconds.toInt()
        is ServerGarageUserItemResistance  -> socket.colormapDelayMount = 15.minutes.inWholeSeconds.toInt()

        else                          -> {
          return
        }
      }
      if (socket.weaponDelayMount > 0) {
        val timer1 = Timer()
        val task1 = object : TimerTask() {
          override fun run() {
            socket.weaponDelayMount--

            if (socket.weaponDelayMount <= 0) {
              socket.weaponDelayMount = 0
              timer1.cancel()
            }
          }
        }

        timer1.scheduleAtFixedRate(task1, 0, 1200)
      }
      if (socket.hullDelayMount > 0) {
        val timer2 = Timer()
        val task2 = object : TimerTask() {
          override fun run() {
            socket.hullDelayMount--

            if (socket.hullDelayMount <= 0) {
              socket.hullDelayMount = 0
              timer2.cancel()
            }
          }
        }

        timer2.scheduleAtFixedRate(task2, 0, 1200)
      }
      if (socket.colormapDelayMount > 0) {
        val timer3 = Timer()
        val task3 = object : TimerTask() {
          override fun run() {
            socket.colormapDelayMount--

            if (socket.colormapDelayMount <= 0) {
              socket.colormapDelayMount = 0
              timer3.cancel()
            }
          }
        }

        timer3.scheduleAtFixedRate(task3, 0, 1200)
      }
      player.equipmentChanged = true
    }

    Command(CommandName.MountItem, currentItem.mountName, true.toString()).send(socket)
  }
  
  //TODO(TitanoMachina) код подарков тут
  @CommandHandler(CommandName.PurchasePresent)
  suspend fun purchasePresent(socket: UserSocket, nameTo: String, idPres: String, text: String) {
     val player = if(nameTo != null) socketServer.players.find { it.user?.username == nameTo } else socket
     val user = userRepository.getUser(nameTo) ?: return
     if (player?.screen != Screen.Battle) {
       Command(CommandName.ShowPresentsAlert).send(player ?: socket)
     }
    user.items += listOf(ServerGarageUserItemPresent(user, idPres))
    userRepository.updateUser(user)
  }

  @CommandHandler(CommandName.OpenLootboxServer)
  suspend fun openLootboxServer(socket: UserSocket, count: Int) {
    val selfUser = socket.user ?: throw Exception("No User")
    val lootboxItem = selfUser.items.singleOrNull { userItem ->
      userItem is ServerGarageUserItemLootbox && userItem.marketItem.id == "lootbox"
    } as? ServerGarageUserItemLootbox

    lootboxItem?.let {
      if(it.count > 0) {
        it.count -= count

        val entityManager = HibernateUtils.createEntityManager()
        try {
          entityManager.transaction.begin()
          entityManager.merge(it)
          entityManager.transaction.commit()
        } catch(error: Exception) {
          entityManager.transaction.rollback()
          throw Exception("Error while updating garage item count", error)
        } finally {
          entityManager.close()
        }
      }
    }
    val rewards = LootboxPrizeService().getRandomReward(socket, count)
    Command(CommandName.OpenLootboxClient, rewards.toJson()).send(socket)

    // Do NOT UnloadGarage here — it tears down the garage mid-animation and can
    // leave the client stuck. Inventory is reloaded next time the player opens garage.
    socket.updateCrystals()
  }
  
  @CommandHandler(CommandName.SetShowGoldAuthor)
  suspend fun setShowGoldAuthor(socket: UserSocket, show: Boolean) {
     socket.showGoldAuthor = show
  }

  // TODO(Assasans): Code repeating
  @CommandHandler(CommandName.TryBuyItem)
  suspend fun tryBuyItem(socket: UserSocket, rawItem: String, count: Int) =
    tryBuyItemInternal(socket, rawItem, count, false)

  private fun abortPurchase(
    entityManager: jakarta.persistence.EntityManager,
    user: User,
    addedItem: ServerGarageUserItem?
  ) {
    if(entityManager.transaction.isActive) {
      entityManager.transaction.rollback()
    }
    if(addedItem != null) {
      user.items.remove(addedItem)
    }
  }

  private fun canCharge(user: User, price: Int, fromKit: Boolean, itemId: String): Boolean {
    if(fromKit || price <= 0) return true
    if(user.crystals < price) {
      logger.debug {
        "Player ${user.username} (${user.id}) tried to buy item: $itemId ($price crystals), but does not have enough crystals (user: ${user.crystals} crystals, delta: ${user.crystals - price} crystals)"
      }
      return false
    }
    user.crystals -= price
    return true
  }

  private suspend fun tryBuyItemInternal(socket: UserSocket, rawItem: String, count: Int, fromKit: Boolean): Boolean {
    val user = socket.user ?: throw Exception("No User")

    if(count < 1) {
      logger.debug { "Player ${user.username} (${user.id}) tried to buy invalid count of items: $count" }
      return false
    }

    // XT skin purchase must run before market id parsing (smoky_xt -> parent smoky)
    if(!fromKit && rawItem.endsWith("_xt")) {
      val parentId = rawItem.removeSuffix("_xt")
      val parentItem = user.items.firstOrNull { it.marketItem.id == parentId } as? ServerGarageUserItemWithModification
      if(parentItem == null || (!parentItem.xtUnlocked && !MicroUpgrades.isFullyUpgraded(parentItem))) {
        logger.debug { "XT skin $rawItem locked until micro-upgrades complete" }
        return false
      }
      if(user.ownedSkins.contains(rawItem)) return false
      val entityManagerXt = HibernateUtils.createEntityManager()
      try {
        entityManagerXt.transaction.begin()
        val xtPrice = 5000
        if(user.crystals < xtPrice) {
          entityManagerXt.transaction.rollback()
          return false
        }
        user.crystals -= xtPrice
        user.ownedSkins.add(rawItem)
        entityManagerXt.merge(user)
        entityManagerXt.transaction.commit()
        userRepository.updateUser(user)
        Command(CommandName.BuyItem, BuyItemResponseData(itemId = rawItem, count = 1).toJson()).send(socket)
        socket.updateCrystals()
        if(socket.screen == Screen.Garage) {
          Command(CommandName.UnloadGarage).send(socket)
          socket.initGarage()
        }
        return true
      } catch(error: Exception) {
        if(entityManagerXt.transaction.isActive) entityManagerXt.transaction.rollback()
        logger.error(error) { "XT purchase failed for $rawItem" }
        return false
      } finally {
        if(entityManagerXt.isOpen) entityManagerXt.close()
      }
    }

    val entityManager = HibernateUtils.createEntityManager()
    entityManager.transaction.begin()

    val item = rawItem.substringBeforeLast("_")
    val modIndex = rawItem.substringAfterLast("_m").toIntOrNull() ?: -1
    val marketItem = marketRegistry.get(item)
    // firstOrNull: duplicate rows must not crash garage/kit flows
    var currentItem = user.items.firstOrNull { userItem -> userItem.marketItem.id == item }

    var isNewItem = false
    var didPurchase = false
    var addedItem: ServerGarageUserItem? = null

    try {
      when(marketItem) {
        is ServerGarageItemWeapon -> {
          if(currentItem == null) {
            currentItem = ServerGarageUserItemWeapon(user, marketItem.id, 0)
            user.items.add(currentItem)
            addedItem = currentItem
            isNewItem = true

            val price = currentItem.modification.price
            if(!canCharge(user, price, fromKit, marketItem.id)) {
              abortPurchase(entityManager, user, addedItem)
              return false
            }

            logger.debug { "Bought weapon ${marketItem.id} (fromKit=$fromKit, $price crystals)" }
            didPurchase = true
          }
        }

        is ServerGarageItemHull   -> {
          if(currentItem == null) {
            currentItem = ServerGarageUserItemHull(user, marketItem.id, 0)
            user.items.add(currentItem)
            addedItem = currentItem
            isNewItem = true

            val price = currentItem.modification.price
            if(!canCharge(user, price, fromKit, marketItem.id)) {
              abortPurchase(entityManager, user, addedItem)
              return false
            }

            logger.debug { "Bought hull ${marketItem.id} (fromKit=$fromKit, $price crystals)" }
            didPurchase = true
          }
        }

        is ServerGarageItemPaint  -> {
          if(currentItem == null) {
            currentItem = ServerGarageUserItemPaint(user, marketItem.id)
            user.items.add(currentItem)
            addedItem = currentItem
            isNewItem = true

            val price = currentItem.marketItem.price
            if(!canCharge(user, price, fromKit, marketItem.id)) {
              abortPurchase(entityManager, user, addedItem)
              return false
            }

            logger.debug { "Bought paint ${marketItem.id} (fromKit=$fromKit, $price crystals)" }
            didPurchase = true
          }
        }

        is ServerGarageItemResistance  -> {
          if(currentItem == null) {
            currentItem = ServerGarageUserItemResistance(user, marketItem.id)
            user.items.add(currentItem)
            addedItem = currentItem
            isNewItem = true

            val price = currentItem.marketItem.price
            if(!canCharge(user, price, fromKit, marketItem.id)) {
              abortPurchase(entityManager, user, addedItem)
              return false
            }

            logger.debug { "Bought resist ${marketItem.id} (fromKit=$fromKit, $price crystals)" }
            didPurchase = true
          }
        }

        is ServerGarageItemSupply -> {
          when(marketItem.id) {
            "1000_scores" -> {
              val price = marketItem.price * count
              if(!canCharge(user, price, fromKit, marketItem.id)) {
                abortPurchase(entityManager, user, null)
                return false
              }
              user.score += 1000 * count
              socket.updateScore()

              logger.debug { "Bought ${marketItem.id} (count: $count, ${count * 1000} XP, fromKit=$fromKit)" }
              didPurchase = true
            }

            else          -> {
              if(currentItem == null) {
                currentItem = ServerGarageUserItemSupply(user, marketItem.id, count)
                user.items.add(currentItem)
                addedItem = currentItem
                isNewItem = true
              } else {
                val supplyItem = currentItem as ServerGarageUserItemSupply
                supplyItem.count += count

                withContext(Dispatchers.IO) {
                  entityManager
                    .createQuery("UPDATE ServerGarageUserItemSupply SET count = :count WHERE id = :id")
                    .setParameter("count", supplyItem.count)
                    .setParameter("id", supplyItem.id)
                    .executeUpdate()
                }
              }

              val price = currentItem.marketItem.price * count
              if(!canCharge(user, price, fromKit, marketItem.id)) {
                if(isNewItem) {
                  abortPurchase(entityManager, user, addedItem)
                } else {
                  // revert in-memory count bump; DB update rolls back with transaction
                  (currentItem as ServerGarageUserItemSupply).count -= count
                  abortPurchase(entityManager, user, null)
                }
                return false
              }

              val supplyCount = (currentItem as ServerGarageUserItemSupply).count
              socket.battlePlayer?.let { battlePlayer ->
                Command(
                  CommandName.SetItemCount,
                  marketItem.id,
                  supplyCount.toString()
                ).send(battlePlayer)
              }

              logger.debug { "Bought supply ${marketItem.id} (count: $count, fromKit=$fromKit)" }
              didPurchase = true
            }
          }
        }

        else                      -> {
          logger.warn { "Buying item ${marketItem::class.simpleName} is not implemented" }
          abortPurchase(entityManager, user, null)
          return false
        }
      }

      if(isNewItem) {
        if(fromKit && modIndex >= 0 && currentItem is ServerGarageUserItemWithModification)
          currentItem.modificationIndex = modIndex

        entityManager.persist(currentItem)
      }

      // XT skin purchase handled at start of tryBuyItemInternal

      if(!isNewItem && currentItem is ServerGarageUserItemWithModification) {
        // Classic M0→M1→M2→M3. Prefer shop target mod; if client re-sends the
        // already-owned mod id (common after a stale garage UI), buy next M.
        val targetMod = when {
          fromKit && modIndex >= 0 -> modIndex.coerceAtMost(3)
          modIndex > currentItem.modificationIndex -> modIndex.coerceAtMost(3)
          currentItem.modificationIndex < 3 -> currentItem.modificationIndex + 1
          else -> currentItem.modificationIndex
        }
        if(targetMod > currentItem.modificationIndex) {
          val oldModification = currentItem.modificationIndex
          val prevMod = currentItem.modificationIndex
          currentItem.modificationIndex = prevMod + 1
          val price = currentItem.modification.price
          currentItem.modificationIndex = prevMod
          if(!canCharge(user, price, fromKit, marketItem.id)) {
            abortPurchase(entityManager, user, null)
            return false
          }
          currentItem.modificationIndex = targetMod
          currentItem.microUpgradeLevelsJson = null
          currentItem.xtUnlocked = false
          entityManager.merge(currentItem)
          didPurchase = true

          logger.debug { "Upgraded ${marketItem.id} modification: M${oldModification} -> M${currentItem.modificationIndex} (fromKit=$fromKit)" }
        }
      }

      if(!didPurchase) {
        abortPurchase(entityManager, user, null)
        logger.debug { "No-op purchase for $rawItem (already owned / maxed)" }
        return false
      }

      entityManager.transaction.commit()
      entityManager.entityManagerFactory.cache.evictAll()

      if(!fromKit) {
        userRepository.updateUser(user)

        Command(
          CommandName.BuyItem,
          BuyItemResponseData(
            itemId = marketItem.id,
            count = if(marketItem is ServerGarageItemSupply) count else 1
          ).toJson()
        ).send(socket)

        socket.updateCrystals()

        try {
          tryMountItem(socket, currentItem?.mountName ?: rawItem)
        } catch(error: Exception) {
          logger.warn(error) { "Mount after buy failed for ${marketItem.id}" }
        }
      }

      return true
    } catch(error: Exception) {
      abortPurchase(entityManager, user, addedItem)
      logger.error(error) { "Error while processing purchase of $rawItem" }
      return false
    } finally {
      if(entityManager.isOpen) {
        entityManager.close()
      }
    }
  }

  @CommandHandler(CommandName.TryUpgradeProperty)
  suspend fun tryUpgradeProperty(socket: UserSocket, itemId: String, property: String) {
    // Micro-upgrades permanently removed — reject all upgrade purchase/calc hooks.
    logger.debug { "Rejected try_upgrade_property for $itemId/$property (MU disabled)" }
    Command(CommandName.ShowAlert, "Micro-upgrades have been removed. Buy the next modification instead.").send(socket)
  }

  /*
  SENT    : garage;kitBought;universal_soldier_m0
  SENT    : garage;try_mount_item;railgun_m0
  ...
  */
  @CommandHandler(CommandName.TryBuyKit)
  suspend fun tryBuyKit(socket: UserSocket, rawItem: String) {
    val user = socket.user ?: throw Exception("No User")

    val item = rawItem.substringBeforeLast("_")
    val marketItem = marketRegistry.get(item)

    if(marketItem !is ServerGarageItemKit) return

    val kitPrice = marketItem.price
    if(user.crystals < kitPrice) {
      logger.debug {
        "Player ${user.username} (${user.id}) tried to buy kit ${marketItem.id} ($kitPrice crystals), but does not have enough crystals (user: ${user.crystals})"
      }
      return
    }

    logger.debug { "Trying to buy kit ${marketItem.id} for $kitPrice crystals..." }

    // Charge kit once; grant contents without per-item prices (avoids mid-kit crystal abort + phantom items).
    user.crystals -= kitPrice

    val granted = mutableListOf<String>()
    marketItem.kit.items.forEach { kitItem ->
      if(tryBuyItemInternal(socket, kitItem.id, kitItem.count, true)) {
        granted.add(kitItem.id)
      }
    }
    marketItem.kit.gift.forEach { giftItem ->
      val giftId = if(giftItem.id.contains("_m")) giftItem.id else "${giftItem.id}_m0"
      if(tryBuyItemInternal(socket, giftId, giftItem.count, true)) {
        granted.add(giftId)
      }
    }

    userRepository.updateUser(user)
    socket.updateCrystals()

    granted.forEach { grantedId ->
      try {
        tryMountItem(socket, grantedId)
      } catch(error: Exception) {
        logger.warn(error) { "Mount after kit buy failed for $grantedId" }
      }
    }

    logger.debug { "Kit ${marketItem.id} granted ${granted.size} items" }
  }
}
