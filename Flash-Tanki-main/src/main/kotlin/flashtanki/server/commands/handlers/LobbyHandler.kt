package flashtanki.server.commands.handlers

import kotlin.coroutines.coroutineContext
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.Clock
import mu.KotlinLogging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import flashtanki.server.*
import flashtanki.server.battles.*
import flashtanki.server.battles.map.IMapRegistry
import flashtanki.server.battles.map.get
import flashtanki.server.battles.map.getProplib
import flashtanki.server.battles.map.getSkybox
import flashtanki.server.battles.mode.*
import flashtanki.server.client.*
import flashtanki.server.commands.*
import flashtanki.server.exceptions.NoSuchProplibException
import flashtanki.server.extensions.launchDelayed
import flashtanki.server.quests.JoinBattleMapQuest
import flashtanki.server.quests.questOf

/*
Battle exit:
-> switch_battle_select
<- unload_battle
-> i_exit_from_battle
<- remove_player_from_battle [{"battleId":"8405f22972a7a3b1","id":"Assasans"}]
<- releaseSlot [8405f22972a7a3b1, Assasans]
<- init_messages
<- notify_user_leave_battle [Assasans]
* load lobby resources *
<- init_battle_create
<- init_battle_select
<- select [8405f22972a7a3b1]
<- show_battle_info [{{"itemId":"8405f22972a7a3b1", ...}]
*/

class LobbyHandler : ICommandHandler, KoinComponent {
  private val logger = KotlinLogging.logger { }

  private val battleProcessor by inject<IBattleProcessor>()
  private val resourceManager by inject<IResourceManager>()
  private val resourceConverter by inject<IResourceConverter>()
  private val mapRegistry by inject<IMapRegistry>()
  private val server by inject<ISocketServer>()
  private val userRepository by inject<IUserRepository>()
  private val userSubscriptionManager by inject<IUserSubscriptionManager>()

  private val createBattleLimit = 3

  private val createBattleLimitDuration = 60000L
  private val createBattleTimeoutDuration = 300000L

  @CommandHandler(CommandName.SelectBattle)
  suspend fun selectBattle(socket: UserSocket, id: String) {
    if(id == "null") return // Client side error, consequences of which (empty window) cannot be fixed by the server

    val battle = battleProcessor.getBattle(id) ?: throw Exception("Battle $id not found")

    logger.debug { "Select battle $id -> ${battle.title}" }

    socket.selectedBattle = battle
    battle.selectFor(socket)
    battle.showInfoFor(socket)
  }

  @CommandHandler(CommandName.ShowDamageEnabled)
  suspend fun showDamageEnabled(socket: UserSocket, id: String) {
    // TODO(Assasans)
  }

