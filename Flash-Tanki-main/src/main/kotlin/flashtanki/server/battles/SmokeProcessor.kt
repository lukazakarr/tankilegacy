package flashtanki.server.battles

interface ISmokeProcessor {
  val battle: Battle
  val smokes: MutableMap<Int, BattleSmoke>

  fun incrementId()
  suspend fun spawn(smoke: BattleSmoke)
  suspend fun deactivateAll(player: BattlePlayer)
  fun countFor(player: BattlePlayer): Int
}

class SmokeProcessor(
  override val battle: Battle
) : ISmokeProcessor {
  override val smokes: MutableMap<Int, BattleSmoke> = mutableMapOf()
  var nextId: Int = 0

  override fun incrementId() {
    nextId++
  }

  override suspend fun spawn(smoke: BattleSmoke) {
    smokes[smoke.id] = smoke
    smoke.spawn()
  }

  override suspend fun deactivateAll(player: BattlePlayer) {
    val toRemove = smokes.values.filter { it.owner == player }.toList()
    toRemove.forEach { it.remove() }
  }

  override fun countFor(player: BattlePlayer): Int =
    smokes.values.count { it.owner == player }
}
