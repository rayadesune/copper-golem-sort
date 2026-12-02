package dev.raya.cgp.memory;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import net.minecraft.world.entity.animal.golem.CopperGolem;

/**
 * Live memory per golem. Weak keys so a despawned entity's cache is reclaimed; the authoritative
 * copy is always the entity's own custom data, reloaded on demand.
 *
 * <p>Chest memory and pickup lists are tracked separately because they are written by different
 * code paths and are usually not dirty at the same time - one shared flag would rewrite both
 * whenever either changed.
 */
public final class GolemMemoryStore {

	private static final Map<CopperGolem, ChestMemory> CACHE = new WeakHashMap<>();
	private static final Map<CopperGolem, PickupQueues> QUEUES = new WeakHashMap<>();
	private static final Set<CopperGolem> MEMORY_DIRTY = Collections.newSetFromMap(new WeakHashMap<>());
	private static final Set<CopperGolem> QUEUES_DIRTY = Collections.newSetFromMap(new WeakHashMap<>());

	private GolemMemoryStore() {
	}

	public static ChestMemory memoryOf(CopperGolem golem) {
		return CACHE.computeIfAbsent(golem, ChestMemoryCodec::load);
	}

	public static PickupQueues queuesOf(CopperGolem golem) {
		return QUEUES.computeIfAbsent(golem, PickupQueueCodec::load);
	}

	public static void markDirty(CopperGolem golem) {
		MEMORY_DIRTY.add(golem);
	}

	public static void markQueuesDirty(CopperGolem golem) {
		QUEUES_DIRTY.add(golem);
	}

	/** Replaces a golem's live chest memory - gossip merges two memories and installs the result. */
	public static void putMemory(CopperGolem golem, ChestMemory memory) {
		CACHE.put(golem, memory);
		MEMORY_DIRTY.add(golem);
	}

	/** Writes any golem whose memory changed since the last flush. Called from one server tick hook. */
	public static void flushDirty() {
		if (MEMORY_DIRTY.isEmpty() && QUEUES_DIRTY.isEmpty())
			return;

		for (CopperGolem golem : MEMORY_DIRTY) {
			ChestMemory memory = CACHE.get(golem);
			if (memory != null && golem.isAlive())
				ChestMemoryCodec.save(golem, memory);
		}
		MEMORY_DIRTY.clear();

		for (CopperGolem golem : QUEUES_DIRTY) {
			PickupQueues queues = QUEUES.get(golem);
			if (queues != null && golem.isAlive())
				PickupQueueCodec.save(golem, queues);
		}
		QUEUES_DIRTY.clear();
	}

	public static void forget(CopperGolem golem) {
		CACHE.remove(golem);
		QUEUES.remove(golem);
		MEMORY_DIRTY.remove(golem);
		QUEUES_DIRTY.remove(golem);
	}
}