  @OptIn(ExperimentalTime::class)
  @CommandHandler(CommandName.Fight)
  @ArgsBehaviour(ArgsBehaviourType.Raw)
  suspend fun fight(socket: UserSocket, args: CommandArgs) {
    socket.battleJoinLock.withPermit {
      if(socket.screen == Screen.Battle) return@withPermit // Client-side bug

      val user = socket.user ?: throw Exception("No User")
      val battle = socket.selectedBattle ?: throw Exception("Battle is not selected")

      val team = if(args.size == 1) {
        val rawTeam = args.get(0)
        BattleTeam.get(rawTeam) ?: throw Exception("Unknown team: $rawTeam")
      } else BattleTeam.None

      val minRank = battle.properties[BattleProperty.MinRank]
      val maxRank = battle.properties[BattleProperty.MaxRank]
      if(user.rank.value !in minRank..maxRank) {
        logger.warn { "Player ${user.username} attempted to join battle with incorrect rank: (user=${user.rank.value}, min=$minRank, max=$maxRank)" }
        return
      }

      socket.screen = Screen.Battle

      val player = BattlePlayer(
        coroutineContext = coroutineContext,
        socket = socket,
        battle = battle,
        team = team
      )
      battle.players.add(player)

      if(!player.isSpectator) {
        when(battle.modeHandler) {
          is DeathmatchModeHandler -> Command(CommandName.ReserveSlotDm, battle.id, player.user.username)
          is TeamModeHandler       -> Command(CommandName.ReserveSlotTeam, battle.id, player.user.username, team.key)
          else                     -> throw IllegalStateException("Unknown battle mode: ${battle.modeHandler::class}")
        }.let { command ->
          server.players
            .filter { player -> player.screen == Screen.BattleSelect }
            .filter { player -> player.active }
            .forEach { player -> command.send(player) }
        }

        Command(
          CommandName.NotifyPlayerJoinBattle,
          NotifyPlayerJoinBattleData(
            userId = player.user.username,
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
          when(battle.modeHandler) {
            is DeathmatchModeHandler -> CommandName.AddBattlePlayerDm
            is TeamModeHandler       -> CommandName.AddBattlePlayerTeam
            else                     -> throw IllegalStateException("Unknown battle mode: ${battle.modeHandler::class}")
          },
          AddBattlePlayerData(
            battleId = battle.id,
            kills = player.kills,
            score = player.score,
            suspicious = false,
            user = player.user.username,
            type = player.team
          ).toJson()
        ).let { command ->
          server.players
            .filter { player -> player.screen == Screen.BattleSelect && player.selectedBattle == battle }
            .filter { player -> player.active }
            .forEach { player -> command.send(player) }
        }
      }

      socket.initBattleLoad()

      Command(CommandName.InitShotsData, resourceManager.get("shots-data.json").readText()).send(socket)

      socket.loadDependency(
        ClientResources(
          battle.map.resources.proplibs
            .map { proplib ->
              try {
                mapRegistry.getProplib(proplib)
              } catch(exception: NoSuchElementException) {
                throw NoSuchProplibException(proplib, "${battle.map.name}@${battle.map.theme.name}", exception)
              }
            }
            .map(ServerProplib::toServerResource)
            .map(resourceConverter::toClientResource)
        ).toJson()
      ).await()
      socket.loadDependency(
        ClientResources(
          mapRegistry.getSkybox(battle.map.skybox)
            .map { (_, resource) -> resource.toServerResource(ResourceType.Image) }
            .map(resourceConverter::toClientResource)
        ).toJson()
      ).await()
      socket.loadDependency(
        ClientResources(
          listOf(battle.map.resources.map.toServerResource(ResourceType.Map).toClientResource(resourceConverter))
        ).toJson()
      ).await()

      if(battle.startedRestart) {
        val remainingTime = battle.restartEndTime - Clock.System.now()
        if(remainingTime > Duration.ZERO) {
          delay(remainingTime)
        }
      }
      player.createTank()
      player.init()

      player.user.questOf<JoinBattleMapQuest> { quest -> quest.map == battle.map.name }?.let { quest ->
        quest.current++
        socket.updateQuests()
        quest.updateProgress()
      }
    }
  }

  @CommandHandler(CommandName.JoinAsSpectator)
  suspend fun joinAsSpectator(socket: UserSocket) {
    socket.battleJoinLock.withPermit {
      if(socket.screen == Screen.Battle) return@withPermit // Client-side bug

      val battle = socket.selectedBattle ?: throw Exception("Battle is not selected")

      socket.screen = Screen.Battle

      val player = BattlePlayer(
        coroutineContext = coroutineContext,
        socket = socket,
        battle = battle,
        team = BattleTeam.None,
        isSpectator = true
      )
      battle.players.add(player)

      socket.initBattleLoad()

      socket.loadDependency(
        ClientResources(
          battle.map.resources.proplibs
            .map { proplib ->
              try {
                mapRegistry.getProplib(proplib)
              } catch(exception: NoSuchElementException) {
                throw NoSuchProplibException(proplib, "${battle.map.name}@${battle.map.theme.name}", exception)
              }
            }
            .map(ServerProplib::toServerResource)
            .map(resourceConverter::toClientResource)
        ).toJson()
      ).await()
      socket.loadDependency(
        ClientResources(
          mapRegistry.getSkybox(battle.map.skybox)
            .map { (_, resource) -> resource.toServerResource(ResourceType.Image) }
            .map(resourceConverter::toClientResource)
        ).toJson()
      ).await()
      socket.loadDependency(
        ClientResources(
          listOf(battle.map.resources.map.toServerResource(ResourceType.Map).toClientResource(resourceConverter))
        ).toJson()
      ).await()

      player.init()
    }
  }

  @CommandHandler(CommandName.InitSpectatorUser)
  suspend fun initSpectatorUser(socket: UserSocket) {
    socket.battleJoinLock.withPermit {
      val player = socket.battlePlayer ?: throw Exception("No BattlePlayer")

      if(player.initSpectatorUserCalled) return // Client-side bug
      player.initSpectatorUserCalled = true

      Command(
        CommandName.InitShotsData,
        resourceManager.get("shots-data.json").readText()
      ).send(socket) // TODO(Assasans): initBattleLoad?

      player.initLocal()
    }
  }

  @CommandHandler(CommandName.StartMatchmaking)
  suspend fun startMatchmaking(socket: UserSocket) {

  }  

  @CommandHandler(CommandName.SwitchBattleSelect)
  suspend fun switchBattleSelect(socket: UserSocket) {
    logger.debug { "Switch to battle select" }

    val battle = socket.battle

    if(battle != null && socket.screen == Screen.BattleSelect) {
      // Return to battle

      socket.screen = Screen.Battle
      Command(CommandName.StartLayoutSwitch, "BATTLE").send(socket)
      Command(CommandName.UnloadBattleSelect).send(socket)
      Command(CommandName.EndLayoutSwitch, "BATTLE", "BATTLE").send(socket)
    } else {
      Command(CommandName.StartLayoutSwitch, "BATTLE_SELECT").send(socket)

      if(socket.screen == Screen.Garage) {
        Command(CommandName.UnloadGarage).send(socket)
      }

      socket.screen = Screen.BattleSelect
      try {
        socket.loadLobbyResources()

        Command(
          CommandName.EndLayoutSwitch,
          if(battle != null) "BATTLE" else "BATTLE_SELECT",
          "BATTLE_SELECT"
        ).send(socket)

        socket.initBattleList()

        val selectedBattle = socket.selectedBattle
        if(selectedBattle != null) {
          logger.debug { "Select battle ${selectedBattle.id} -> ${selectedBattle.title}" }

          selectedBattle.selectFor(socket)
          selectedBattle.showInfoFor(socket)
        }
      } catch(error: Exception) {
        logger.error(error) { "Failed to switch to battle select for ${socket.user?.username}" }
        Command(
          CommandName.EndLayoutSwitch,
          if(battle != null) "BATTLE" else "BATTLE_SELECT",
          "BATTLE_SELECT"
        ).send(socket)
      }
    }
  }

  @CommandHandler(CommandName.ShowPresents)
  suspend fun showPresents(socket: UserSocket) {
    Command(CommandName.SelectGarageCategory, "given_presents").send(socket)
  }
  
  @CommandHandler(CommandName.ShowReferrerPanelServer)
  suspend fun showReferrerPanel(socket:UserSocket) {
    Command(CommandName.ShowReferrerPanelClient, "{\"referrals\":[{\"income\": 0, \"rank\": 1, \"callsign\": \"test\"}]}").send(socket)
  }
  
  @CommandHandler(CommandName.ReferrerSendInviteEmail)
  suspend fun referrerSendInviteEmail(socket: UserSocket, email: String, username: String) {
    Command(CommandName.ReferrerInviteSentSuccessfully).send(socket)
  }

  @CommandHandler(CommandName.SwitchGarage)
  suspend fun switchGarage(socket: UserSocket) {
    logger.debug { "Switch to garage" }

    val player = socket.battlePlayer
    if(player != null && socket.screen == Screen.Garage) {
      // Return to battle

      socket.screen = Screen.Battle
      Command(CommandName.StartLayoutSwitch, "BATTLE").send(socket)
      Command(CommandName.UnloadGarage).send(socket)
      Command(CommandName.EndLayoutSwitch, "BATTLE", "BATTLE").send(socket)

      val tank = player.tank
      if(tank != null && (tank.state == TankState.Active || tank.state == TankState.SemiActive)) {
        if(player.equipmentChanged && !tank.selfDestructing) {
          // Client Qohygyd shows this exact ms; kill on player scope so indicator hide
          // and explosion happen together, then client Nava -> readyToSpawn respawns.
          val delay = 3.seconds
          tank.selfDestructing = true

          Command(CommandName.EquipmentChangedCountdown, delay.inWholeMilliseconds.toString()).send(socket)

          player.coroutineScope.launchDelayed(delay) {
            val liveTank = player.tank ?: return@launchDelayed
            if(!liveTank.selfDestructing) return@launchDelayed
            if(liveTank.state != TankState.Active && liveTank.state != TankState.SemiActive) {
              liveTank.selfDestructing = false
              return@launchDelayed
            }
            liveTank.selfDestructing = false
            // Visual death (die/kill) so the countdown UI clears on the explosion frame.
            liveTank.selfDestruct(silent = true)
          }
        }
      } else {
        player.changeEquipment()
      }
    } else {
      Command(CommandName.StartLayoutSwitch, "GARAGE").send(socket)

      if(socket.screen == Screen.BattleSelect) {
        Command(CommandName.UnloadBattleSelect).send(socket)
      }

      socket.screen = Screen.Garage
      try {
        socket.loadGarageResources()
        socket.initGarage()
      } catch(error: Exception) {
        logger.error(error) { "Failed to open garage for ${socket.user?.username}" }
      }

      Command(
        CommandName.EndLayoutSwitch,
        if(player != null) "BATTLE" else "GARAGE",
        "GARAGE"
      ).send(socket)
    }
  }

  @CommandHandler(CommandName.CreateBattle)
  suspend fun createBattle(socket: UserSocket, data: BattleCreateData) {
    val userId = socket.user?.username ?: return
    val currentTime = System.currentTimeMillis()

    val (currentCount, resetCount) = with(socket) {
      val lastCreationTime = userLastBattleCreationTime.getOrDefault(userId, 0L)
      userLastBattleCreationTime[userId] = currentTime

      val currentCount = userBattleCreationCount.getOrDefault(userId, 0) +
                         if(currentTime - lastCreationTime < createBattleLimitDuration) 1 else 0

      userBattleCreationCount[userId] = currentCount

      currentCount to (currentCount >= createBattleLimit)
    }

    if(resetCount) {
      if(currentTime - socket.userLastBattleResetTime.getOrDefault(userId, 0L) >= createBattleTimeoutDuration) {
        socket.userBattleCreationCount[userId] = 0
      } else {
        Command(CommandName.CreateBattleTimeout).send(socket)
        return
      }
    }

    socket.userLastBattleResetTime[userId] = currentTime

    val handler = when(data.battleMode) {
      BattleMode.Deathmatch -> DeathmatchModeHandler.builder()
      BattleMode.TeamDeathmatch -> TeamDeathmatchModeHandler.builder()
      BattleMode.CaptureTheFlag -> CaptureTheFlagModeHandler.builder()
      BattleMode.ControlPoints -> ControlPointsModeHandler.builder()
    }

    // TODO(Assasans): Advanced map configuration
    val battle = Battle(
      coroutineContext,
      id = Battle.generateId(),
      title = data.name,
      map = mapRegistry.get(data.mapId, ServerMapTheme.getByClient(data.theme) ?: throw Exception("Unknown theme: ${data.theme}")),
      modeHandlerBuilder = handler
    )
    if(data.parkourMode) {
      battle.properties[BattleProperty.ParkourMode] = true
      battle.properties[BattleProperty.SuppliesCooldownEnabled] = false
    }

    battle.properties[BattleProperty.ProBattle] = data.proBattle

    if(data.proBattle) { // PRO-battle options have undefined value if proBattle is false
      battle.properties[BattleProperty.RearmingEnabled] = data.rearmingEnabled
    }

    battle.properties[BattleProperty.privateBattle] = data.privateBattle

    battle.properties[BattleProperty.WithoutBonuses] = data.withoutBonuses
    battle.properties[BattleProperty.WithoutCrystals] = data.withoutCrystals
    battle.properties[BattleProperty.WithoutSupplies] = data.withoutSupplies

    battle.properties[BattleProperty.MaxPeople] = data.maxPeopleCount
    battle.properties[BattleProperty.MinRank] = data.minRank
    battle.properties[BattleProperty.MaxRank] = data.maxRank

    battle.properties[BattleProperty.TimeLimit] = data.timeLimitInSec
    battle.properties[BattleProperty.ScoreLimit] = data.scoreLimit

    battle.properties[BattleProperty.AutoBalance] = data.autoBalance

    battle.properties[BattleProperty.FriendlyFireEnabled] = data.friendlyFire


    battleProcessor.battles.add(battle)

    battle.autoRestartHandler(battle)
    battle.manageBattleDeletion(battle)
    battle.manageBattleBonuses(battle)

    val battleJson = battle.toBattleData().toJson()
    val addBattle = Command(CommandName.AddBattle, battleJson)

    // Client must receive add_battle before select/show_battle_info, or the info panel stays empty.
    addBattle.send(socket)

    if (!battle.properties[BattleProperty.privateBattle]) {
      server.players
        .filter { it !== socket && it.screen == Screen.BattleSelect && it.active }
        .forEach { addBattle.send(it) }
    }

    socket.selectedBattle = battle
    battle.selectFor(socket)
    battle.showInfoFor(socket)
  }
  
  @CommandHandler(CommandName.ValidateUID)
  suspend fun validateUid(socket: UserSocket, uid: String) {
      val user = userRepository.getUser(uid)
      if (user != null) {
        Command(CommandName.ValidateResult, "CORRECT").send(socket)
      }
      Command(CommandName.ValidateResult, "INCORRECT").send(socket)
  }

  @CommandHandler(CommandName.CheckBattleName)
  suspend fun checkBattleName(socket: UserSocket, name: String) {
    // Pass-through
    Command(CommandName.SetCreateBattleName, name).send(socket)
  }

  /**
   * Notifications order:
   * - NotifyUserOnline
   * - NotifyUserRank
   * - NotifyPlayerJoinBattle / NotifyPlayerLeaveBattle
   * - NotifyUserPremium
   */
  @CommandHandler(CommandName.SubscribeUserUpdate)
  suspend fun subscribeUserUpdate(socket: UserSocket, username: String) {
    val target = server.players.singleOrNull { player -> player.user?.username == username }
    var targetUser = target?.user
    if(targetUser == null) {
      targetUser = userRepository.getUser(username) ?: throw Exception("User $username not found")
      logger.debug { "Fetched user $username from database" }
    }

    val subscription = userSubscriptionManager.getOrAdd(targetUser)

    // TODO(Assasans): Use StateFlow
    Command(
      CommandName.NotifyUserOnline,
      NotifyUserOnlineData(username = targetUser.username, online = target != null).toJson()
    ).send(socket)

    // TODO(Assasans): Save Job
    socket.coroutineScope.launch {
      subscription.rank.collect { rank ->
        Command(
          CommandName.NotifyUserRank,
          NotifyUserRankData(username = targetUser.username, rank = rank.value).toJson()
        ).send(socket)
      }
    }

    // TODO(Assasans): Maybe use StateFlow
    target?.battlePlayer?.let { player ->
      val battle = player.battle

      Command(
        CommandName.NotifyPlayerJoinBattle,
        NotifyPlayerJoinBattleData(
          userId = player.user.username,
          battleId = battle.id,
          mapName = battle.title,
          mode = battle.modeHandler.mode,
          privateBattle = battle.properties[BattleProperty.privateBattle],
          proBattle = battle.properties[BattleProperty.ProBattle],
          minRank = battle.properties[BattleProperty.MinRank],
          maxRank = battle.properties[BattleProperty.MaxRank]
        ).toJson()
      ).send(socket)
    }

    // TODO(Assasans): Use StateFlow
    Command(
      CommandName.NotifyUserPremium,
      NotifyUserPremiumData(username = targetUser.username, premiumTimeLeftInSeconds = targetUser.premium).toJson()
    ).send(socket)
  }

  @CommandHandler(CommandName.UnsubscribeUserUpdate)
  suspend fun unsubscribeUserUpdate(socket: UserSocket, username: String) {
    // TODO(Assasans): Cancel saved jobs
  }
}
