package flashtanki.server.battles.bonus

import flashtanki.server.BonusType
import flashtanki.server.battles.Battle
import flashtanki.server.battles.BattleTank
import flashtanki.server.battles.activateSupplyFromMapBox
import flashtanki.server.battles.supply.SupplyIds
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3

class BattleDoubleDamageBonus(battle: Battle, id: Int, position: Vector3, rotation: Quaternion) :
  BattleBonus(battle, id, position, rotation, lifetime = PickupSuppliesSystem.boxLifetime) {
  override val type: BonusType = BonusType.DoubleDamage

  override suspend fun activate(tank: BattleTank) {
    tank.activateSupplyFromMapBox(SupplyIds.DOUBLE_DAMAGE)
  }
}
