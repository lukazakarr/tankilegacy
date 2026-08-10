package flashtanki.server.battles.bonus

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mu.KotlinLogging
import flashtanki.server.BonusType
import flashtanki.server.ServerMapBonusPoint
import flashtanki.server.battles.Battle
import flashtanki.server.battles.BattleProperty
import flashtanki.server.battles.sendTo
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3
import flashtanki.server.toVector
import kotlin.math.abs

/**
 * Free map bonus boxes (repair / DA / DD / nitro / mine).
 *
 * Per-dropzone timer (30s):
 * - After battle start / rematch: each empty zone schedules one fall in 30s
 * - While a box sits on the zone, that zone's timer is stopped
 * - After a player picks it up: that zone alone restarts a fresh 30s countdown
 */
class PickupSuppliesSystem(private val battle: Battle) {
  private val logger = KotlinLogging.logger { }

  private val zoneJobs = mutableMapOf<ServerMapBonusPoint, Job>()
  private var freePoints: List<ServerMapBonusPoint> = emptyList()
  private var running: Boolean = false

  companion object {
    val boxLifetime: Duration = Duration.INFINITE

    /** Fall delay after join/rematch and after each pickup. */
    val spawnInterval: Duration = 30.seconds

    val respawnDelay: Duration = spawnInterval

    private val supplyTypes = setOf(
      BonusType.Health,
      BonusType.Nitro,
      BonusType.DoubleArmor,
      BonusType.DoubleDamage,
      BonusType.Mine
    )

    private const val OCCUPANCY_EPSILON = 50.0

    fun isSupplyType(type: BonusType): Boolean = type in supplyTypes
  }

  fun cancel() {
    zoneJobs.values.forEach { it.cancel() }
    zoneJobs.clear()
    running = false
  }

  suspend fun clearSupplyBoxes() {
    val toRemove = battle.bonusProcessor.bonuses.values.filter { isSupplyType(it.type) }.toList()
    for (bonus in toRemove) {
      bonus.cancelRemove()
      battle.bonusProcessor.bonuses.remove(bonus.id)
      Command(CommandName.RemoveBonus, bonus.key).sendTo(battle)
    }
  }

  suspend fun start() {
    if (battle.properties[BattleProperty.WithoutBonuses]) return

    cancel()
    clearSupplyBoxes()

    freePoints = battle.map.bonuses
      .filter { it.free }
      .filter { it.modes.contains(battle.modeHandler.mode) }
      .filter { point -> point.types.any { it in supplyTypes } }

    running = true

    for (point in freePoints) {
      scheduleZoneDrop(point, spawnInterval)
    }

    logger.debug {
      "PickupSuppliesSystem armed ${freePoints.size} zones in battle ${battle.id} (first drop in ${spawnInterval})"
    }
  }

  /**
   * Called after a supply box is picked up — restart only that zone's 30s timer.
   */
  fun scheduleRespawn(type: BonusType, position: Vector3, rotation: Quaternion) {
    if (!running || battle.properties[BattleProperty.WithoutBonuses]) return
    val point = findPoint(position) ?: return
    scheduleZoneDrop(point, spawnInterval)
  }

  fun notifyPickedUp(bonus: BattleBonus) {
    if (!isSupplyType(bonus.type)) return
    scheduleRespawn(bonus.type, bonus.position, bonus.rotation)
  }

  private fun findPoint(position: Vector3): ServerMapBonusPoint? {
    return freePoints.firstOrNull { point ->
      val x = (point.position.min.x + point.position.max.x) / 2
      val y = (point.position.min.y + point.position.max.y) / 2
      val z = (point.position.min.z + point.position.max.z) / 2
      abs(x - position.x) <= OCCUPANCY_EPSILON &&
        abs(y - position.y) <= OCCUPANCY_EPSILON &&
        abs(z - position.z) <= OCCUPANCY_EPSILON
    }
  }

  private fun scheduleZoneDrop(point: ServerMapBonusPoint, delay: Duration) {
    zoneJobs.remove(point)?.cancel()
    zoneJobs[point] = battle.coroutineScope.launchDelayed(delay) {
      if (!running || battle.properties[BattleProperty.WithoutBonuses]) return@launchDelayed
      if (isZoneOccupied(point)) return@launchDelayed
      val type = point.types.firstOrNull { it in supplyTypes } ?: return@launchDelayed
      spawnAt(point, type)
      // Timer stays stopped while box is on the ground; pickup restarts it.
    }
  }

  private fun isZoneOccupied(point: ServerMapBonusPoint): Boolean {
    val x = (point.position.min.x + point.position.max.x) / 2
    val y = (point.position.min.y + point.position.max.y) / 2
    val z = (point.position.min.z + point.position.max.z) / 2

    return battle.bonusProcessor.bonuses.values.any { bonus ->
      if (bonus.type !in supplyTypes) return@any false
      abs(bonus.position.x - x) <= OCCUPANCY_EPSILON &&
        abs(bonus.position.y - y) <= OCCUPANCY_EPSILON &&
        abs(bonus.position.z - z) <= OCCUPANCY_EPSILON
    }
  }

  private fun spawnAt(point: ServerMapBonusPoint, type: BonusType) {
    val x = (point.position.min.x + point.position.max.x) / 2
    val y = (point.position.min.y + point.position.max.y) / 2
    val z = (point.position.min.z + point.position.max.z) / 2
    val position = Vector3().also { it.reset(x, y, z) }
    val rotation = Quaternion().also { it.fromEulerAngles(point.rotation.toVector()) }
    battle.coroutineScope.launch {
      if (isZoneOccupied(point)) return@launch
      val id = battle.bonusProcessor.nextId
      battle.bonusProcessor.incrementId()
      val bonus = createBonus(type, id, position, rotation)
      battle.bonusProcessor.spawn(bonus)
      logger.debug { "Spawned ${type.mapKey} on zone in battle ${battle.id}" }
    }
  }

  private fun createBonus(
    type: BonusType,
    id: Int,
    position: Vector3,
    rotation: Quaternion
  ): BattleBonus = when (type) {
    BonusType.Health       -> BattleRepairKitBonus(battle, id, position, rotation)
    BonusType.Nitro        -> BattleNitroBonus(battle, id, position, rotation)
    BonusType.DoubleArmor  -> BattleDoubleArmorBonus(battle, id, position, rotation)
    BonusType.DoubleDamage -> BattleDoubleDamageBonus(battle, id, position, rotation)
    BonusType.Mine         -> BattleMineBonus(battle, id, position, rotation)
    else                   -> throw IllegalArgumentException("Not a pickup supply type: $type")
  }
}
