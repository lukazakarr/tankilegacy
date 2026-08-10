package flashtanki.server.battles.bonus

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import flashtanki.server.BonusType
import flashtanki.server.battles.Battle
import flashtanki.server.battles.BattleTank
import flashtanki.server.battles.sendTo
import flashtanki.server.client.toJson
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3

/**
 * Map free-bonus box. Lifetime semantics match classic Assasans protanki
 * (`pickup`): client `disappearing_time` is lifetime seconds; after lifetime
 * the box is removed unless cancelled by a successful pickup.
 */
abstract class BattleBonus(
  val battle: Battle,
  val id: Int,
  val position: Vector3,
  val rotation: Quaternion,
  val lifetime: Duration = 20.seconds
) {
  abstract val type: BonusType

  var spawnTime: Instant? = null
    protected set

  val aliveFor: Duration
    get() {
      val spawnTime = spawnTime ?: throw IllegalStateException("Bonus is not spawned")
      return Clock.System.now() - spawnTime
    }

  var removeJob: Job? = null
    protected set

  val key: String
    get() = "${type.bonusKey}_$id"

  fun cancelRemove() {
    removeJob?.cancel()
    removeJob = null
  }

  suspend fun removeThis() {
    battle.bonusProcessor.bonuses.remove(id)
    Command(CommandName.RemoveBonus, key).sendTo(battle)
  }

  /** Extra Z above ground when the box falls with a parachute. */
  open val spawnHeightOffset: Double = 400.0

  /**
   * Called when the box expires without being taken (classic pickup lifetime).
   * Supply boxes use this to schedule a same-spot respawn.
   */
  open suspend fun onExpired() {}

  open suspend fun spawn() {
    val disappearSeconds = when {
      lifetime == Duration.INFINITE -> -1
      lifetime <= Duration.ZERO -> -1
      else -> lifetime.inWholeSeconds.toInt().coerceAtLeast(1)
    }

    Command(
      CommandName.SpawnBonus,
      SpawnBonusDatta(
        id = key,
        x = position.x,
        y = position.y,
        z = position.z + spawnHeightOffset,
        disappearing_time = disappearSeconds
      ).toJson()
    ).sendTo(battle)
    spawnTime = Clock.System.now()

    if (lifetime != Duration.INFINITE && lifetime > Duration.ZERO) {
      removeJob = battle.coroutineScope.launchDelayed(lifetime) {
        battle.bonusProcessor.bonuses.remove(id)
        Command(CommandName.RemoveBonus, key).sendTo(battle)
        onExpired()
      }
    }
  }

  abstract suspend fun activate(tank: BattleTank)
}
