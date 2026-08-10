package flashtanki.server.garage

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import flashtanki.server.client.SocketLocale
import flashtanki.server.client.UserSocket
import flashtanki.server.client.send
import flashtanki.server.client.toJson
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.utils.LocalizedString
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.roundToInt

/**
 * Micro-upgrades SCRUBBED per Global Balance redesign.
 * [ENABLED] is false: purchase hooks reject, battle bonus is always 1.0,
 * and M0–M3 static stats are the performance ceiling.
 */
object MicroUpgrades : KoinComponent {
  const val MAX_STEPS = 10
  const val ENABLED = false

  private val json by inject<Moshi>()

  private val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Int::class.javaObjectType)

  fun upgradablePropertyNames(modification: ServerGarageItemModification): List<String> {
    return modification.properties.mapNotNull { prop ->
      when {
        !prop.properties.isNullOrEmpty() -> prop.property
        prop.value != null -> prop.property
        else -> null
      }
    }.distinct()
  }

  fun readLevels(item: ServerGarageUserItemWithModification): MutableMap<String, Int> {
    val raw = item.microUpgradeLevelsJson
    if (raw.isNullOrBlank()) return mutableMapOf()
    return try {
      val parsed = json.adapter<Map<String, Int>>(mapType).fromJson(raw) ?: emptyMap()
      parsed.mapValues { (_, v) -> v }.toMutableMap()
    } catch (_: Exception) {
      mutableMapOf()
    }
  }

  fun writeLevels(item: ServerGarageUserItemWithModification, levels: Map<String, Int>) {
    item.microUpgradeLevelsJson = json.adapter<Map<String, Int>>(mapType).toJson(levels)
  }

  fun levelOf(item: ServerGarageUserItemWithModification, property: String): Int =
    readLevels(item)[property] ?: 0

  fun isFullyUpgraded(item: ServerGarageUserItemWithModification): Boolean {
    // MU removed: treat every item as fully upgraded so XT / M-gates stay usable.
    if (!ENABLED) return true
    val names = upgradablePropertyNames(item.modification)
    if (names.isEmpty()) return true
    val levels = readLevels(item)
    return names.all { (levels[it] ?: 0) >= MAX_STEPS }
  }

  fun progressFraction(item: ServerGarageUserItemWithModification): Double {
    val names = upgradablePropertyNames(item.modification)
    if (names.isEmpty()) return 1.0
    val levels = readLevels(item)
    val sum = names.sumOf { (levels[it] ?: 0).coerceIn(0, MAX_STEPS) }
    return sum.toDouble() / (names.size * MAX_STEPS)
  }

  fun microStepPrice(item: ServerGarageUserItemWithModification, property: String): Int {
    val nextModPrice = when (val market = item.marketItem) {
      is ServerGarageItemWeapon -> market.modifications[item.modificationIndex + 1]?.price
      is ServerGarageItemHull -> market.modifications[item.modificationIndex + 1]?.price
      else -> null
    } ?: (item.modification.price.takeIf { it > 0 } ?: 500)
    val base = (nextModPrice / (MAX_STEPS * 2)).coerceAtLeast(50)
    val current = levelOf(item, property)
    return base + current * (base / 4).coerceAtLeast(10)
  }

  fun upgradeProperty(item: ServerGarageUserItemWithModification, property: String): Boolean {
    val names = upgradablePropertyNames(item.modification)
    if (property !in names) return false
    val levels = readLevels(item)
    val current = levels[property] ?: 0
    if (current >= MAX_STEPS) return false
    levels[property] = current + 1
    writeLevels(item, levels)
    return true
  }

  /** Advance every incomplete property by one step (unified upgrade button). */
  fun upgradeAllOneStep(item: ServerGarageUserItemWithModification): List<String> {
    val names = upgradablePropertyNames(item.modification)
    val upgraded = mutableListOf<String>()
    val levels = readLevels(item)
    for (name in names) {
      val current = levels[name] ?: 0
      if (current < MAX_STEPS) {
        levels[name] = current + 1
        upgraded.add(name)
      }
    }
    if (upgraded.isNotEmpty()) writeLevels(item, levels)
    return upgraded
  }

  fun unifiedStepPrice(item: ServerGarageUserItemWithModification): Int {
    val names = upgradablePropertyNames(item.modification)
    if (names.isEmpty()) return 0
    // Price of upgrading the least-filled property (next click upgrades all incomplete by 1)
    val incomplete = names.filter { (readLevels(item)[it] ?: 0) < MAX_STEPS }
    if (incomplete.isEmpty()) return 0
    return incomplete.sumOf { microStepPrice(item, it) } / incomplete.size
  }

  fun xtSkinId(marketItemId: String): String = "${marketItemId}_xt"

  fun xtSkinMeta(marketItem: ServerGarageItem): ServerUserItemSkin {
    val preview = when (marketItem) {
      is ServerGarageItemWeapon -> marketItem.modifications[0]?.previewResourceId ?: marketItem.baseItemId
      is ServerGarageItemHull -> marketItem.modifications[0]?.previewResourceId ?: marketItem.baseItemId
      else -> marketItem.baseItemId
    }
    val en = marketItem.name.get(SocketLocale.English)
    val ru = marketItem.name.get(SocketLocale.Russian)
    return ServerUserItemSkin(
      previewResourceId = preview,
      id = xtSkinId(marketItem.id),
      name = LocalizedString(
        mapOf(
          SocketLocale.English to "$en XT",
          SocketLocale.Russian to "$ru XT"
        )
      ),
      description = LocalizedString(
        mapOf(
          SocketLocale.English to "XT skin unlocked by completing micro-upgrades.",
          SocketLocale.Russian to "XT скин открывается после полного микро-апгрейда."
        )
      ),
      isMounted = false
    )
  }

  suspend fun notifyXtUnlocked(socket: UserSocket, item: ServerGarageUserItemWithModification) {
    val locale = socket.locale ?: SocketLocale.English
    val market = item.marketItem
    val xtId = xtSkinId(market.id)
    val preview = when (market) {
      is ServerGarageItemWeapon -> market.modifications[item.modificationIndex]?.previewResourceId ?: market.baseItemId
      is ServerGarageItemHull -> market.modifications[item.modificationIndex]?.previewResourceId ?: market.baseItemId
      else -> market.baseItemId
    }
    val category = when (market) {
      is ServerGarageItemWeapon -> "weapon"
      is ServerGarageItemHull -> "hull"
      else -> "weapon"
    }
    val name = "${market.name.get(locale)} XT"
    val payload = UserSocket.OpenedItemsData(
      items = listOf(
        UserSocket.Item(
          itemViewCategory = category,
          preview = preview,
          item = xtId,
          category = category,
          modification = item.modificationIndex,
          name = name,
          position = 1
        )
      )
    )
    Command(CommandName.OpenedItems, payload.toJson()).send(socket)
    Command(CommandName.ShowAlert, "XT skin unlocked: $name").send(socket)
  }

  fun interpolateProperties(
    current: List<ServerGarageItemProperty>,
    next: List<ServerGarageItemProperty>?,
    levels: Map<String, Int>
  ): List<GarageItemProperty> {
    fun interpValue(property: String, cur: Any?, nxt: Any?): String? {
      val level = (levels[property] ?: 0).coerceIn(0, MAX_STEPS)
      val t = level.toDouble() / MAX_STEPS
      val c = cur?.toString()?.toDoubleOrNull()
      val n = nxt?.toString()?.toDoubleOrNull()
      if (c != null && n != null) {
        val v = c + (n - c) * t
        return if (v == v.toLong().toDouble()) v.toLong().toString()
        else ((v * 10).roundToInt() / 10.0).toString()
      }
      return cur?.toString()
    }

    val nextByName = next?.associateBy { it.property } ?: emptyMap()
    return current.map { prop ->
      val nextProp = nextByName[prop.property]
      if (!prop.properties.isNullOrEmpty()) {
        val nextSubs = nextProp?.properties?.associateBy { it.property } ?: emptyMap()
        GarageItemProperty(
          property = prop.property,
          value = null,
          subproperties = prop.properties.map { sub ->
            GarageItemProperty(
              property = sub.property,
              value = interpValue(prop.property, sub.value, nextSubs[sub.property]?.value),
              subproperties = null
            )
          }
        )
      } else {
        GarageItemProperty(
          property = prop.property,
          value = interpValue(prop.property, prop.value, nextProp?.value),
          subproperties = null
        )
      }
    }
  }

  fun battleBonusMultiplier(item: ServerGarageUserItemWithModification): Double {
    // Micro-upgrades removed: M-level stats are the ceiling.
    return 1.0
  }
}
