package flashtanki.server.battles

import kotlin.math.floor
import kotlinx.coroutines.*
import mu.KotlinLogging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import flashtanki.server.ISocketServer
import flashtanki.server.battles.effect.TankEffect
import flashtanki.server.battles.supply.TankSupplySystem
import flashtanki.server.battles.mode.*
import flashtanki.server.battles.weapons.WeaponHandler
import kotlin.time.Duration.Companion.seconds
import kotlinx.datetime.Instant
import flashtanki.server.client.*
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.garage.ServerGarageUserItemHull
import flashtanki.server.garage.ServerGarageUserItemPaint
import flashtanki.server.garage.ServerGarageUserItemResistance
import flashtanki.server.garage.MicroUpgrades
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3
import flashtanki.server.math.distanceTo
import flashtanki.server.quests.KillEnemyQuest
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.quests.questOf
import flashtanki.server.toVector

object TankConstants {
  const val MAX_HEALTH: Double = 10000.0
}

class BattleTank(
  val id: String,
  val player: BattlePlayer,
  val incarnation: Int = 1,
  var state: TankState,
  var position: Vector3,
  var orientation: Quaternion,
  val hull: ServerGarageUserItemHull,
  val weapon: WeaponHandler,
  val coloring: ServerGarageUserItemPaint,
  val resistance: ServerGarageUserItemResistance,
  var health: Double = hull.modification.maxHealth
) : KoinComponent {
  private val logger = KotlinLogging.logger { }

  private val server: ISocketServer by inject()
  private val userRepository by inject<IUserRepository>()

  val socket: UserSocket
    get() = player.socket

  val battle: Battle
    get() = player.battle

  val coroutineScope = CoroutineScope(player.coroutineScope.coroutineContext + SupervisorJob())

  val effects: MutableList<TankEffect> = mutableListOf()

  var selfDestructing: Boolean = false

  /** Authoritative supply state machine (core 40s/60s + shared delay; mine/gold independent). */
  val supplySystem = TankSupplySystem(this)

  /** Smoke grenade cooldown end (hold-F throw). */
  var smokeReadyAt: Instant? = null

  val clientHealth: Int
    get() = floor((health / hull.modification.maxHealth) * TankConstants.MAX_HEALTH).toInt()

  /**
   * Leave phantom (SemiActive) and become fully playable.
   * Idempotent: re-sends activate_tank even if already Active so a missed
   * packet cannot leave the client stuck in phantom.
   */
  suspend fun activate() {
    if(state != TankState.SemiActive && state != TankState.Active) return

    state = TankState.Active

    player.battle.players.users().forEach { player ->
      val tank = player.tank
      if(tank != null && tank != this) {
        Command(CommandName.ClientActivateTank, tank.id).send(socket)
      }
    }

    Command(CommandName.ClientActivateTank, id).sendTo(battle)
  }

  suspend fun deactivate(terminate: Boolean = false) {
    coroutineScope.cancel()

    if(!terminate) {
      effects.forEach { effect ->
        effect.deactivate()
      }
    }
    effects.clear()
    supplySystem.reset()
    smokeReadyAt = null

    if(terminate || battle.properties[BattleProperty.DeactivateMinesOnDeath]) {
      battle.mineProcessor.deactivateAll(player)
      battle.smokeProcessor.deactivateAll(player)
    }
  }

  /**
   * Mark dead + stats + CTF drop. Death visuals/respawn are sent by callers:
   * this Flash client ignores local_user_killed; it needs die/kill_tank.
   * Always NonCancellable so tank.coroutineScope.cancel() cannot abort the kill.
   */
  private suspend fun killSelf() {
    withContext(NonCancellable) {
      state = TankState.Dead

      player.deaths++
      player.updateStats()

      (battle.modeHandler as? CaptureTheFlagModeHandler)?.let { handler ->
        val flag = handler.flags[player.team.opposite]
        if(flag is FlagCarryingState && flag.carrier == this@BattleTank) {
          handler.dropFlag(flag.team, this@BattleTank, position)
        }
      }

      deactivate()
      player.scheduleRespawnAfterDeath()
    }
  }

  suspend fun killBy(killer: BattleTank) {
    withContext(NonCancellable) {
      Command(
        CommandName.KillTank,
        id,
        TankKillType.ByPlayer.key,
        killer.id,
        killer.weapon.item.mountName.substringBeforeLast("_")
      ).sendTo(battle)

      killSelf()
    }

    killer.player.kills = when {
      id == killer.id && killer.player.kills > 0 -> killer.player.kills - 1
      id != killer.id                            -> killer.player.kills + 1
      else                                       -> killer.player.kills
    }



    if(killer.id != id && battle.players.count { it.team == player.team.opposite } != 0 && !battle.properties[BattleProperty.ParkourMode]) {
      val fund = when(player.user.rank.value) {
        in UserRank.Recruit.value..UserRank.Sergeant.value                 -> 3
        in UserRank.StaffSergeant.value..UserRank.WarrantOfficer1.value    -> 5
        in UserRank.WarrantOfficer2.value..UserRank.SecondLieutenant.value -> 7
        in UserRank.Captain.value..UserRank.Generalissimo.value            -> 9
        else                                                               -> 6
      }

      battle.fundProcessor.fund += fund
      battle.fundProcessor.updateFund()

      killer.player.score += 10
      killer.player.updateStats()

      killer.player.user.score += 10
      killer.player.socket.updateScore()

      userRepository.updateUser(killer.player.user)

      player.user.questOf<KillEnemyQuest> { quest ->
        quest.mode == null || quest.mode == battle.modeHandler.mode
      }?.let { quest ->
        quest.current++
        socket.updateQuests()
        quest.updateProgress()
      }
    }

    if(battle.modeHandler is TeamModeHandler) {
      val handler = battle.modeHandler
      if(handler is TeamDeathmatchModeHandler) {
        handler.updateScores(killer.player, player)
      }
    }

    Command(
      CommandName.UpdatePlayerKills,
      battle.id,
      killer.player.user.username,
      killer.player.kills.toString()
    ).let { command ->
      server.players
        .filter { player -> player.screen == Screen.BattleSelect }
        .filter { player -> player.active }
        .forEach { player -> command.send(player) }
    }
  }

  suspend fun killByKillZone() {
    if(state == TankState.Dead) return

    when(val modeHandler = battle.modeHandler) {
      is TeamDeathmatchModeHandler -> modeHandler.decreaseScore(player)
      is CaptureTheFlagModeHandler -> {
        val flag = modeHandler.flags[player.team.opposite]
        if(flag is FlagCarryingState) {
          modeHandler.returnFlag(flag.team, null)
        }
      }
    }

    player.kills = maxOf(player.kills - 1, 0)

    withContext(NonCancellable) {
      Command(
        CommandName.KillTank,
        id,
        TankKillType.SelfDestruct.key,
        id,
        ""
      ).sendTo(battle)

      killSelf()
    }

    logger.debug("Tank (ID: $id) was destroyed by kill-zone")
  }

  /**
   * Self-destruct / equipment rearm.
   * Send die/kill_tank before deactivate so Muguv countdown clears and corpse fades.
   */
  suspend fun selfDestruct(silent: Boolean = false) {
    if(state == TankState.Dead) return

    selfDestructing = false

    withContext(NonCancellable) {
      // Local die first: clears Muguv/Qohygyd (Vopetycy) + starts corpse fade.
      // Then battle-wide kill for everyone else (exclude self to avoid double die).
      Command(CommandName.KillTankSilent, id).send(socket)
      if(silent) {
        Command(CommandName.KillTankSilent, id).sendTo(battle, exclude = player)
      } else {
        Command(
          CommandName.KillTank,
          id,
          TankKillType.SelfDestruct.key,
          id,
          ""
        ).sendTo(battle, exclude = player)
      }

      killSelf()
    }
  }

  fun updateSpawnPosition() {
    // TODO(Assasans): Special handling for CP: https://web.archive.org/web/20160310101712/http://ru.tankiwiki.com/%D0%9A%D0%BE%D0%BD%D1%82%D1%80%D0%BE%D0%BB%D1%8C_%D1%82%D0%BE%D1%87%D0%B5%D0%BA
    val point = battle.map.spawnPoints
      .filter { point -> point.mode == null || point.mode == battle.modeHandler.mode }
      .filter { point -> point.team == null || point.team == player.team }
      .random()
    position = point.position.toVector()
    position.z += 200
    orientation.fromEulerAngles(point.position.toVector())

    logger.debug { "Spawn point: $position, $orientation" }
  }

  suspend fun prepareToSpawn() {
    Command(
      CommandName.PrepareToSpawn,
      id,
      "${position.x}@${position.y}@${position.z}@${orientation.toEulerAngles().z}"
    ).send(this)
  }

  suspend fun initSelf() {
    Command(
      CommandName.InitTank,
      getInitTank().toJson()
    ).send(battle.players.ready())
  }

  suspend fun spawn() {
    state = TankState.SemiActive

    // TODO(Assasans): Add spawn event?
    if(player.equipmentChanged) {
      player.equipmentChanged = false
      player.changeEquipment()
    }

    updateHealth()

    Command(
      CommandName.SpawnTank,
      getSpawnTank().toJson()
    ).send(battle.players.ready())
  }

  suspend fun updateHealth() {
    logger.debug { "Updating health for tank $id (player: ${player.user.username}): $health HP / ${hull.modification.maxHealth} HP -> $clientHealth" }

    Command(
      CommandName.ChangeHealth,
      id,
      clientHealth.toString()
    ).apply {
      send(this@BattleTank)
      sendTo(battle, SendTarget.Spectators)
      if(battle.modeHandler is TeamModeHandler) {
        battle.players
          .filter { player -> player.team == this@BattleTank.player.team }
          .filter { player -> player != this@BattleTank.player }
          .forEach { player -> send(player.socket) }
      }
    }
  }
}

