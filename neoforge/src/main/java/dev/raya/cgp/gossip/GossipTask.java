package dev.raya.cgp.gossip;

import java.util.ArrayList;
import java.util.List;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.PickupLedger;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.golem.CopperGolem;

/**
 * Periodically lets copper golems that wander close to each other exchange what they know: the
 * chest memory, and the pickup worklist.
 *
 * <p>The worklist is per golem and travels by proximity, not through a server-wide object. That is
 * deliberate: a golem sorting one base must not inherit the sheets of a golem working another base
 * across the world, and two golems eight blocks apart should not each re-discover the same stacks.
 * Sharing is exactly "close enough to gossip" - the same radius the chest memory already uses.
 *
 * <p>The same pass, far less often, also looks for copper chests this golem has no sheet for yet.
 * That is what gives the rotation its turns: three chests in the base mean three sheets, and a
 * fourth chest added later appends a fourth turn instead of waiting to be stumbled upon.
 *
 * <p>Driven from the server tick hook rather than a scheduler - NeoForge has none.
 */
public final class GossipTask {

	/** Gossip passes between two scans for new copper chests (30 ticks each => once a minute). */
	private static final int DISCOVERY_PASSES = 40;

	/** Radius a chest has to be within to get a sheet - vanilla's own transport search range. */
	private static final int DISCOVERY_RADIUS = 32;

	private static long ticks;
	private static long passes;

	private GossipTask() {
	}

	public static void tick(MinecraftServer server) {
		if (!CgpConfig.ENABLED.get())
			return;

		int interval = Math.max(1, CgpConfig.GOSSIP_INTERVAL_TICKS.get());
		if (++ticks % interval != 0)
			return;

		passes++;
		boolean discover = (passes - 1) % DISCOVERY_PASSES == 0;

		for (ServerLevel level : server.getAllLevels()) {
			List<CopperGolem> golems = golemsIn(level);
			if (golems.isEmpty())
				continue;

			if (discover)
				discoverChests(level, golems);

			CarryWatch.tick(level, golems);

			if (CgpConfig.GOSSIP_ENABLED.get() && golems.size() >= 2)
				gossip(level, golems);
		}

		GolemMemoryStore.flushDirty();
	}

	private static void discoverChests(ServerLevel level, List<CopperGolem> golems) {
		for (CopperGolem golem : golems) {
			if (GolemMemoryStore.ledgerOf(golem)
				.discover(level, golem.blockPosition(), DISCOVERY_RADIUS)) {
				GolemMemoryStore.markLedgerDirty(golem);
			}
		}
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
				if (!merged.asMap().equals(memoryA.asMap()) || !merged.asMap().equals(memoryB.asMap())) {
					GolemMemoryStore.putMemory(a, merged);
					GolemMemoryStore.putMemory(b, merged);
				}

				PickupLedger ledgerA = GolemMemoryStore.ledgerOf(a);
				PickupLedger ledgerB = GolemMemoryStore.ledgerOf(b);
				PickupLedger mergedLedger = PickupLedger.merge(ledgerA, ledgerB, maxEntries);

				// merge() answers with one of its inputs when there is nothing to learn, so identity
				// is the cheap test that keeps two agreeing golems from writing every pass.
				if (mergedLedger != ledgerA || mergedLedger != ledgerB) {
					GolemMemoryStore.putLedger(a, mergedLedger);
					GolemMemoryStore.putLedger(b, mergedLedger);
				}
			}
		}
	}
}
