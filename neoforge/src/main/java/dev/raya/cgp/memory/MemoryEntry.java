package dev.raya.cgp.memory;

import java.util.Set;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/**
 * What a golem last observed in one chest.
 *
 * <p>{@code firstItem} is whichever item occupies the first non-empty slot (what a golem would
 * actually pick up from a copper chest). {@code allItems} is every distinct item type present
 * anywhere in the chest, because vanilla matches a deposit target against the whole chest.
 *
 * <p>{@code hasFreeSlot} makes "can this chest take one more item" answerable without opening it
 * again: a shared category only qualifies while the chest still has an empty slot, since a
 * different item type cannot merge into an existing stack.
 *
 * <p>{@code copperChest} is recorded because a copper chest is the golem's own storage, never a
 * deposit target. Without it two copper chests holding the same item would each vouch for the
 * other and the item would look deliverable forever.
 */
public record MemoryEntry(ChestKey key, Item firstItem, Set<Item> allItems,
	boolean hasFreeSlot, boolean copperChest, long lastSeenEpochMillis) {

	public MemoryEntry {
		allItems = Set.copyOf(allItems);
	}

	public boolean isDepositTarget() {
		return !copperChest;
	}

	public boolean isEmpty() {
		return firstItem == Items.AIR;
	}

	public boolean contains(Item item) {
		return allItems.contains(item);
	}

	public boolean isStale(long ttlSeconds, long nowEpochMillis) {
		return nowEpochMillis - lastSeenEpochMillis > ttlSeconds * 1000L;
	}
}
