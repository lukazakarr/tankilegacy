package flashtanki.server.garage.lootbox

import com.squareup.moshi.Json
import java.math.BigInteger
import org.koin.core.component.KoinComponent
import kotlin.random.Random
import flashtanki.server.HibernateUtils
import flashtanki.server.client.*
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.garage.*
import flashtanki.server.utils.LocalizedString
import jakarta.persistence.EntityNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.component.inject

data class Prize(
    val name: LocalizedString,
    val rarity: String,
    val preview: Int,
    val id: String
)

class LootboxPrizeService : KoinComponent {
    private val prizes = listOf(
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "3500 crystals pack", SocketLocale.Russian to "Пакет 3500 кристаллов")), rarity = "COMMON", preview = 60285, id = "crystals_3500"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "125 Double Damage set", SocketLocale.Russian to "Набор 125 двойного урона")), rarity = "COMMON", preview = 71623, id = "doubledamage_125"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "125 Dobule Armor set", SocketLocale.Russian to "Набор 125 повышенной защиты")), rarity = "COMMON", preview = 824173, id = "armor_125"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "125 Speed Boosts set", SocketLocale.Russian to "Набор 125 ускорений")), rarity = "COMMON", preview = 153187, id = "n2o_125"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "125 Mines set", SocketLocale.Russian to "Набор 125 мин")), rarity = "COMMON", preview = 504646, id = "mine_125"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "10.000 crystals pack", SocketLocale.Russian to "Пакет 10 000 кристаллов")), rarity = "UNCOMMON", preview = 60286, id = "crystals_10000"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "125 Repair Kits set", SocketLocale.Russian to "Набор 125 ремкомплектов")), rarity = "UNCOMMON", preview = 716566, id = "health_125"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "100 of All Supplies pack", SocketLocale.Russian to "Комплект 100 всех припасов")), rarity = "UNCOMMON", preview = 60287, id = "allsupplies_100"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Moonwalker paint", SocketLocale.Russian to "Краска Луноход")), rarity = "EPIC", preview = 342553, id = "paint_moonwalker"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Galaxy paint", SocketLocale.Russian to "Краска Галактика")), rarity = "EPIC", preview = 1000001, id = "paint_galaxy"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Spectrum paint", SocketLocale.Russian to "Краска Спектр")), rarity = "EPIC", preview = 1409542, id = "paint_spectrum"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Lightning Storm paint", SocketLocale.Russian to "Краска Гроза")), rarity = "EPIC", preview = 1409530, id = "paint_lightning_storm"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Synesthesia paint", SocketLocale.Russian to "Краска Синестезия")), rarity = "EPIC", preview = 1409545, id = "paint_synesthesia"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "5 Gold Boxes set", SocketLocale.Russian to "Набор 5 золотых ящиков")), rarity = "UNCOMMON", preview = 60289, id = "goldboxes_5"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "25.000 crystals pack", SocketLocale.Russian to "Пакет 25 000 кристаллов")), rarity = "RARE", preview = 60286, id = "crystals_25000"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "3 days of Premium", SocketLocale.Russian to "3 дня премиум аккаунта")), rarity = "UNCOMMON", preview = 60288, id = "premiumdays_3"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "10 Gold Boxes set", SocketLocale.Russian to "Набор 10 золотых ящиков")), rarity = "RARE", preview = 60289, id = "goldboxes_10"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "250 of All Supplies pack", SocketLocale.Russian to "Комплект 250 всех припасов")), rarity = "RARE", preview = 60287, id = "allsupplies_250"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "100.000 crystals pack", SocketLocale.Russian to "Пакет 100 000 кристаллов")), rarity = "EPIC", preview = 60286, id = "crystals_100000"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "10 days of Premium", SocketLocale.Russian to "10 дней премиум аккаунта")), rarity = "RARE", preview = 60288, id = "premiumdays_10"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "300.000 crystals pack", SocketLocale.Russian to "Пакет 300 000 кристаллов")), rarity = "LEGENDARY", preview = 60286, id = "crystals_300000"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Thunder XT", SocketLocale.Russian to "Гром ХТ")), rarity = "EXOTIC", preview = 60290, id = "thunder_xt"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Railgun XT", SocketLocale.Russian to "Рельса XT")), rarity = "EXOTIC", preview = 1500016, id = "railgun_xt"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "Hornet XT", SocketLocale.Russian to "Хорнет XT")), rarity = "EXOTIC", preview = 1000011, id = "hornet_xt"),
        Prize(name = LocalizedString(mapOf(SocketLocale.English to "1.000.000 crystals pack", SocketLocale.Russian to "Пакет 1 000 000 кристаллов")), rarity = "EXOTIC", preview = 60286, id = "crystals_1000000")
    )

    private val probabilities = mapOf(
        "COMMON" to 0.50,
        "UNCOMMON" to 0.34,
        "RARE" to 0.10,
        "EPIC" to 0.05,
        "LEGENDARY" to 0.02,
        "EXOTIC" to 0.01
    )

    private val categoryOrder = mapOf(
        "COMMON" to 1,
        "UNCOMMON" to 2,
        "RARE" to 3,
        "EPIC" to 4,
        "LEGENDARY" to 5,
        "EXOTIC" to 6
    )

    private val prizeOrder = mapOf(
        "crystals_3500" to 1,
        "doubledamage_125" to 2,
        "armor_125" to 3,
        "n2o_125" to 4,
        "mine_125" to 5,
        "crystals_10000" to 7,
        "health_125" to 8,
        "allsupplies_100" to 9,
        "goldboxes_5" to 10,
        "premiumdays_3" to 11,
        "crystals_25000" to 12,
        "goldboxes_10" to 13,
        "allsupplies_250" to 14,
        "premiumdays_10" to 15,
        "paint_moonwalker" to 16,
        "paint_galaxy" to 17,
        "paint_spectrum" to 18,
        "paint_lightning_storm" to 19,
        "paint_synesthesia" to 20,
        "crystals_100000" to 21,
        "crystals_300000" to 22,
        "thunder_xt" to 23,
        "railgun_xt" to 24,
        "hornet_xt" to 25,
        "crystals_1000000" to 26
    )

    private val userRepository: IUserRepository by inject()
    private val marketRegistry: IGarageMarketRegistry by inject()

    suspend fun getRandomReward(socket: UserSocket, count: Int): List<LootboxPrize> {
        require(count <= prizes.size) { "Requested count exceeds available elements." }

        val user = socket.user ?: throw Exception("No User")
        val selectedPrizes = mutableListOf<Prize>()
        val prizeCounts = mutableMapOf<String, Int>()
        val random = Random.Default
        var lastSelectedPrize: Prize? = null
        val locale = socket.locale ?: SocketLocale.English
        val entityManager = HibernateUtils.createEntityManager()
        try {
            while (selectedPrizes.size < count) {
                val isDuplicate = random.nextDouble() < 0.10
                val isTriplicate = random.nextDouble() < 0.05
                val filteredPrizes = if ((isDuplicate || isTriplicate) && selectedPrizes.isNotEmpty()) {
                    selectedPrizes.filter {
                        (prizeCounts[it.id] ?: 0 < 3 || (isTriplicate && prizeCounts[it.id] ?: 0 < 3)) &&
                                it != lastSelectedPrize &&
                                !isAlreadyOwnedExclusive(user, it.id)
                    }
                } else {
                    val rarity = selectRarity()
                    prizes.filter {
                        it.rarity == rarity && (prizeCounts[it.id] ?: 0) < 3 &&
                                !selectedPrizes.any { selectedPrize -> selectedPrize.id == it.id } &&
                                !isAlreadyOwnedExclusive(user, it.id)
                    }
                }

                if (filteredPrizes.isNotEmpty()) {
                    val selectedPrize = filteredPrizes[random.nextInt(filteredPrizes.size)]
                    selectedPrizes.add(selectedPrize)
                    prizeCounts[selectedPrize.id] = (prizeCounts[selectedPrize.id] ?: 0) + 1
                    lastSelectedPrize = selectedPrize
                } else {
                    // Avoid spinning when rarity pool is empty (e.g. all paints/XT already owned).
                    val fallback = prizes.filter {
                        !it.id.startsWith("paint_") && !it.id.endsWith("_xt") &&
                            (prizeCounts[it.id] ?: 0) < 3 &&
                            !selectedPrizes.any { selectedPrize -> selectedPrize.id == it.id }
                    }
                    if (fallback.isEmpty()) break
                    val selectedPrize = fallback[random.nextInt(fallback.size)]
                    selectedPrizes.add(selectedPrize)
                    prizeCounts[selectedPrize.id] = (prizeCounts[selectedPrize.id] ?: 0) + 1
                    lastSelectedPrize = selectedPrize
                }
            }

            for (prize in selectedPrizes) {
                val id = prize.id
                val data = id.split("_")
                entityManager.transaction.begin()
                try {
                    if (data[0].contains("crystals")) {
                        val amount: BigInteger = data[1].toBigInteger()
                        user.crystals += amount.toInt()
                        socket.updateCrystals()
                        userRepository.updateUser(user)
                    } else if (data[0].contains("premiumdays")) {
                        val amount: BigInteger = data[1].toBigInteger()
                        socket.addPremiumAccount(amount.toInt())
                    } else if (data[0].contains("health") || data[0].contains("armor") || data[0].contains("doubledamage") || data[0].contains("n2o") || data[0].contains("mine") || data[0].contains("goldboxes")) {
                        val itemId = data[0].replace("double", "double_").replace("goldboxes", "gold")
                        var currentItem = user.items.singleOrNull { userItem -> userItem.marketItem.id == itemId }

                        val count = data[1].toInt()
                        val supplyItem: ServerGarageUserItemSupply
                        if (currentItem == null) {
                            supplyItem = ServerGarageUserItemSupply(user, itemId, count)
                            currentItem = supplyItem
                            user.items.add(supplyItem)
                            entityManager.persist(supplyItem)
                            userRepository.updateUser(user)
                        } else {
                            supplyItem = currentItem as ServerGarageUserItemSupply
                            supplyItem.count += count

                            withContext(Dispatchers.IO) {
                                entityManager
                                    .createQuery("UPDATE ServerGarageUserItemSupply SET count = :count WHERE id = :id")
                                    .setParameter("count", supplyItem.count)
                                    .setParameter("id", supplyItem.id)
                                    .executeUpdate()
                            }
                        }
                        socket.battlePlayer?.let { battlePlayer ->
                            Command(
                                CommandName.SetItemCount,
                                supplyItem.marketItem.id,
                                supplyItem.count.toString()
                            ).send(battlePlayer)
                        }
                    } else if (id.startsWith("paint_")) {
                        val itemId = id.removePrefix("paint_")
                        var currentItem = user.items.singleOrNull { userItem -> userItem.marketItem.id == itemId }
                        if (currentItem == null) {
                            currentItem = ServerGarageUserItemPaint(user, itemId)
                            user.items.add(currentItem)
                            entityManager.persist(currentItem)
                            userRepository.updateUser(user)
                        }
                    } else if (id.endsWith("_xt")) {
                        grantXtPrize(user, entityManager, id)
                    } else if (data[0].contains("allsupplies")) {
                        val supplies = listOf("health", "armor", "double_damage", "n2o", "mine")
                        val count = data[1].toInt()
                        for (itemId in supplies) {
                            var currentItem =
                                user.items.singleOrNull { userItem -> userItem.marketItem.id == itemId }
                            val supplyItem: ServerGarageUserItemSupply
                            if (currentItem == null) {
                                supplyItem = ServerGarageUserItemSupply(user, itemId, count)
                                currentItem = supplyItem
                                user.items.add(supplyItem)
                                entityManager.persist(supplyItem)
                                userRepository.updateUser(user)
                            } else {
                                supplyItem = currentItem as ServerGarageUserItemSupply
                                supplyItem.count += count

                                withContext(Dispatchers.IO) {
                                    entityManager
                                        .createQuery("UPDATE ServerGarageUserItemSupply SET count = :count WHERE id = :id")
                                        .setParameter("count", supplyItem.count)
                                        .setParameter("id", supplyItem.id)
                                        .executeUpdate()
                                }
                            }
                            socket.battlePlayer?.let { battlePlayer ->
                                Command(
                                    CommandName.SetItemCount,
                                    supplyItem.marketItem.id,
                                    supplyItem.count.toString()
                                ).send(battlePlayer)
                            }
                        }
                    }
                } catch (e: EntityNotFoundException) {
                    println("EntityNotFoundException: ${e.message}")
                } catch (e: Exception) {
                    println("Exception: ${e.message}")
                }
                entityManager.transaction.commit()
            }

            selectedPrizes.sortWith(compareBy { prizeOrder[it.id] ?: Int.MAX_VALUE })
        } catch (e: Exception) {
            entityManager.transaction.rollback()
            throw e
        } finally {
            entityManager.entityManagerFactory.cache.evictAll()
            entityManager.close()
        }
        // Garage refresh is done by GarageHandler AFTER OpenLootboxClient,
        // so the open animation is not interrupted by UnloadGarage/initGarage.
        return selectedPrizes.map { prize ->
            LootboxPrize(
                category = prize.rarity,
                count = 1,
                preview = prize.preview,
                name = prize.name.get(locale)
            )
        }.sortedWith(compareBy { categoryOrder[it.category] })
    }

    private fun isAlreadyOwnedExclusive(user: User, prizeId: String): Boolean {
        return when {
            prizeId.startsWith("paint_") -> {
                val itemId = prizeId.removePrefix("paint_")
                user.items.any { it.marketItem.id == itemId }
            }
            prizeId.endsWith("_xt") -> {
                user.ownedSkins.contains(prizeId) ||
                    user.items.any { it.marketItem.id == prizeId }
            }
            else -> false
        }
    }

    private suspend fun grantXtPrize(user: User, entityManager: jakarta.persistence.EntityManager, skinOrItemId: String) {
        val marketItem = marketRegistry.items[skinOrItemId]
        when (marketItem) {
            is ServerGarageItemHull -> {
                if (user.items.none { it.marketItem.id == skinOrItemId }) {
                    val hull = ServerGarageUserItemHull(user, skinOrItemId, 0)
                    user.items.add(hull)
                    entityManager.persist(hull)
                    userRepository.updateUser(user)
                }
            }
            is ServerGarageItemWeapon -> {
                if (user.items.none { it.marketItem.id == skinOrItemId }) {
                    val weapon = ServerGarageUserItemWeapon(user, skinOrItemId, 0)
                    user.items.add(weapon)
                    entityManager.persist(weapon)
                    userRepository.updateUser(user)
                }
            }
            else -> {
                val skinExists = marketRegistry.items.values.any { item ->
                    (item as? IServerGarageItemWithSkins)?.skins?.any { skin -> skin.id == skinOrItemId } == true
                }
                if (skinExists && user.ownedSkins.add(skinOrItemId)) {
                    userRepository.updateUser(user)
                } else if (!skinExists) {
                    println("XT prize $skinOrItemId has no market item or parent skin definition")
                }
            }
        }
    }

    private fun selectRarity(): String {
        val rand = Random.nextDouble()
        var cumulativeProbability = 0.0
        for ((rarity, probability) in probabilities) {
            cumulativeProbability += probability
            if (rand < cumulativeProbability) {
                return rarity
            }
        }
        return probabilities.keys.last()
    }
}

data class LootboxPrize(
    @Json(name = "category") val category: String,
    @Json(name = "count") val count: Int,
    @Json(name = "preview") val preview: Int,
    @Json(name = "name") val name: String
)
