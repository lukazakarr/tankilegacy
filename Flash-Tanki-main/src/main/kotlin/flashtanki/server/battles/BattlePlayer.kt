package flashtanki.server.battles

import kotlin.coroutines.CoroutineContext
import kotlin.time.ExperimentalTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mu.KotlinLogging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import flashtanki.server.ISocketServer
import flashtanki.server.battles.bonus.BattleBonus
import flashtanki.server.battles.effect.TankEffect
import flashtanki.server.battles.effect.toTankEffectData
import flashtanki.server.battles.map.IMapRegistry
import flashtanki.server.battles.map.getSkybox
import flashtanki.server.battles.mode.*
import flashtanki.server.battles.weapons.*
import flashtanki.server.client.*
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.singleOrNullOf
import flashtanki.server.garage.ServerGarageUserItem
import flashtanki.server.garage.ServerGarageUserItemSupply
import flashtanki.server.math.Quaternion
import flashtanki.server.math.Vector3

object BattlePlayerConstants {
  const val USER_INIT_SEQUENCE: Long = 1
  const val SPECTATOR_INIT_SEQUENCE: Long = 2
}

class BattlePlayer(
  coroutineContext: CoroutineContext,
  val socket: UserSocket,
  val battle: Battle,
  var team: BattleTeam,
  var tank: BattleTank? = null,
  val isSpectator: Boolean = false,
  var score: Int = 0,
  var kills: Int = 0,
  var deaths: Int = 0
) : KoinComponent {
  private val logger = KotlinLogging.logger { }

  private val mapRegistry: IMapRegistry by inject()
  private val server: ISocketServer by inject()

  var sequence: Long = 0
  var incarnation: Int = 0

  val ready: Boolean
    get() {
      return if(isSpectator) sequence >= BattlePlayerConstants.SPECTATOR_INIT_SEQUENCE
      else sequence >= BattlePlayerConstants.USER_INIT_SEQUENCE
    }

  val user: User
    get() = socket.user ?: throw Exception("Missing User")

  val coroutineScope = CoroutineScope(coroutineContext + SupervisorJob())

  var initSpectatorUserCalled: Boolean = false

  var equipmentChanged: Boolean = false

  var isActive: Boolean = false

  /** True while waiting for client `readyToPlace` after a death. */
  @Volatile
  var awaitingClientPlace: Boolean = false

  private val prepareSpawnMutex = Mutex()
  private val placeMutex = Mutex()

  /** Pose sent in PrepareToSpawn — placeTank must use this, never a mid-create default. */
  private var preparedSpawnPosition: Vector3? = null
  private var preparedSpawnOrientation: Quaternion? = null

  private fun rememberSpawnPose(from: BattleTank) {
    preparedSpawnPosition = Vector3(from.position.x, from.position.y, from.position.z)
    preparedSpawnOrientation = Quaternion().also { it.copyFrom(from.orientation) }
  }

  suspend fun deactivate(terminate: Boolean = false) {
    tank?.deactivate(terminate)
    coroutineScope.cancel()

    battle.modeHandler.playerLeave(this)
    if(!isSpectator) {
      Command(CommandName.BattlePlayerRemove, user.username).sendTo(battle, exclude = this)

      when(battle.modeHandler) {
        is DeathmatchModeHandler -> Command(CommandName.ReleaseSlotDm, battle.id, user.username)
        is TeamModeHandler       -> Command(CommandName.ReleaseSlotTeam, battle.id, user.username)
        else                     -> throw IllegalStateException("Unknown battle mode: ${battle.modeHandler::class}")
      }.let { command ->
        server.players
          .filter { player -> player.screen == Screen.BattleSelect }
          .filter { player -> player.active }
          .forEach { player -> command.send(player) }
      }

      Command(
        CommandName.NotifyPlayerLeaveBattle,
        NotifyPlayerJoinBattleData(
          userId = user.username,
          battleId = battle.id,
          mapName = battle.title,
          mode = battle.modeHandler.mode,
          privateBattle = battle.properties[BattleProperty.privateBattle],
          proBattle = battle.properties[BattleProperty.ProBattle],
          minRank = battle.properties[BattleProperty.MinRank],
          maxRank = battle.properties[BattleProperty.MaxRank]
        ).toJson()
      ).let { command ->
        server.players
          .filter { player -> player.screen == Screen.BattleSelect }
          .filter { player -> player.active }
          .forEach { player -> command.send(player) }
      }

      Command(
        CommandName.RemoveBattlePlayer,
        battle.id,
        user.username
      ).let { command ->
        server.players
          .filter { player -> player.screen == Screen.BattleSelect && player.selectedBattle == battle }
          .filter { player -> player.active }
          .forEach { player -> command.send(player) }
      }
      isActive = false
    }
  }

  suspend fun init() {
    Command(
      CommandName.InitBonusesData,
      InitBonusesDataData(
        bonuses = listOf(
          BonusData(
            lighting = BonusLightingData(color = 6250335),
            id = "nitro",
            resourceId = 170010
          ),
          BonusData(
            lighting = BonusLightingData(color = 9348154),
            id = "damage",
            resourceId = 170011
          ),
          BonusData(
            lighting = BonusLightingData(color = 7185722),
            id = "armor",
            resourceId = 170006
          ),
          BonusData(
            lighting = BonusLightingData(color = 14605789),
            id = "health",
            resourceId = 170009
          ),
          BonusData(
            lighting = BonusLightingData(color = 16777011),
            id = "crystall",
            resourceId = 170001
          ),
          BonusData(
            lighting = BonusLightingData(color = 15044128),
            id = "gold",
            resourceId = 170008
          ),
		  BonusData(
            lighting = BonusLightingData(color = 0x5A03FC),
            id = "container",
            resourceId = 170007
          ),
          BonusData(
            lighting = BonusLightingData(color = 0x4A4A4A),
            id = "mine",
            resourceId = 170012
          )
        )
      ).toJson()
    ).send(socket)

    Command(
      CommandName.InitBattleModel,
      InitBattleModelData(
        battleId = battle.id,
        map_id = battle.map.name,
        mapId = battle.map.id,
        spectator = isSpectator,
        reArmorEnabled = battle.properties[BattleProperty.RearmingEnabled],
        minRank = battle.properties[BattleProperty.MinRank],
        maxRank = battle.properties[BattleProperty.MaxRank],
        skybox = mapRegistry.getSkybox(battle.map.skybox)
          .mapValues { (_, resource) -> resource.id }
          .toJson(),
        map_graphic_data = battle.map.visual.toJson()
      ).toJson()
    ).send(socket)
    if (!battle.properties[BattleProperty.WithoutBonuses]) {
      battle.createBonusRegions(socket)
    }
    Command(
      CommandName.InitBonuses,
      battle.bonusProcessor.bonuses.values.map(BattleBonus::toInitBonus).toJson()
    ).send(socket)
  }

  suspend fun initLocal() {
    if(!isSpectator) {
      // Client Muguv / Qohygyd suicide countdown = 5s
      Command(CommandName.InitSuicideModel, 5000.toString()).send(socket)
      Command(CommandName.InitStatisticsModel, battle.title).send(socket)
    }
    battle.modeHandler.initModeModel(this)

    Command(
      CommandName.InitGuiModel,
      InitGuiModelData(
        name = battle.title,
        fund = battle.fundProcessor.fund,
        scoreLimit = battle.properties[BattleProperty.ScoreLimit],
        timeLimit = battle.properties[BattleProperty.TimeLimit],
        timeLeft = battle.timeLeft?.inWholeSeconds?.toInt() ?: 0,
        team = team != BattleTeam.None,
        parkourMode = battle.properties[BattleProperty.ParkourMode],
        battleType = battle.modeHandler.mode,
        users = battle.players.users().map { player ->
          GuiUserData(
            nickname = player.user.username,
            rank = player.user.rank.value,
            teamType = player.team
          )
        }
      ).toJson()
    ).send(socket)

    battle.modeHandler.initPostGui(this)
  }

  suspend fun initBattle() {
    if(isSpectator) {
      Command(
        CommandName.UpdateSpectatorsList,
        UpdateSpectatorsListData(
          spects = listOf(user.username)
        ).toJson()
      ).send(this)
    }

    battle.modeHandler.playerJoin(this)

    if(isSpectator || battle.properties[BattleProperty.WithoutSupplies]) {
      Command(
        CommandName.InitInventory,
        InitInventoryData(items = listOf()).toJson()
      ).send(socket)
    } else
      Command(
        CommandName.InitInventory,
        InitInventoryData(
          items = listOf(
            InventoryItemData(
              id = "health",
              count = user.items.singleOrNullOf<ServerGarageUserItem, ServerGarageUserItemSupply> { it.id.itemName == "health" }?.count ?: 0,
              slotId = 1,
              itemEffectTime = 40,
              itemRestSec = 20
            ),
            InventoryItemData(
              id = "armor",
              count = user.items.singleOrNullOf<ServerGarageUserItem, ServerGarageUserItemSupply> { it.id.itemName == "armor" }?.count ?: 0,
              slotId = 2,
              itemEffectTime = 40,
              itemRestSec = 20
            ),
            InventoryItemData(
              id = "double_damage",
              count = user.items.singleOrNullOf<ServerGarageUserItem, ServerGarageUserItemSupply> { it.id.itemName == "double_damage" }?.count ?: 0,
              slotId = 3,
              itemEffectTime = 40,
              itemRestSec = 20
            ),
            InventoryItemData(
              id = "n2o",
              count = user.items.singleOrNullOf<ServerGarageUserItem, ServerGarageUserItemSupply> { it.id.itemName == "n2o" }?.count ?: 0,
              slotId = 4,
              itemEffectTime = 40,
              itemRestSec = 20
            ),
            InventoryItemData(
              id = "mine",
              count = user.items.singleOrNullOf<ServerGarageUserItem, ServerGarageUserItemSupply> { it.id.itemName == "mine" }?.count ?: 0,
              slotId = 5,
              itemEffectTime = 1,
              itemRestSec = 40
            ),
			InventoryItemData(
              id = "gold",
              count = user.items.singleOrNullOf<ServerGarageUserItem, ServerGarageUserItemSupply> { it.id.itemName == "gold" }?.count ?: 0,
              slotId = 6,
              itemEffectTime = 0,
              itemRestSec = 5
            )
          )
        ).toJson()
      ).send(socket)

    Command(
      CommandName.InitMineModel,
      InitMineModelSettings().toJson(),
      InitMineModelData(
        mines = battle.mineProcessor.mines.values.map(BattleMine::toAddMine)
      ).toJson()
    ).send(socket)

    isActive = true
    // Init self tank to another players
    if(!isSpectator) {
      val tank = tank ?: throw Exception("No Tank")
      tank.initSelf()
    }

    initAnotherTanks()

    if(!isSpectator) {

      logger.info { "Load stage 2 for ${user.username}" }

      updateStats()
    }

    Command(
      CommandName.InitEffects,
      InitEffectsData(
        effects = battle.players.users()
          .mapNotNull { player -> player.tank }
          .flatMap { tank -> tank.effects.map(TankEffect::toTankEffectData) }
      ).toJson()
    ).send(socket)

    val tank = tank
    if(!isSpectator && tank != null) {
      tank.updateSpawnPosition()
      rememberSpawnPose(tank)
      tank.prepareToSpawn()
    }

    spawnAnotherTanks()
  }

  suspend fun initAnotherTanks() {
    // Init another tanks to self
    battle.players
      .exclude(this)
      .ready()
      .users()
      .mapNotNull { player -> player.tank }
      .forEach { tank ->
        Command(
          CommandName.InitTank,
          tank.getInitTank().toJson()
        ).send(socket)
      }
  }

  suspend fun spawnAnotherTanks() {
    // Spawn another tanks for self
    battle.players
      .exclude(this)
      .ready()
      .users()
      .mapNotNull { player -> player.tank }
      .forEach { tank ->
        Command(
          CommandName.SpawnTank,
          tank.getSpawnTank().toJson()
        ).send(socket)

        if(isSpectator) {
          when(tank.state) {
            TankState.Active     -> {
              Command(CommandName.ClientActivateTank, tank.id).send(socket)
            }

            // TODO(Assasans)
            TankState.Dead       -> Unit
            TankState.Respawn    -> Unit
            TankState.SemiActive -> Unit
          }
        }
      }
  }

  suspend fun updateStats() {
    val tank = tank ?: throw Exception("No Tank")
    val scoreLimit = battle.properties[BattleProperty.ScoreLimit]

    Command(
      CommandName.UpdatePlayerStatistics,
      UpdatePlayerStatisticsData(
        id = tank.id,
        rank = user.rank.value,
        team_type = team,
        score = score,
        kills = kills,
        deaths = deaths
      ).toJson()
    ).sendTo(battle)

    when {
      scoreLimit != 0 && kills == scoreLimit && (battle.modeHandler is DeathmatchModeHandler || battle.modeHandler is TeamDeathmatchModeHandler) -> {
        logger.debug("Player ${tank.id} scored kills limit.")
        battle.restart()
      }
    }
  }

  // Classic Assasans / pickup equipment change
  suspend fun changeEquipment() {
    val tank = tank ?: throw Exception("No Tank")

    Command(CommandName.BattlePlayerRemove, user.username).sendTo(battle)
    tank.initSelf()
    Command(CommandName.EquipmentChanged, user.username).sendTo(battle)
  }

  suspend fun createTank(): BattleTank {
    incarnation++

    val tank = BattleTank(
      id = user.username,
      player = this,
      incarnation = incarnation,
      state = TankState.Respawn,
      position = Vector3(0.0, 0.0, 1000.0),
      orientation = Quaternion(),
      hull = user.equipment.hull,
      weapon = when(user.equipment.weapon.id.itemName) {
        "railgun"               -> RailgunWeaponHandler(this, user.equipment.weapon)
        "railgun_xt"            -> Railgun_XTWeaponHandler(this, user.equipment.weapon)
        "thunder"               -> ThunderWeaponHandler(this, user.equipment.weapon)
        "isida"                 -> IsidaWeaponHandler(this, user.equipment.weapon)
        "smoky"                 -> SmokyWeaponHandler(this, user.equipment.weapon)
        "twins"                 -> TwinsWeaponHandler(this, user.equipment.weapon)
        "flamethrower"          -> FlamethrowerWeaponHandler(this, user.equipment.weapon)
        "freeze"                -> FreezeWeaponHandler(this, user.equipment.weapon)
        "ricochet"              -> RicochetWeaponHandler(this, user.equipment.weapon)
        "shaft"                 -> ShaftWeaponHandler(this, user.equipment.weapon)
        else                    -> NullWeaponHandler(this, user.equipment.weapon)
      },
      coloring = user.equipment.paint,
	  resistance = user.equipment.resistance
    )

    this.tank = tank
    return tank
  }

  suspend fun respawn() {
    val tank = tank ?: throw Exception("No Tank")
    tank.updateSpawnPosition()
    rememberSpawnPose(tank)
    tank.prepareToSpawn()
  }

  /**
   * PrepareToSpawn once after death. Duplicate client+server calls restart the
   * spawn camera mid-flight and look like a fast skip/accelerate.
   */
  suspend fun beginPrepareToSpawnOnce(): Boolean {
    val shouldPrepare = prepareSpawnMutex.withLock {
      if(awaitingClientPlace) {
        false
      } else {
        awaitingClientPlace = true
        true
      }
    }
    if(!shouldPrepare) {
      logger.debug { "Skipping duplicate PrepareToSpawn for ${user.username}" }
      return false
    }
    respawn()
    return true
  }

  /**
   * Client Nava/Pipujic often never sends readyToSpawn/readyToPlace after SD/rearm kill.
   * Drive the respawn pipeline from the server as a reliable backup.
   */
  /** Clear spawn flags / mark tank dead so rematch can recreate. */
  fun resetSpawnStateForRematch() {
    awaitingClientPlace = false
    preparedSpawnPosition = null
    preparedSpawnOrientation = null
    tank?.let { t ->
      t.selfDestructing = false
      t.effects.clear()
      t.supplySystem.reset()
      t.smokeReadyAt = null
      t.state = TankState.Dead
    }
  }

  @OptIn(ExperimentalTime::class)
  fun scheduleRespawnAfterDeath() {
    coroutineScope.launch {
      try {
        // Match client Nava corpse fade (2s), then fly camera (client Wedisatoj = 3s).
        delay(2.seconds)
        val dead = tank ?: return@launch
        if(dead.state != TankState.Dead && dead.state != TankState.Respawn) return@launch

        logger.debug { "Auto PrepareToSpawn for ${user.username} after death" }
        beginPrepareToSpawnOnce()

        // Must wait full camera flight; early placeTank snaps follow-cam = skip.
        delay(3500.milliseconds)
        if(!awaitingClientPlace) return@launch
        val current = tank ?: return@launch
        when(current.state) {
          TankState.Active -> {
            awaitingClientPlace = false
            return@launch
          }
          TankState.SemiActive -> {
            awaitingClientPlace = false
            logger.warn { "Retrying activate for phantom tank ${user.username}" }
            current.activate()
            delay(1.seconds)
            if(tank?.state == TankState.SemiActive) {
              logger.warn { "Phantom persist — recreating tank for ${user.username}" }
              placeTank(forceRecreate = true)
            }
            return@launch
          }
          else -> Unit
        }

        logger.warn { "Forcing tank place for ${user.username} (client readyToPlace missing)" }
        placeTank()
      } catch(error: Exception) {
        awaitingClientPlace = false
        logger.error(error) { "scheduleRespawnAfterDeath failed for ${user.username}" }
      }
    }
  }

  /**
   * @param forceRecreate always create+spawn (map rematch / stuck phantom recovery).
   */
  @OptIn(ExperimentalTime::class)
  suspend fun placeTank(forceRecreate: Boolean = false) {
    var spawned: BattleTank? = null
    var phantomToActivate: BattleTank? = null
    placeMutex.withLock {
      awaitingClientPlace = false
      val old = tank ?: return@withLock
      if(!forceRecreate) {
        if(old.state == TankState.Active) {
          return@withLock
        }
        if(old.state == TankState.SemiActive) {
          phantomToActivate = old
          return@withLock
        }
      }

      // Always use the pose from PrepareToSpawn. Reading tank.position after a
      // concurrent createTank() can pick the temporary (0,0,1000) and flash-spawn there.
      val preparedPos = preparedSpawnPosition
      val preparedOri = preparedSpawnOrientation
      val posX = preparedPos?.x ?: old.position.x
      val posY = preparedPos?.y ?: old.position.y
      val posZ = preparedPos?.z ?: old.position.z
      val orientation = Quaternion().also { q ->
        if(preparedOri != null) q.copyFrom(preparedOri) else q.copyFrom(old.orientation)
      }
      preparedSpawnPosition = null
      preparedSpawnOrientation = null

      val newTank = createTank()
      newTank.position = Vector3(posX, posY, posZ)
      newTank.orientation = orientation
      newTank.health = newTank.hull.modification.maxHealth
      newTank.spawn()
      spawned = newTank
    }

    phantomToActivate?.let { phantom ->
      phantom.activate()
      delay(1.seconds)
      if(tank === phantom && phantom.state == TankState.SemiActive) {
        logger.warn { "Activate failed — recreating phantom ${user.username}" }
        placeTank(forceRecreate = true)
      }
      return
    }

    val placed = spawned ?: return
    delay(1.seconds)
    if(tank === placed && placed.state == TankState.SemiActive) {
      placed.activate()
    }
    // Second chance if first activate_tank was dropped/missed.
    delay(2.seconds)
    if(tank === placed && placed.state == TankState.SemiActive) {
      logger.warn { "Second activate retry for ${user.username}" }
      placed.activate()
    }
  }
}
