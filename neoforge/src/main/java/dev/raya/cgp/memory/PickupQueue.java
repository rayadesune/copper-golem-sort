package dev.raya.cgp.memory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.world.item.Item;

/**
 * The pickup list of one copper chest: every item type the chest holds, in the order the golem
 * should try them.
 *
 * <p>This is the entire pickup rule. The first entry that is still in the chest and has served its
 * rest period is the one that gets taken; a type that came back unplaced moves to the back of the
 * list and rests there, so the next trip starts with the next type instead. A batch therefore
 * drains front to back and the stacks with nowhere to go simply collect at the end - there is no
 * second rule, no separate registry of "unplaceable" items, and the chest itself is never rewritten.
 *
 * <p>{@link #sync} is what keeps the list honest: the chest stays the source of truth, so a stack a
 * player removed leaves the list on the next look and an item a player added joins it at the back.
 * The existing order is never re-derived from the slots - that would forget every rotation and the
 * golem would start each pass with the same stuck stack again.
 */
public final class PickupQueue {

	private final List<QueueEntry> entries = new ArrayList<>();
	private long lastTouchedEpochMillis;

	public static PickupQueue of(List<QueueEntry> initial, long lastTouchedEpochMillis) {
		PickupQueue queue = new PickupQueue();
		queue.entries.addAll(initial);
		queue.lastTouchedEpochMillis = lastTouchedEpochMillis;
		return queue;
	}

	/**
	 * Brings the list in line with what the chest actually holds: gone types are dropped, new ones
	 * join at the back. Returns true when the list changed, which is what decides whether the
	 * golem's memory has to be written back.
	 *
	 * @param present the chest's item types in slot order - the order new entries are appended in
	 */
	public boolean sync(List<Item> present, long nowEpochMillis) {
		lastTouchedEpochMillis = nowEpochMillis;

		boolean changed = entries.removeIf(entry -> !present.contains(entry.item()));

		Set<Item> known = new HashSet<>();
		for (QueueEntry entry : entries)
			known.add(entry.item());

		for (Item item : present) {
			if (known.add(item)) {
				entries.add(QueueEntry.fresh(item));
				changed = true;
			}
		}
		return changed;
	}

	/** The type to take next, or null when nothing on the list is both present and ready. */
	public Item next(List<Item> present, long nowEpochMillis) {
		for (QueueEntry entry : entries) {
			if (entry.isReady(nowEpochMillis) && present.contains(entry.item()))
				return entry.item();
		}
		return null;
	}

	/**
	 * The type came back unplaced: to the back of the list, with a rest period. A type the list has
	 * not seen yet (its entry was dropped while the golem was carrying it) is appended rather than
	 * silently lost.
	 */
	public void failed(Item item, long nowEpochMillis, int baseSeconds) {
		lastTouchedEpochMillis = nowEpochMillis;

		for (int index = 0; index < entries.size(); index++) {
			QueueEntry entry = entries.get(index);
			if (!entry.item().equals(item))
				continue;
			entries.remove(index);
			entries.add(entry.retried(nowEpochMillis, baseSeconds));
			return;
		}

		entries.add(QueueEntry.fresh(item).retried(nowEpochMillis, baseSeconds));
	}

	/** A delivery landed: the entry keeps its place, only the back-off is forgotten. */
	public void delivered(Item item) {
		for (int index = 0; index < entries.size(); index++) {
			QueueEntry entry = entries.get(index);
			if (entry.item().equals(item)) {
				entries.set(index, entry.delivered());
				return;
			}
		}
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	public int size() {
		return entries.size();
	}

	public List<QueueEntry> entries() {
		return List.copyOf(entries);
	}

	public long lastTouchedEpochMillis() {
		return lastTouchedEpochMillis;
	}

	public boolean isStale(long ttlSeconds, long nowEpochMillis) {
		return nowEpochMillis - lastTouchedEpochMillis > ttlSeconds * 1000L;
	}
}
