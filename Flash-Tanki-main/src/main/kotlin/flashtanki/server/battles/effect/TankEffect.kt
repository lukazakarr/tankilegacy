package flashtanki.server.battles.effect

import kotlin.time.Duration
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import mu.KotlinLogging
import kotlinx.coroutines.*
import flashtanki.server.battles.BattleTank
import flashtanki.server.battles.sendTo
import flashtanki.server.client.TankEffectData
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.launchDelayed

abstract class TankEffect(
  val tank: BattleTank,
  val duration: Duration?,
  val cooldown: Duration?
) {
  data class EffectInfo(
    val id: Int,
    val name: String
  )

  private val logger = KotlinLogging.logger { }

  abstract val info: EffectInfo

  var startTime: Instant? = null
    private set

  val timeLeft: Duration?
    get() = startTime?.let { Clock.System.now() - it }

  /**
   * EnableEffect / DisableEffect only. Inventory HUD cooldown is owned by
   * BattleSupplyHandler via ClientActivateItem. Sending ActivateCooldown here
   * double-blocked slots after the first use.
   */
  suspend fun run() {
    startTime = Clock.System.now()

    activate()
    Command(
      CommandName.EnableEffect,
      tank.id,
      info.id.toString(),
      (duration?.inWholeMilliseconds ?: 0).toString(),
      false.toString(),
      0.toString()
    ).sendTo(tank.battle)

    logger.debug { "Activated effect ${this::class.simpleName} for tank ${tank.id} (player: ${tank.player.user.username})" }

    if(duration != null) {
      tank.coroutineScope.launchDelayed(duration) {
        deactivate()
        Command(
          CommandName.DisableEffect,
          tank.id,
          info.id.toString(),
          false.toString()
        ).sendTo(tank.battle)

        logger.debug { "Deactivated effect ${this@TankEffect::class.simpleName} for tank ${tank.id} (player: ${tank.player.user.username})" }

        tank.effects.remove(this@TankEffect)
      }
    } else {
      tank.effects.remove(this)
    }
  }

  open suspend fun activate() {}
  open suspend fun deactivate() {}
}

fun TankEffect.toTankEffectData() = TankEffectData(
  userID = tank.player.user.username,
  itemIndex = info.id,
  durationTime = timeLeft?.inWholeMilliseconds ?: 0,
  activeAfterDeath = false,
  effectLevel = 0
)
