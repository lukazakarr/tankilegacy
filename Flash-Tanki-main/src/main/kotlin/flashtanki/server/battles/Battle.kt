package flashtanki.server.battles

import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.random.nextULong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import mu.KotlinLogging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import flashtanki.server.BonusType
import flashtanki.server.ISocketServer
import flashtanki.server.ServerMapInfo
import flashtanki.server.ServerMapBonusPoint
import flashtanki.server.battles.bonus.*
import flashtanki.server.battles.map.IMapRegistry
import flashtanki.server.battles.weather.StormLightningProcessor
import flashtanki.server.client.UserSocket
import flashtanki.server.client.SocketLocale
import flashtanki.server.battles.mode.*
import flashtanki.server.client.*
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.math.Quaternion
import flashtanki.server.math.nextVector3
import flashtanki.server.math.Vector3
import flashtanki.server.toVector

enum class TankState {
  Dead,
  Respawn,
  SemiActive,
  Active
}

val TankState.tankInitKey: String
  get() = when(this) {
    TankState.Dead       -> "suicide"
    TankState.Respawn    -> "suicide"
    TankState.SemiActive -> "newcome"
    TankState.Active     -> "active"
  }

enum class BattleTeam(val id: Int, val key: String) {
  Red(0, "RED"),
  Blue(1, "BLUE"),

  None(2, "NONE");

  companion object {
    private val map = values().associateBy(BattleTeam::key)

    fun get(key: String) = map[key]
  }
}

val BattleTeam.opposite: BattleTeam
  get() {
    return when(this) {
      BattleTeam.None -> BattleTeam.None
      BattleTeam.Red  -> BattleTeam.Blue
      BattleTeam.Blue -> BattleTeam.Red
    }
  }

enum class BattleMode(val key: String, val id: Int) {
  Deathmatch("DM", 1),
  TeamDeathmatch("TDM", 2),
  CaptureTheFlag("CTF", 3),
  ControlPoints("CP", 4);

  companion object {
    private val map = values().associateBy(BattleMode::key)
    private val mapById = values().associateBy(BattleMode::id)

    fun get(key: String) = map[key]
    fun getById(id: Int) = mapById[id]
  }
}

enum class SendTarget {
  Players,
  Spectators
}

suspend fun Command.sendTo(
  battle: Battle,
  vararg targets: SendTarget = arrayOf(SendTarget.Players, SendTarget.Spectators),
  exclude: BattlePlayer? = null
): Int = battle.sendTo(this, *targets, exclude = exclude)

fun List<BattlePlayer>.users() = filter { player -> !player.isSpectator }
fun List<BattlePlayer>.spectators() = filter { player -> player.isSpectator }
fun List<BattlePlayer>.ready() = filter { player -> player.ready }
fun List<BattlePlayer>.exclude(player: BattlePlayer) = filter { it != player }

data class PendingGoldDrop(
  val siren: String = "",
  val withoutContainers: Boolean = true,
  val forceContainer: Boolean? = null
)

