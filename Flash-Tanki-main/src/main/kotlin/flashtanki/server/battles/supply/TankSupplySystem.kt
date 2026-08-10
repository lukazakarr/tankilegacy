package flashtanki.server.battles.supply

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import mu.KotlinLogging
import flashtanki.server.battles.BattleTank
import flashtanki.server.battles.effect.*
import flashtanki.server.battles.sendTo
import flashtanki.server.client.send
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName
import flashtanki.server.extensions.launchDelayed

/**
 * Canonical supply ids (garage / network).
 */
object SupplyIds {
  const val HEALTH = "health"
  const val ARMOR = "armor"
  const val DOUBLE_DAMAGE = "double_damage"
  const val N2O = "n2o"
  const val MINE = "mine"
  const val GOLD = "gold"

  /** Core action group — shared-delay state machine. */
  val CORE: Set<String> = setOf(HEALTH, ARMOR, DOUBLE_DAMAGE, N2O)

  /** Independent timers — never touch core shared delay. */
  val INDEPENDENT: Set<String> = setOf(MINE, GOLD)

  fun isCore(id: String): Boolean = id in CORE
  fun isIndependent(id: String): Boolean = id in INDEPENDENT
}

enum class SupplySlotPhase {
  Ready,
  Active,
  IndividualCooldown,
  SharedDelay
}

/**
 * Per-core-slot timers. Individual cooldown always wins over shared delay.
 */
class SupplySlotState {
  var activeUntil: Instant? = null
  /** Absolute end of the 60s individual cooldown window (starts at activation). */
  var individualUntil: Instant? = null
  var sharedUntil: Instant? = null

  fun reset() {
    activeUntil = null
    individualUntil = null
    sharedUntil = null
  }

  fun phase(now: Instant): SupplySlotPhase {
    val active = activeUntil
    if (active != null && now < active) return SupplySlotPhase.Active

    val individual = individualUntil
    if (individual != null && now < individual) return SupplySlotPhase.IndividualCooldown

    val shared = sharedUntil
    if (shared != null && now < shared) return SupplySlotPhase.SharedDelay

    return SupplySlotPhase.Ready
  }

  fun isBlocked(now: Instant): Boolean = phase(now) != SupplySlotPhase.Ready

  /** Remaining ms until the slot may be used again (any blocking phase). */
  fun blockedRemainingMs(now: Instant): Long {
    val ends = listOfNotNull(activeUntil, individualUntil, sharedUntil)
      .filter { it > now }
    if (ends.isEmpty()) return 0L
    return (ends.maxOrNull()!! - now).inWholeMilliseconds.coerceAtLeast(0)
  }
}

/**
 * Authoritative supply state machine for one tank.
 *
 * Per-item Active/Cooldown windows come straight from [TankEffect.duration] /
 * [TankEffect.cooldown] (single source of truth — mirrors the original
 * ProTanki `BattleSupplyHandler.activateItem` blocktime = duration + cooldown
 * calculation) instead of duplicated hardcoded constants, so the HUD state and
 * the actual effect timing can never drift apart.
 *
 * Shared Delay (this project's addition, not in vanilla ProTanki): 4s on other
 * core supplies after the 1st core use, 6s after the 2nd+ overlapping use.
 * Gold / Mine: independent readyAt only, also derived from their effect.cooldown.
 */
class TankSupplySystem(private val tank: BattleTank) {
  private val logger = KotlinLogging.logger { }

  companion object {
    /** Shared delay applied to other core supplies after the first core use. */
    val SHARED_DELAY_AFTER_FIRST: Duration = 4.seconds
    /** Shared delay applied to other core supplies after the second+ overlapping use. */
    val SHARED_DELAY_AFTER_SECOND: Duration = 6.seconds
  }

  val coreSlots: MutableMap<String, SupplySlotState> =
    SupplyIds.CORE.associateWith { SupplySlotState() }.toMutableMap()

  /** Independent item ready times (mine / gold). */
  val independentReadyAt: MutableMap<String, Instant> = mutableMapOf()

  /** Pending gray-HUD jobs keyed by supply id — cancelled on re-activate. */
  private val grayJobs: MutableMap<String, kotlinx.coroutines.Job> = mutableMapOf()

  fun reset() {
    grayJobs.values.forEach { it.cancel() }
    grayJobs.clear()
    coreSlots.values.forEach { it.reset() }
    independentReadyAt.clear()
  }

