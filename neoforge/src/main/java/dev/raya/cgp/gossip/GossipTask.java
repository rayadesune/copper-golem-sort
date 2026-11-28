package dev.raya.cgp.gossip;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.Containers;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.MemoryEntry;
import dev.raya.cgp.memory.UnplaceableEntry;
import dev.raya.cgp.memory.UnplaceableRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Periodically merges the chest memory of copper golems that wander close to each other,
 * simulating a swarm passing knowledge along by proximity rather than through an instant,
 * server-wide registry. Also re-checks each golem's give-up marks against its known chests: a golem
 * that is currently empty-handed never gets to re-evaluate deposit chests on its own (vanilla only
 * proposes those while carrying an item), so without this periodic sweep a freed-up chest would
 * only be noticed once the TTL expires.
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
				revalidateUnplaceable(level, golem, now);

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

				UnplaceableRegistry unplaceableA = GolemMemoryStore.unplaceableOf(a);
				UnplaceableRegistry unplaceableB = GolemMemoryStore.unplaceableOf(b);
				UnplaceableRegistry mergedUnplaceable =
					UnplaceableRegistry.mergeFreshestWins(unplaceableA, unplaceableB, maxEntries);

				if (!mergedUnplaceable.asMap().equals(unplaceableA.asMap())
					|| !mergedUnplaceable.asMap().equals(unplaceableB.asMap())) {
					GolemMemoryStore.putUnplaceable(a, mergedUnplaceable);
					GolemMemoryStore.putUnplaceable(b, mergedUnplaceable);
				}
			}
		}
	}

	private static void revalidateUnplaceable(ServerLevel level, CopperGolem golem, long now) {
		UnplaceableRegistry unplaceable = GolemMemoryStore.unplaceableOf(golem);

		// Expired marks are dropped here rather than left for the read-time check: the empty-map
		// test just underneath is this method's early exit, and a map that never empties means a
		// golem which gave up once keeps scanning every known chest on every pass, forever.
		if (unplaceable.prune(CgpConfig.UNPLACEABLE_TTL_SECONDS.get(), now))
			GolemMemoryStore.markUnplaceableDirty(golem);

		if (unplaceable.isEmpty())
			return;

		ChestMemory memory = GolemMemoryStore.memoryOf(golem);
		boolean changed = false;

		for (Map.Entry<ChestKey, MemoryEntry> observed : memory.asMap().entrySet()) {
			if (unplaceable.isEmpty())
				break;

			ChestKey key = observed.getKey();
			if (!observed.getValue().isDepositTarget())
				continue;
			if (!key.dimension().equals(level.dimension().identifier()))
				continue;

			BlockPos pos = new BlockPos(key.x(), key.y(), key.z());
			// A remembered chest is up to 65 blocks away, which is further than the simulation
			// distance, so it can easily be in a chunk that is no longer loaded. Reading it would
			// force a synchronous chunk load on the server thread.
			if (!level.isLoaded(pos))
				continue;

			Container container = Containers.fullView(level, pos, level.getBlockState(pos));
			if (container == null)
				continue;

			for (Item item : List.copyOf(unplaceable.asMap().keySet())) {
				if (unplaceable.get(item).isEmpty())
					continue;
				if (acceptsItem(container, item)) {
					unplaceable.clear(item);
					changed = true;
				}
			}
		}

		if (changed)
			GolemMemoryStore.markUnplaceableDirty(golem);
	}

	/**
	 * Vanilla matches a deposit chest by "empty, or contains this exact item type anywhere" against
	 * the whole chest, not just its first slot.
	 */
	private static boolean acceptsItem(Container container, Item item) {
		boolean sawAnyItem = false;

		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty())
				continue;
			sawAnyItem = true;
			if (stack.getItem() == item)
				return true;
		}

		return !sawAnyItem;
	}

	/** Visible for the command's diagnostics. */
	public static Map<Item, UnplaceableEntry> marksOf(CopperGolem golem) {
		return GolemMemoryStore.unplaceableOf(golem).asMap();
	}
}