class Battle(
  coroutineContext: CoroutineContext,
  val id: String,
  val title: String,
  var map: ServerMapInfo,
  modeHandlerBuilder: BattleModeHandlerBuilder
) : KoinComponent {
  companion object {
    private const val ID_LENGTH = 16

    fun   generateId(): String {
      val randomValue = Random.nextULong()
      val hexString = randomValue.toString(16)
      return hexString.padStart(ID_LENGTH, '0')
    }
  }

  private val logger = KotlinLogging.logger { }
  private val battleProcessor by inject<IBattleProcessor>()

  private val userRepository: IUserRepository by inject()
  private val mapRegistry: IMapRegistry by inject()

  val coroutineScope = CoroutineScope(coroutineContext + SupervisorJob())

  private var restartJob: Job? = null
  private var deleteJob: Job? = null
  private var bonusJob: Job? = null

  private var healthIndex = 0
  private var armorIndex = 0
  private var damageIndex = 0
  private var nitroIndex = 0

  val droppedGoldBoxes = mutableListOf<ServerMapBonusPoint>()
  val droppedGoldIds = mutableListOf<String>()
  /** Queued gold/container drops waiting for a free dropzone. */
  val pendingGoldDrops = mutableListOf<PendingGoldDrop>()
  val goldBoxesIntervals = mutableListOf<Job>()

  val properties: BattleProperties = BattleProperties()
  val modeHandler: BattleModeHandler = modeHandlerBuilder(this)
  val players: MutableList<BattlePlayer> = mutableListOf()

  val damageProcessor = DamageProcessor(this)
  val bonusProcessor = BonusProcessor(this)
  val pickupSupplies = PickupSuppliesSystem(this)
  val mineProcessor = MineProcessor(this)
  val smokeProcessor = SmokeProcessor(this)
  val stormLightning = StormLightningProcessor(this)
  val fundProcessor = FundProcessor(this)

  var startTime: Instant? = Clock.System.now()
  var startedRestart: Boolean = false
  var restartEndTime: Instant = Clock.System.now()

  // Remark: Original server sends negative value if battle has no time limit
  val timeLeft: Duration?
    get() {
      val startTime = startTime ?: return null
      if(properties[BattleProperty.TimeLimit] == 0) return null
      return (startTime + properties[BattleProperty.TimeLimit].seconds) - Clock.System.now()
    }

  suspend fun manageBattleDeletion(battle: Battle) {
    if (battle.id.startsWith("")) return

    deleteJob?.cancel()

    logger.debug("Starting battle observer for battle ${battle.id}")

    deleteJob = battle.coroutineScope.launchDelayed(90.seconds) {
      if(battle.players.isNotEmpty()) {
        logger.debug("Battle has active players. Aborting deleting-observer for battle ${battle.id}")
        cancel()
      } else {
        logger.debug("No active players in battle. Remove battle ${battle.id}")

        battle.players.clear()
        battle.bonusProcessor.bonuses.clear()
        battle.mineProcessor.mines.clear()
        battle.smokeProcessor.smokes.clear()
        battle.stormLightning.stop()

        restartJob?.cancel()

        battleProcessor.removeBattle(battle.id)
      }
    }

    logger.debug("Battle observer set up for battle ${battle.id}")
  }

  /**
   * Start (or restart) free supply drop cycle. Safe to call on every join —
   * only the first active user arms a fresh 25s timer; later joins keep the
   * existing cycle so mid-battle crates are not wiped.
   */
  suspend fun manageBattleBonuses(battle: Battle) {
    if (battle.properties[BattleProperty.WithoutBonuses]) {
      battle.pickupSupplies.cancel()
      return
    }

    bonusJob?.cancel()
    battle.pickupSupplies.cancel()
    bonusJob = battle.coroutineScope.launch {
      try {
        battle.pickupSupplies.start()
      } catch(error: CancellationException) {
        throw error
      } catch(error: Exception) {
        logger.error(error) { "Pickup supplies loop crashed in battle $id" }
      }
    }
  }

  /** Arm drops when the first real player enters; no-op if already running with players. */
  suspend fun ensurePickupSuppliesForJoin() {
    if (properties[BattleProperty.WithoutBonuses]) return
    val users = players.users()
    if (users.size != 1) return
    manageBattleBonuses(this)
  }

  /** Stop and clear supply crates when the last user leaves (keeps gold/container). */
  suspend fun stopPickupSuppliesIfEmpty() {
    if (players.users().isNotEmpty()) return
    pickupSupplies.cancel()
    bonusJob?.cancel()
    bonusJob = null
    pickupSupplies.clearSupplyBoxes()
  }

  /** Start/restart storm lightning on rain/STORM maps only. Sibling to bonuses — never cancels them. */
  fun manageStormLightning() {
    stormLightning.start()
  }

  /**
   * Supply dropzone textures from map bonus regions.
   * Gold ground markers only appear while a gold/container is pending/dropped
   * (AddOneGoldRegion) — permanent gold zones are not shown.
   */
  suspend fun createBonusRegions(socket: UserSocket) {
    fun regionCenter(bonus: ServerMapBonusPoint): Triple<Double, Double, Double> {
      val x = (bonus.position.min.x + bonus.position.max.x) / 2
      val y = (bonus.position.min.y + bonus.position.max.y) / 2
      val z = bonus.position.min.z + 1.0
      return Triple(x, y, z)
    }

    suspend fun sendSupplyRegions(type: BonusType, clientKey: String) {
      map.bonuses
        .filter { bonus -> bonus.types.contains(type) }
        .filter { bonus -> bonus.modes.contains(modeHandler.mode) }
        .forEach { bonus ->
          val (x, y, z) = regionCenter(bonus)
          Command(CommandName.AddBonusRegion, x.toString(), y.toString(), z.toString(), clientKey).send(socket)
        }
    }

    sendSupplyRegions(BonusType.Health, "health")
    sendSupplyRegions(BonusType.DoubleArmor, "armor")
    sendSupplyRegions(BonusType.DoubleDamage, "damage")
    sendSupplyRegions(BonusType.Nitro, "nitro")

    if (droppedGoldBoxes.isNotEmpty() && droppedGoldIds.isNotEmpty()) {
      for (goldRegion in droppedGoldBoxes) {
        val idx = droppedGoldBoxes.indexOf(goldRegion)
        if (idx !in droppedGoldIds.indices) continue
        val (x, y, z) = regionCenter(goldRegion)
        Command(
          CommandName.AddOneGoldRegion,
          x.toString(),
          y.toString(),
          (z + 500.0).toString(),
          droppedGoldIds[idx]
        ).send(socket)
      }
    }
  }

  suspend fun autoRestartHandler(battle: Battle) {
    restartJob?.cancel()
    bonusJob?.cancel()
    pickupSupplies.cancel()
    stormLightning.stop()

    startedRestart = false

    restartJob = timeLeft?.let {
      battle.coroutineScope.launchDelayed(it) {
        restart()
      }
    }

    restartJob?.invokeOnCompletion { _ ->
      logger.debug("Restart job completed for battle $id")
    }
  }

    private suspend fun spawnBonuses() {
      while(true) {
        delay(30.seconds.toDouble(DurationUnit.MILLISECONDS).toLong())
        spawnBonusForTime(BonusType.Health, 40.seconds)
        spawnBonusForTime(BonusType.Nitro, 20.seconds)
        spawnBonusForTime(BonusType.DoubleArmor, 25.seconds)
        spawnBonusForTime(BonusType.DoubleDamage, 30.seconds)
        delay(1.seconds.toDouble(DurationUnit.MILLISECONDS).toLong())
      }
    }

    private suspend fun spawnBonusForTime(bonusType: BonusType, interval: Duration) {
	  // TODO(TitanoMachina)
      val battle = this
      val availableBonuses = battle.map.bonuses
        .filter { bonus -> bonus.types.contains(bonusType) }
        .filter { bonus -> bonus.modes.contains(battle.modeHandler.mode) }

      if(availableBonuses.isEmpty()) return
	  if(bonusType == BonusType.Health && healthIndex >= availableBonuses.size) return
	  if(bonusType == BonusType.DoubleArmor && armorIndex >= availableBonuses.size) return
	  if(bonusType == BonusType.DoubleDamage && damageIndex >= availableBonuses.size) return
	  if(bonusType == BonusType.Nitro && nitroIndex >= availableBonuses.size) return
      val bonusPoint = when(bonusType) {
        BonusType.Health       -> availableBonuses[healthIndex]
        BonusType.DoubleArmor  -> availableBonuses[armorIndex]
        BonusType.DoubleDamage -> availableBonuses[damageIndex]
        BonusType.Nitro        -> availableBonuses[nitroIndex]
        else                   -> throw Exception("Unsupported bonus type: $bonusType")
      }
      val x = (bonusPoint.position.min.x + bonusPoint.position.max.x) / 2
      val y = (bonusPoint.position.min.y + bonusPoint.position.max.y) / 2
      val z = (bonusPoint.position.min.z + bonusPoint.position.max.z) / 2
      val position = Vector3()
      position.reset(x, y, z)
      val rotation = Quaternion()
      rotation.fromEulerAngles(bonusPoint.rotation.toVector())

      val bonus = when(bonusType) {
        BonusType.Health       -> BattleRepairKitBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        BonusType.DoubleArmor  -> BattleDoubleArmorBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        BonusType.DoubleDamage -> BattleDoubleDamageBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        BonusType.Nitro        -> BattleNitroBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        else                   -> throw Exception("Unsupported bonus type: $bonusType")
      }

      battle.bonusProcessor.incrementId()
      battle.coroutineScope.launch {
        battle.bonusProcessor.spawn(bonus)
      }
	  when(bonusType) {
	    BonusType.Health       -> healthIndex++
        BonusType.DoubleArmor  -> armorIndex++
        BonusType.DoubleDamage -> damageIndex++
        BonusType.Nitro        -> nitroIndex++
        else                   -> throw Exception("Unsupported bonus type: $bonusType")
	  }
      delay(interval.toDouble(DurationUnit.MILLISECONDS).toLong())
    }
	
	public suspend fun spawnBonusAfterTake(bonusType: BonusType, interval: Duration, position: Vector3, rotation: Quaternion) {
	  // TODO(TitanoMachina)
	  val battle = this
      val bonus = when(bonusType) {
        BonusType.Health       -> BattleRepairKitBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        BonusType.DoubleArmor  -> BattleDoubleArmorBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        BonusType.DoubleDamage -> BattleDoubleDamageBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        BonusType.Nitro        -> BattleNitroBonus(battle, battle.bonusProcessor.nextId, position, rotation)
        else                   -> throw Exception("Unsupported bonus type: $bonusType")
      }
      battle.bonusProcessor.incrementId()
      battle.coroutineScope.launch {
	    delay(interval.toDouble(DurationUnit.MILLISECONDS).toLong())
        battle.bonusProcessor.spawn(bonus)
      }
    }

  /**
   * @param forceContainer null = randomly gold or container; true = container; false = gold only
   */
  /** Drop points still reserved after the gold/container bonus was removed. */
  fun purgeStaleGoldDropPoints() {
    val activePoints = bonusProcessor.bonuses.values.mapNotNull { bonus ->
      when (bonus) {
        is BattleGoldBonus -> bonus.bonusPoint
        is BattleContainerBonus -> bonus.bonusPoint
        else -> null
      }
    }.toSet()
    val activeIds = bonusProcessor.bonuses.values
      .filter { it is BattleGoldBonus || it is BattleContainerBonus }
      .map { it.id.toString() }
      .toSet()
    droppedGoldBoxes.removeAll { it !in activePoints }
    droppedGoldIds.removeAll { it !in activeIds }
  }

  /**
   * @param forceContainer null = gold (default); true = container; false = gold only
   *
   * One physical dropzone holds at most one pending/live gold or container.
   * Extra requests queue and only fall after a player picks up (or a box expires),
   * with a fresh "will be dropped soon" siren.
   */
  public suspend fun spawnGoldBonus(
    siren: String = "",
    withoutContainers: Boolean = true,
    forceContainer: Boolean? = null
  ) {
      val battle = this
	  val bonusType = BonusType.Gold
      purgeStaleGoldDropPoints()
      val availableBonuses = battle.map.bonuses
        .filter { bonus -> bonus.types.contains(bonusType) }
        .filter { bonus -> bonus.modes.contains(battle.modeHandler.mode) }

      if(availableBonuses.isEmpty()) {
        logger.warn { "spawnGoldBonus: map has no gold points for mode ${modeHandler.mode}" }
        return
      }
      val freePoints = availableBonuses.filter { it !in droppedGoldBoxes }
      if (freePoints.isEmpty()) {
        pendingGoldDrops.add(PendingGoldDrop(siren, withoutContainers, forceContainer))
        logger.info { "spawnGoldBonus: all ${availableBonuses.size} gold points occupied — queued (${pendingGoldDrops.size} waiting)" }
        return
      }
      val bonusPoint = freePoints.random()
	  droppedGoldBoxes.add(bonusPoint)

      // Containers only when explicitly forced (admin). Fund / player gold = gold only.
      val useContainer = forceContainer == true

      val locale = players.users().map { it.socket.locale }.lastOrNull() ?: SocketLocale.English
      val message = if (siren.isNotEmpty()) {
        siren
      } else if (useContainer) {
        when (locale) {
          SocketLocale.Russian -> "Скоро будет сброшен контейнер"
          else -> "Container will be dropped soon"
        }
      } else {
        when (locale) {
          SocketLocale.Russian -> "Скоро будет сброшен золотой ящик"
          else -> "Gold box will be dropped soon"
        }
      }

      val x = (bonusPoint.position.min.x + bonusPoint.position.max.x) / 2
      val y = (bonusPoint.position.min.y + bonusPoint.position.max.y) / 2
      val z = (bonusPoint.position.min.z + bonusPoint.position.max.z) / 2
      val position = Vector3()
      position.reset(x, y, z)
      val rotation = Quaternion()
      rotation.fromEulerAngles(bonusPoint.rotation.toVector())
      val bonus = if (useContainer) {
        BattleContainerBonus(battle, battle.bonusProcessor.nextId, position, rotation, bonusPoint, message)
      } else {
        BattleGoldBonus(battle, battle.bonusProcessor.nextId, position, rotation, bonusPoint, message)
      }
      battle.bonusProcessor.incrementId()
      logger.info { "spawnGoldBonus id=${bonus.id} container=$useContainer msg=$message" }
      // Register immediately so a second spawn cannot steal the same zone (TOCTOU).
      battle.bonusProcessor.spawn(bonus)
  }

  /** Drain one queued gold/container onto a newly freed dropzone (with siren). */
  suspend fun trySpawnQueuedGoldDrop() {
    if (pendingGoldDrops.isEmpty()) return
    val pending = pendingGoldDrops.removeAt(0)
    spawnGoldBonus(pending.siren, pending.withoutContainers, pending.forceContainer)
  }

  fun toBattleData(): BattleData {
    // TODO(Assasans)
    return when(modeHandler) {
      is DeathmatchModeHandler -> DmBattleData(
        battleId = id,
        battleMode = modeHandler.mode,
        map = map.name,
        name = title,
        proBattle = properties[BattleProperty.ProBattle],
        privateBattle = properties[BattleProperty.privateBattle],
        maxPeople = properties[BattleProperty.MaxPeople],
        minRank = properties[BattleProperty.MinRank],
        maxRank = properties[BattleProperty.MaxRank],
        preview = map.preview,
        parkourMode = properties[BattleProperty.ParkourMode],
              timeLeft = timeLeft?.inWholeSeconds?.toInt() ?: 0,
        users = players.users().map { player -> player.user.username },
      )

      is TeamModeHandler       -> TeamBattleData(
        battleId = id,
        battleMode = modeHandler.mode,
        map = map.name,
        name = title,
        proBattle = properties[BattleProperty.ProBattle],
        privateBattle = properties[BattleProperty.privateBattle],
        maxPeople = properties[BattleProperty.MaxPeople],
        minRank = properties[BattleProperty.MinRank],
        maxRank = properties[BattleProperty.MaxRank],
        preview = map.preview,
        parkourMode = properties[BattleProperty.ParkourMode],
              timeLeft = timeLeft?.inWholeSeconds?.toInt() ?: 0,
        usersRed = players
          .users()
          .filter { player -> player.team == BattleTeam.Red }
          .map { player -> player.user.username },
        usersBlue = players
          .users()
          .filter { player -> player.team == BattleTeam.Blue }
          .map { player -> player.user.username }
      )

      else                     -> throw IllegalStateException("Unknown battle mode: ${modeHandler::class}")
    }
  }

  suspend fun selectFor(socket: UserSocket) {
    Command(CommandName.ClientSelectBattle, id).send(socket)
  }

  suspend fun showInfoFor(socket: UserSocket) {
    val info = when(modeHandler) {
      is DeathmatchModeHandler -> ShowDmBattleInfoData(
        itemId = id,
        battleMode = modeHandler.mode,
        scoreLimit = properties[BattleProperty.ScoreLimit],
        timeLimitInSec = properties[BattleProperty.TimeLimit],
        timeLeftInSec = timeLeft?.inWholeSeconds?.toInt() ?: 0,
        preview = map.preview,
        maxPeopleCount = properties[BattleProperty.MaxPeople],
        name = title,
        proBattle = properties[BattleProperty.ProBattle],

        minRank = properties[BattleProperty.MinRank],
        maxRank = properties[BattleProperty.MaxRank],
        spectator = socket.user?.permissions?.any(Permissions.Moderator.toBitfield().plus(Permissions.Superuser.toBitfield())) ?: false,
        withoutBonuses = properties[BattleProperty.WithoutBonuses],
        withoutCrystals = properties[BattleProperty.WithoutCrystals],
        withoutSupplies = properties[BattleProperty.WithoutSupplies],
        reArmorEnabled = properties[BattleProperty.RearmingEnabled],
        parkourMode = properties[BattleProperty.ParkourMode],
        users = players.users().map { player -> BattleUser(user = player.user.username, kills = player.kills, score = player.score) },
      ).toJson()

      is TeamModeHandler       -> ShowTeamBattleInfoData(
        itemId = id,
        battleMode = modeHandler.mode,
        scoreLimit = properties[BattleProperty.ScoreLimit],
        timeLimitInSec = properties[BattleProperty.TimeLimit],
        timeLeftInSec = timeLeft?.inWholeSeconds?.toInt() ?: 0,
        preview = map.preview,
        maxPeopleCount = properties[BattleProperty.MaxPeople],
        name = title,
        proBattle = properties[BattleProperty.ProBattle],
        minRank = properties[BattleProperty.MinRank],
        maxRank = properties[BattleProperty.MaxRank],
        spectator = socket.user?.permissions?.any(Permissions.Moderator.toBitfield().plus(Permissions.Superuser.toBitfield())) ?: false,
        withoutBonuses = properties[BattleProperty.WithoutBonuses],
        withoutCrystals = properties[BattleProperty.WithoutCrystals],
        withoutSupplies = properties[BattleProperty.WithoutSupplies],
        reArmorEnabled = properties[BattleProperty.RearmingEnabled],
        parkourMode = properties[BattleProperty.ParkourMode],
        usersRed = players
          .users()
          .filter { player -> player.team == BattleTeam.Red }
          .map { player -> BattleUser(user = player.user.username, kills = player.kills, score = player.score) },
        usersBlue = players
          .users()
          .filter { player -> player.team == BattleTeam.Blue }
          .map { player -> BattleUser(user = player.user.username, kills = player.kills, score = player.score) },
        scoreRed = modeHandler.teamScores[BattleTeam.Red] ?: 0,
        scoreBlue = modeHandler.teamScores[BattleTeam.Blue] ?: 0,
        autoBalance = properties[BattleProperty.AutoBalance],
        friendlyFire = properties[BattleProperty.FriendlyFireEnabled]
      ).toJson()

      else                     -> throw IllegalStateException("Unknown battle mode: ${modeHandler.mode}")
    }

    Command(CommandName.ShowBattleInfo, info).send(socket)
  }

  suspend fun clearGoldIntervals() {
    var goldIntervalsLength = 0
    while (goldIntervalsLength <= goldBoxesIntervals.size) {
      goldBoxesIntervals[goldIntervalsLength].cancel()
      goldIntervalsLength++
      if (goldIntervalsLength >= goldBoxesIntervals.size) {
        goldBoxesIntervals.clear()
      }
    }
    logger.debug { "In battle $id removed all gold intervals" }
  }
  
  suspend fun removeBonusesFromMap() {
      var bonusesLen = 0
  	  while (bonusesLen < bonusProcessor.bonuses.size) {
	        bonusProcessor.bonuses[bonusesLen]?.removeThis()
			bonusesLen++
	  }
  }

  suspend fun restart() {
    val restartTime = 10.seconds

    startedRestart = true
    restartEndTime = Clock.System.now() + restartTime

    val playerPrizeList = fundProcessor.calculateFund(this, modeHandler)

    val playersData = players.users().map { player ->
      val username = player.user.username

      val prizePair = playerPrizeList.find { it.first == username }
      val prizeAmount = prizePair?.second ?: 0.0

      player.user.crystals += if (player.user.hasPremium()) prizeAmount.roundToInt() * 2 else prizeAmount.roundToInt()
      player.socket.updateCrystals()
      userRepository.updateUser(player.user)
      if (player.socket.weaponDelayMount != 0) {
        player.socket.weaponDelayMount = 0
      }
      if (player.socket.hullDelayMount != 0) {
        player.socket.hullDelayMount = 0
      }
      if (player.socket.colormapDelayMount != 0) {
        player.socket.colormapDelayMount = 0
      }
      FinishBattleUserData(
        username = player.user.username,
        rank = player.user.rank.value,
        team = player.team,
        score = player.score,
        kills = player.kills,
        deaths = player.deaths,
        prize = prizeAmount.roundToInt(),
        bonus_prize = 0//if (player.user.hasPremium() && prizeAmount.roundToInt().isNaN()) 0.0 else prizeAmount.roundToInt() // Specify the bonus prize if applicable
      )
    }

    Command(
      CommandName.FinishBattle,
      FinishBattleData(
        time_to_restart = restartTime.inWholeMilliseconds,
        users = playersData
      ).toJson()
    ).sendTo(this)

    logger.debug { "Finished battle $id" }

    coroutineScope.launchDelayed(restartTime) {
      if(modeHandler is TeamModeHandler) {
        modeHandler.teamScores.replaceAll { _, _ -> 0 }
      }

      (modeHandler as? CaptureTheFlagModeHandler)?.let { ctfModeHandler ->
        ctfModeHandler.flags
          .filter { (team, flag) -> flag !is FlagOnPedestalState }
          .forEach { (team, flag) -> ctfModeHandler.returnFlag(team, carrier = null) }
      }
    }
	removeBonusesFromMap()
	if (goldBoxesIntervals.isNotEmpty()) {
        clearGoldIntervals()
	}	
	droppedGoldBoxes.clear()
    droppedGoldIds.clear()
    pendingGoldDrops.clear()
	healthIndex = 0
    armorIndex = 0
    damageIndex = 0
    nitroIndex = 0
    delay(restartTime.inWholeMilliseconds)

    startTime = Clock.System.now()
    // Reset tanks BEFORE RestartBattle so client wipe cannot leave Active tanks
    // that placeTank() would refuse to recreate.
    players.users().forEach { player ->
      player.kills = 0
      player.deaths = 0
      player.score = 0
      player.updateStats()
      mineProcessor.deactivateAll(player, false)
      smokeProcessor.deactivateAll(player)
      player.resetSpawnStateForRematch()
    }

    fundProcessor.fund = 0
    fundProcessor.updateFund()

    Command(CommandName.RestartBattle, properties[BattleProperty.TimeLimit].toString()).sendTo(this)

    autoRestartHandler(this)
    manageBattleBonuses(this)
    manageStormLightning()

    // Client battleRestart clears local tanks — prepare + force place everyone.
    // Match mid-battle death timing so camera fly is not skipped by early placeTank.
    players.users().forEach { player ->
      player.coroutineScope.launch {
        try {
          delay(2000)
          player.beginPrepareToSpawnOnce()
          delay(3500)
          player.placeTank(forceRecreate = true)
        } catch(error: Exception) {
          logger.error(error) { "Rematch spawn failed for ${player.user.username}" }
        }
      }
    }

    logger.debug { "Restarted battle $id" }
  }

  suspend fun sendTo(
    command: Command,
    vararg targets: SendTarget = arrayOf(SendTarget.Players, SendTarget.Spectators),
    exclude: BattlePlayer? = null
  ): Int {
    var count = 0
    if(targets.contains(SendTarget.Players)) {
      players
        .users()
        .filter { player -> player.socket.active }
        .filter { player -> exclude == null || player != exclude }
        .filter { player -> player.ready }
        .forEach { player ->
          command.send(player)
          count++
        }
    }
    if(targets.contains(SendTarget.Spectators)) {
      players
        .spectators()
        .filter { player -> player.socket.active }
        .filter { player -> exclude == null || player != exclude }
        .filter { player -> player.ready }
        .forEach { player ->
          command.send(player)
          count++
        }
    }

    return count
  }
}

interface IBattleProcessor {
  val battles: MutableList<Battle>

  fun getBattle(id: String): Battle?

  suspend fun removeBattle(id: String)
}

class BattleProcessor : IBattleProcessor, KoinComponent {
  private val logger = KotlinLogging.logger { }
  private val server: ISocketServer by inject()

  override val battles: MutableList<Battle> = mutableListOf()

  override fun getBattle(id: String): Battle? = battles.singleOrNull { battle -> battle.id == id }

  override suspend fun removeBattle(id: String) {
    val battle = getBattle(id)
    if(battle != null) {
      battles.remove(battle)

      Command(CommandName.HideBattle, id)
        .let { command ->
          server.players
            .filter { player -> player.active }
            .filter { player -> player.screen != Screen.Battle }
            .filter { player -> player.selectedBattle == battle }
            .forEach { player ->
              command.send(player)
              player.selectedBattle = null
            }
        }

      Command(CommandName.DeleteBattle, id)
        .let { command ->
          server.players
            .filter { player -> player.active }
            .forEach { player -> command.send(player) }
        }
      logger.info("Battle $id has been removed.")
    } else {
      logger.warn("Battle $id not found.")
    }
  }
}