fun BattleTank.distanceTo(another: BattleTank): Double {
  return position.distanceTo(another.position)
}

fun BattleTank.getInitTank(): InitTankData {
  val hullMul = MicroUpgrades.battleBonusMultiplier(hull)
  val weaponMul = MicroUpgrades.battleBonusMultiplier(weapon.item)
  return InitTankData(
  battleId = battle.id,
  hull_id = hull.mountName,
  turret_id = weapon.item.mountName,
  colormap_id = (coloring.marketItem.animatedColoring ?: coloring.marketItem.coloring),
  hullResource = hull.modification.object3ds,
  turretResource = weapon.item.modification.object3ds,
  partsObject = TankSoundsData().toJson(),
  tank_id = id,
  nickname = player.user.username,
  team_type = player.team,
  state = state.tankInitKey,
  health = clientHealth,

  // Hull physics (+micro)
  maxSpeed = hull.modification.physics.speed * hullMul,
  maxTurnSpeed = hull.modification.physics.turnSpeed * hullMul,
  acceleration = hull.modification.physics.acceleration * hullMul,
  reverseAcceleration = hull.modification.physics.reverseAcceleration * hullMul,
  sideAcceleration = hull.modification.physics.sideAcceleration * hullMul,
  turnAcceleration = hull.modification.physics.turnAcceleration * hullMul,
  reverseTurnAcceleration = hull.modification.physics.reverseTurnAcceleration * hullMul,
  dampingCoeff = hull.modification.physics.damping,
  mass = hull.modification.physics.mass,
  power = hull.modification.physics.power * hullMul,

  // Weapon physics (+micro)
  turret_turn_speed = weapon.item.modification.physics.turretRotationSpeed * weaponMul,
  turretTurnAcceleration = weapon.item.modification.physics.turretTurnAcceleration * weaponMul,
  kickback = weapon.item.modification.physics.kickback,
  impact_force = weapon.item.modification.physics.impactForce * weaponMul,

  // Weapon visual
  sfxData = (weapon.item.modification.visual ?: weapon.item.marketItem.modifications[0]!!.visual)!!.toJson() // TODO(Assasans)
)
}

