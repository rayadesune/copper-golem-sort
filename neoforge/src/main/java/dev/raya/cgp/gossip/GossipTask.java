package dev.raya.cgp.gossip;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.PickupQueues;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.golem.CopperGolem;

/**
 * Periodically merges the chest memory of copper golems that wander close to each other,
 * simulating a swarm passing knowledge along by proximity rather than through an instant,
 * server-wide registry. Also trims each golem's pickup lists, since nothing else walks them.
 *
 * <p>Pickup lists themselves are not shared: a list says what <em>this</em> golem already tried, and
 * a neighbour that never attempted a stack must not inherit the conclusion that it can be skipped.
 *
 * <p>Driven from the server tick hook rather than a scheduler - NeoForge has none.
 */
public final class GossipTask {

	private static long ticks;

	private GossipTask() {
	}

	public static void tick(MinecraftServer server) {
		if (!CgpConfig.ENABLED.get())
			return;

		int interval = Math.max(1, CgpConfig.GOSSIP_INTERVAL_TICKS.get());
		if (++ticks % interval != 0)
			return;

		long now = System.currentTimeMillis();

		for (ServerLevel level : server.getAllLevels()) {
			List<CopperGolem> golems = golemsIn(level);
			if (golems.isEmpty())
				continue;

			for (CopperGolem golem : golems)
				pruneQueues(golem, now);

			CarryWatch.tick(level, golems);

			if (CgpConfig.GOSSIP_ENABLED.get() && golems.size() >= 2)
				gossip(level, golems);
		}

		GolemMemoryStore.flushDirty();
	}

	private static List<CopperGolem> golemsIn(ServerLevel level) {
		List<CopperGolem> golems = new ArrayList<>();
		for (Entity entity : level.getAllEntities()) {
			if (entity instanceof CopperGolem golem && golem.isAlive())
				golems.add(golem);
		}
		return golems;
	}

	private static void gossip(ServerLevel level, List<CopperGolem> golems) {
		double radius = CgpConfig.GOSSIP_RADIUS.get();
		double radiusSquared = radius * radius;
		int maxEntries = CgpConfig.MEMORY_MAX_ENTRIES.get();

		for (int i = 0; i < golems.size(); i++) {
			for (int j = i + 1; j < golems.size(); j++) {
				CopperGolem a = golems.get(i);
				CopperGolem b = golems.get(j);
				if (a.distanceToSqr(b) > radiusSquared)
					continue;

				ChestMemory memoryA = GolemMemoryStore.memoryOf(a);
				ChestMemory memoryB = GolemMemoryStore.memoryOf(b);
				ChestMemory merged = ChestMemory.mergeFreshestWins(memoryA, memoryB, maxEntries);

				// Only install when the merge actually taught anyone something - otherwise every
				// pass would mark both golems dirty and rewrite their custom data for nothing.
				boolean learned = !merged.asMap().equals(memoryA.asMap()) || !merged.asMap().equals(memoryB.asMap());
				if (!learned)
					continue;

				GolemMemoryStore.putMemory(a, merged);
				GolemMemoryStore.putMemory(b, merged);
			}
		}
	}

	/** Drops lists of chests the golem no longer serves; they are rebuilt from the chest on sight. */
	private static void pruneQueues(CopperGolem golem, long now) {
		PickupQueues queues = GolemMemoryStore.queuesOf(golem);
		if (queues.prune(CgpConfig.MEMORY_TTL_SECONDS.get(), now, CgpConfig.MEMORY_MAX_ENTRIES.get()))
			GolemMemoryStore.markQueuesDirty(golem);
	}
}
