package flashtanki.server.battles.bonus

import flashtanki.server.BonusType
import flashtanki.server.battles.Battle
import flashtanki.server.battles.BattleTank
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3

class BattleCrystalBonus(battle: Battle, id: Int, position: Vector3, rotation: Quaternion) :
  BattleBonus(battle, id, position, rotation, lifetime = PickupSuppliesSystem.boxLifetime) {
  override val type: BonusType = BonusType.Crystal

  override suspend fun activate(tank: BattleTank) {
    tank.player.user.crystals += 10
    tank.socket.updateCrystals()
  }
}