fun BattleTank.getSpawnTank(): SpawnTankData {
  val hullMul = MicroUpgrades.battleBonusMultiplier(hull)
  val weaponMul = MicroUpgrades.battleBonusMultiplier(weapon.item)
  return SpawnTankData(
  tank_id = id,
  health = clientHealth,
  incration_id = player.incarnation,
  team_type = player.team,
  x = position.x,
  y = position.y,
  z = position.z,
  rot = orientation.toEulerAngles().z,

  // Hull physics (+micro)
  speed = hull.modification.physics.speed * hullMul,
  turn_speed = hull.modification.physics.turnSpeed * hullMul,
  acceleration = hull.modification.physics.acceleration * hullMul,
  reverseAcceleration = hull.modification.physics.reverseAcceleration * hullMul,
  sideAcceleration = hull.modification.physics.sideAcceleration * hullMul,
  turnAcceleration = hull.modification.physics.turnAcceleration * hullMul,
  reverseTurnAcceleration = hull.modification.physics.reverseTurnAcceleration * hullMul,

  // Weapon physics (+micro)
  turret_rotation_speed = weapon.item.modification.physics.turretRotationSpeed * weaponMul,
  turretTurnAcceleration = weapon.item.modification.physics.turretTurnAcceleration * weaponMul
)
}
