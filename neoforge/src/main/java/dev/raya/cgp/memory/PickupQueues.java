package dev.raya.cgp.memory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One pickup list per copper chest, for one golem.
 *
 * <p>Deliberately not gossiped. A list records what <em>this</em> golem already tried and how a
 * particular chest drained on its last passes; sharing it would make a neighbour skip a stack it
 * never attempted, which is the one thing the list must not do. What is worth sharing - which chest
 * holds what - is {@link ChestMemory}, and that still travels.
 */
public final class PickupQueues {

	private final Map<ChestKey, PickupQueue> queues = new LinkedHashMap<>();

	public static PickupQueues of(Map<ChestKey, PickupQueue> initial) {
		PickupQueues all = new PickupQueues();
		all.queues.putAll(initial);
		return all;
	}

	/** The list for a chest, created empty on first use. */
	public PickupQueue get(ChestKey key) {
		return queues.computeIfAbsent(key, ignored -> new PickupQueue());
	}

	public boolean has(ChestKey key) {
		return queues.containsKey(key);
	}

	public Map<ChestKey, PickupQueue> asMap() {
		return Map.copyOf(queues);
	}

	public int size() {
		return queues.size();
	}

	/**
	 * Drops lists that are empty or that no golem has looked at within the TTL, then trims the rest
	 * to {@code maxEntries} oldest-first. Returns true when anything went, so the caller knows to
	 * write the golem's memory back.
	 */
	public boolean prune(long ttlSeconds, long nowEpochMillis, int maxEntries) {
		boolean changed = queues.values().removeIf(
			queue -> queue.isEmpty() || queue.isStale(ttlSeconds, nowEpochMillis));

		while (queues.size() > maxEntries) {
			ChestKey stalest = null;
			long oldest = Long.MAX_VALUE;
			for (Map.Entry<ChestKey, PickupQueue> entry : queues.entrySet()) {
				if (entry.getValue().lastTouchedEpochMillis() < oldest) {
					oldest = entry.getValue().lastTouchedEpochMillis();
					stalest = entry.getKey();
				}
			}
			if (stalest == null)
				break;
			queues.remove(stalest);
			changed = true;
		}
		return changed;
	}
}
