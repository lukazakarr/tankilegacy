package flashtanki.server.battles

import kotlin.time.Duration.Companion.seconds
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import flashtanki.server.client.AddSmokeData
import flashtanki.server.client.toJson
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.math.Vector3

class BattleSmoke(
  val id: Int,
  val owner: BattlePlayer,
  val position: Vector3
) {
  var spawnTime: Instant? = null
    private set

  var armed: Boolean = false
    private set

  val battle: Battle
    get() = owner.battle

  val key: String
    get() = "${owner.user.username}_$id"

  suspend fun spawn() {
    spawnTime = Clock.System.now()

    Command(CommandName.PutSmoke, toAddSmoke().toJson()).sendTo(battle)

    owner.coroutineScope.launchDelayed(1.seconds) {
      if (battle.smokeProcessor.smokes[id] !== this@BattleSmoke) return@launchDelayed
      armed = true
      Command(CommandName.ActivateSmoke, key).sendTo(battle)
    }

    owner.coroutineScope.launchDelayed(15.seconds) {
      if (battle.smokeProcessor.smokes[id] !== this@BattleSmoke) return@launchDelayed
      remove()
    }
  }

  suspend fun remove() {
    Command(CommandName.RemoveSmoke, key).sendTo(battle)
    battle.smokeProcessor.smokes.remove(id)
  }
}

fun BattleSmoke.toAddSmoke() = AddSmokeData(
  smokeId = key,
  userId = owner.user.username,
  x = position.x,
  y = position.y,
  z = position.z,
  armed = armed
)
