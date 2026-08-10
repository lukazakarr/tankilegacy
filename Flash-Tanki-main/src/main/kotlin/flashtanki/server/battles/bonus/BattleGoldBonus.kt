package flashtanki.server.battles.bonus

import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import flashtanki.server.ServerMapBonusPoint
import kotlinx.coroutines.delay
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.BonusType
import flashtanki.server.battles.Battle
import flashtanki.server.battles.BattleTank
import flashtanki.server.battles.sendTo
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3

class BattleGoldBonus(battle: Battle, id: Int, position: Vector3, rotation: Quaternion, bonusPoint: ServerMapBonusPoint, siren:String="Скоро будет сброшен золотой ящик") :
  BattleBonus(battle, id, position, rotation, lifetime = 10.minutes) {
  override val type: BonusType = BonusType.Gold
  // Gold/container fall from 30% higher than normal supply boxes.
  override val spawnHeightOffset: Double = 400.0 * 1.3
  val goldBoxSiren: String = siren
  val bonusPoint = bonusPoint

  override suspend fun spawn() {
    // Order: siren/text first, then dropzone (elevated Z for client ground raycast).
    Command(CommandName.SpawnGold, goldBoxSiren, 490113.toString()).sendTo(battle)
    val regionZ = position.z + 500.0
    Command(
      CommandName.AddOneGoldRegion,
      position.x.toString(),
      position.y.toString(),
      regionZ.toString(),
      id.toString()
    ).sendTo(battle)
    battle.droppedGoldIds.add(id.toString())
    val spawnBonusJob = battle.coroutineScope.launchDelayed(30.seconds) {
      super.spawn()
    }
    battle.goldBoxesIntervals.add(spawnBonusJob)
  }

  override suspend fun onExpired() {
    releaseGoldDropPoint()
  }

  override suspend fun activate(tank: BattleTank) {
    Command(CommandName.RemoveOneGoldRegion, id.toString()).sendTo(battle)
    // Client gold_taken expects: username, showCrystalEffect(true/false)
    Command(CommandName.TakeGold, tank.id, "true").sendTo(battle)
    tank.player.user.crystals += 1000
    tank.socket.updateCrystals()
    releaseGoldDropPoint()
  }

  private suspend fun releaseGoldDropPoint() {
    Command(CommandName.RemoveOneGoldRegion, id.toString()).sendTo(battle)
    battle.droppedGoldIds.remove(id.toString())
    battle.droppedGoldBoxes.remove(bonusPoint)
    battle.trySpawnQueuedGoldDrop()
  }
}