  fun phase(item: String, now: Instant = Clock.System.now()): SupplySlotPhase {
    if (SupplyIds.isIndependent(item)) {
      val ready = independentReadyAt[item] ?: return SupplySlotPhase.Ready
      return if (now < ready) SupplySlotPhase.IndividualCooldown else SupplySlotPhase.Ready
    }
    return coreSlots[item]?.phase(now) ?: SupplySlotPhase.Ready
  }

  fun isBlocked(item: String, now: Instant = Clock.System.now()): Boolean {
    if (SupplyIds.isIndependent(item)) {
      val ready = independentReadyAt[item] ?: return false
      return now < ready
    }
    return coreSlots[item]?.isBlocked(now) == true
  }

  fun blockedRemainingMs(item: String, now: Instant = Clock.System.now()): Long {
    if (SupplyIds.isIndependent(item)) {
      val ready = independentReadyAt[item] ?: return 0L
      return (ready - now).inWholeMilliseconds.coerceAtLeast(0)
    }
    return coreSlots[item]?.blockedRemainingMs(now) ?: 0L
  }

  fun countActiveCore(now: Instant = Clock.System.now()): Int =
    coreSlots.count { (_, slot) -> slot.phase(now) == SupplySlotPhase.Active }

  /**
   * @param consumeInventory false for map bonus boxes (instant activate, no stock use)
   * @param sendCountDecrement true → ClientActivateItem third arg true (garage use)
   *
   * Map boxes **always** activate (bypass gray / shared delay). Garage hotkeys respect locks.
   */
  suspend fun tryActivate(
    item: String,
    consumeInventory: Boolean,
    sendCountDecrement: Boolean
  ): Boolean {
    val now = Clock.System.now()
    val socket = tank.socket
    val player = tank.player
    val fromMap = !consumeInventory
    val cooldownEnabled = player.battle.properties[
      flashtanki.server.battles.BattleProperty.SuppliesCooldownEnabled
    ]

    if (!fromMap) {
      if (isBlocked(item, now)) {
        // Resync the pressed slot and any other blocked core HUDs (shared delay desync).
        resyncHud(item, now)
        if (SupplyIds.isCore(item)) {
          for (id in SupplyIds.CORE) {
            if (id != item && isBlocked(id, now)) {
              resyncHud(id, now)
            }
          }
        }
        return false
      }
      if (isEffectRunning(item)) {
        resyncActiveHud(item)
        return false
      }
    } else {
      // Map box: force-use this supply even during gray CD / shared delay.
      removeRunningEffect(item)
      grayJobs.remove(item)?.cancel()
      if (SupplyIds.isCore(item)) {
        coreSlots.getOrPut(item) { SupplySlotState() }.reset()
      } else {
        independentReadyAt.remove(item)
      }
    }

    val effect = createEffect(item) ?: return false
    tank.effects.add(effect)
    effect.run()

    // Foreground yellow only — gray is scheduled after active ends.
    // Mirrors reference: blocktime for the foreground bar is the effect's own duration.
    val activeMs = effect.duration?.inWholeMilliseconds ?: 0L
    Command(
      CommandName.ClientActivateItem,
      effect.info.name,
      activeMs.toString(),
      sendCountDecrement.toString()
    ).send(socket)

    if (!cooldownEnabled) return true

    if (SupplyIds.isCore(item)) {
      applyCoreActivation(item, now, effect)
    } else {
      applyIndependentActivation(item, now, effect)
    }

    logger.debug {
      "Supply activate item=$item mapBox=$fromMap user=${player.user.username}"
    }
    return true
  }

  private suspend fun removeRunningEffect(item: String) {
    val existing = findEffect(item) ?: return
    tank.effects.remove(existing)
    try {
      existing.deactivate()
      Command(
        CommandName.DisableEffect,
        tank.id,
        existing.info.id.toString(),
        false.toString()
      ).sendTo(tank.battle)
    } catch (_: Exception) {
      // New effect still proceeds.
    }
  }

