package dev.raya.cgp.memory;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import net.minecraft.world.entity.animal.golem.CopperGolem;

/**
 * Live per-golem state: what each golem knows about chests, and its pickup list. Weak keys so a
 * despawned entity's cache is reclaimed; the authoritative copy is always the entity's own custom
 * data, reloaded on demand.
 *
 * <p>The two are tracked separately because they are written by different code paths and are
 * usually not dirty at the same time - one shared flag would rewrite both whenever either changed.
 */
public final class GolemMemoryStore {

	private static final Map<CopperGolem, ChestMemory> CACHE = new WeakHashMap<>();
	private static final Map<CopperGolem, PickupLedger> LEDGERS = new WeakHashMap<>();
	private static final Set<CopperGolem> MEMORY_DIRTY = Collections.newSetFromMap(new WeakHashMap<>());
	private static final Set<CopperGolem> LEDGER_DIRTY = Collections.newSetFromMap(new WeakHashMap<>());

	private GolemMemoryStore() {
	}

	public static ChestMemory memoryOf(CopperGolem golem) {
		return CACHE.computeIfAbsent(golem, ChestMemoryCodec::load);
	}

	public static PickupLedger ledgerOf(CopperGolem golem) {
		return LEDGERS.computeIfAbsent(golem, PickupLedgerCodec::load);
	}

	public static void markDirty(CopperGolem golem) {
		MEMORY_DIRTY.add(golem);
	}

	public static void markLedgerDirty(CopperGolem golem) {
		LEDGER_DIRTY.add(golem);
	}

	/** Replaces a golem's live chest memory - gossip merges two memories and installs the result. */
	public static void putMemory(CopperGolem golem, ChestMemory memory) {
		CACHE.put(golem, memory);
		MEMORY_DIRTY.add(golem);
	}

	/** Replaces a golem's live pickup list - the same way gossip installs a merged one. */
	public static void putLedger(CopperGolem golem, PickupLedger ledger) {
		LEDGERS.put(golem, ledger);
		LEDGER_DIRTY.add(golem);
	}

	/** Writes any golem whose state changed since the last flush. Called from one server tick hook. */
	public static void flushDirty() {
		if (MEMORY_DIRTY.isEmpty() && LEDGER_DIRTY.isEmpty())
			return;

		for (CopperGolem golem : MEMORY_DIRTY) {
			ChestMemory memory = CACHE.get(golem);
			if (memory != null && golem.isAlive())
				ChestMemoryCodec.save(golem, memory);
		}
		MEMORY_DIRTY.clear();

		for (CopperGolem golem : LEDGER_DIRTY) {
			PickupLedger ledger = LEDGERS.get(golem);
			if (ledger != null && golem.isAlive())
				PickupLedgerCodec.save(golem, ledger);
		}
		LEDGER_DIRTY.clear();
	}

	public static void forget(CopperGolem golem) {
		CACHE.remove(golem);
		LEDGERS.remove(golem);
		MEMORY_DIRTY.remove(golem);
		LEDGER_DIRTY.remove(golem);
	}
}
