package flashtanki.server.battles.weather

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mu.KotlinLogging
import flashtanki.server.ServerMapTheme
import flashtanki.server.battles.Battle
import flashtanki.server.battles.sendTo
import flashtanki.server.commands.Command
import flashtanki.server.commands.CommandName

/**
 * Isolated thunderstorm orchestrator. Broadcasts lightweight flash packets on
 * rain/STORM maps only. Does not touch supplies, bonuses, smoke, or self-destruct.
 */
class StormLightningProcessor(
  private val battle: Battle
) {
  companion object {
    const val MIN_DELAY_MS = 5_000L
    const val MAX_DELAY_MS = 15_000L
    const val MIN_DURATION_MS = 140
    const val MAX_DURATION_MS = 220
    const val MIN_INTENSITY = 0.75
    const val MAX_INTENSITY = 1.0
  }

  private val logger = KotlinLogging.logger { }
  private var job: Job? = null

  fun isEnabled(): Boolean =
    battle.map.theme == ServerMapTheme.Storm ||
      battle.map.visual.weather?.equals("rain", ignoreCase = true) == true

  fun start() {
    stop()
    if (!isEnabled()) {
      logger.debug { "Storm lightning disabled for battle ${battle.id} (theme=${battle.map.theme}, weather=${battle.map.visual.weather})" }
      return
    }

    job = battle.coroutineScope.launch {
      try {
        logger.debug { "Storm lightning started for battle ${battle.id}" }
        while (true) {
          val waitMs = Random.nextLong(MIN_DELAY_MS, MAX_DELAY_MS + 1)
          delay(waitMs)
          strike()
        }
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        logger.error(error) { "Storm lightning loop crashed in battle ${battle.id}" }
      }
    }
  }

  fun stop() {
    job?.cancel()
    job = null
  }

  private suspend fun strike() {
    val intensity = Random.nextDouble(MIN_INTENSITY, MAX_INTENSITY)
    val durationMs = Random.nextInt(MIN_DURATION_MS, MAX_DURATION_MS + 1)
    Command(
      CommandName.StormLightningFlash,
      intensity.toString(),
      durationMs.toString(),
      "1"
    ).sendTo(battle)
  }
}