  private suspend fun applyCoreActivation(item: String, now: Instant, effect: TankEffect) {
    val slot = coreSlots.getOrPut(item) { SupplySlotState() }
    val alreadyActiveCore = countActiveCore(now) // before marking this slot active

    val activeDuration = effect.duration ?: Duration.ZERO
    val cooldown = effect.cooldown ?: Duration.ZERO

    slot.activeUntil = now + activeDuration
    slot.individualUntil = now + activeDuration + cooldown
    slot.sharedUntil = null

    val grayMs = cooldown.inWholeMilliseconds
    val effectName = effect.info.name
    grayJobs.remove(item)?.cancel()
    grayJobs[item] = tank.player.coroutineScope.launchDelayed(activeDuration) {
      Command(CommandName.ActivateCooldown, effectName, grayMs.toString()).send(tank.socket)
    }

    // 1st core use (none active) → 4s on others; 2nd+ while any still active → 6s.
    val sharedDelay = when {
      alreadyActiveCore <= 0 -> SHARED_DELAY_AFTER_FIRST
      else -> SHARED_DELAY_AFTER_SECOND
    }
    applySharedDelay(except = item, delay = sharedDelay, now = now)
  }

  private suspend fun applySharedDelay(except: String, delay: Duration, now: Instant) {
    val until = now + delay
    for (id in SupplyIds.CORE) {
      if (id == except) continue
      val slot = coreSlots.getOrPut(id) { SupplySlotState() }
      val phase = slot.phase(now)
      // Never overwrite Active or IndividualCooldown — shared is lowest priority.
      if (phase == SupplySlotPhase.Active || phase == SupplySlotPhase.IndividualCooldown) {
        continue
      }
      val currentShared = slot.sharedUntil
      if (currentShared == null || until > currentShared) {
        slot.sharedUntil = until
      }
      val remaining = (slot.sharedUntil!! - now).inWholeMilliseconds.coerceAtLeast(0)
      if (remaining > 0) {
        Command(CommandName.ActivateDependedCooldown, id, remaining.toString()).send(tank.socket)
      }
    }
  }

  private suspend fun applyIndependentActivation(item: String, now: Instant, effect: TankEffect) {
    val cd = effect.cooldown ?: return
    independentReadyAt[item] = now + cd
    Command(CommandName.ActivateCooldown, effect.info.name, cd.inWholeMilliseconds.toString()).send(tank.socket)
  }

  suspend fun resyncHud(item: String, now: Instant = Clock.System.now()) {
    val remaining = blockedRemainingMs(item, now)
    if (remaining <= 0) return

    val phase = phase(item, now)
    val cmd = when {
      phase == SupplySlotPhase.Active -> {
        resyncActiveHud(item)
        return
      }
      phase == SupplySlotPhase.SharedDelay && SupplyIds.isCore(item) ->
        CommandName.ActivateDependedCooldown
      else -> CommandName.ActivateCooldown
    }
    Command(cmd, item, remaining.toString()).send(tank.socket)
  }

  suspend fun resyncActiveHud(item: String) {
    val effect = findEffect(item) ?: return
    val started = effect.startTime ?: return
    val duration = effect.duration ?: return
    val elapsed = Clock.System.now() - started
    val remaining = (duration - elapsed).inWholeMilliseconds.coerceAtLeast(0)
    if (remaining <= 0) return
    Command(
      CommandName.ClientActivateItem,
      effect.info.name,
      remaining.toString(),
      false.toString()
    ).send(tank.socket)
  }

  fun createEffect(item: String): TankEffect? = when (item) {
    SupplyIds.HEALTH -> RepairKitEffect(tank)
    SupplyIds.ARMOR -> DoubleArmorEffect(tank)
    SupplyIds.DOUBLE_DAMAGE -> DoubleDamageEffect(tank)
    SupplyIds.N2O -> NitroEffect(tank)
    SupplyIds.MINE -> MineEffect(tank)
    SupplyIds.GOLD -> DropGoldBoxEffect(tank)
    else -> null
  }

  fun isEffectRunning(item: String): Boolean = findEffect(item) != null

  fun findEffect(item: String): TankEffect? = tank.effects.firstOrNull {
    when (item) {
      SupplyIds.HEALTH -> it is RepairKitEffect
      SupplyIds.ARMOR -> it is DoubleArmorEffect
      SupplyIds.DOUBLE_DAMAGE -> it is DoubleDamageEffect
      SupplyIds.N2O -> it is NitroEffect
      SupplyIds.MINE -> it is MineEffect
      SupplyIds.GOLD -> it is DropGoldBoxEffect
      else -> false
    }
  }
}
