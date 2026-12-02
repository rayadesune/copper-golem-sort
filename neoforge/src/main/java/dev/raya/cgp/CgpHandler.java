package dev.raya.cgp;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dev.raya.cgp.gossip.CarryWatch;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.PickupQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * The decisions the mixins ask for. Kept out of the mixin classes so the logic can be read (and
 * tested) without mixin plumbing in the way.
 *
 * <p>Two questions live here. Deposits: which container accepts what the golem carries
 * ({@link #acceptsDeposit}, {@link #worthVisiting}). Pickups: which stack to take out of a copper
 * chest, answered by that chest's {@link PickupQueue} - one ordered list, first ready entry wins,
 * a stack that comes back unplaced moves to the back ({@link #slotToPickUp}, {@link #noteFailure}).
 */
public final class CgpHandler {

	private CgpHandler() {
	}

	/**
	 * Vanilla rejects a chest that neither is empty nor holds the exact same item. Answer the
	 * question again with the same-category rule on top.
	 *
	 * <p>A category match alone is not enough: a different item type cannot merge into an existing
	 * stack, so the chest must also still have a free slot (unless the user disabled that guard).
	 */
	public static boolean acceptsDeposit(CopperGolem golem, Container container) {
		if (!CgpConfig.ENABLED.get())
			return false;

		SimilarItems similar = CgpMod.similarItems();
		if (!similar.enabled())
			return false;

		ItemStack hand = golem.getMainHandItem();
		if (hand.isEmpty())
			return false;

		boolean sharedCategory = false;
		boolean hasFreeSlot = false;

		// Both facts must be collected over the whole chest: breaking out on the first shared
		// category would leave an empty slot that comes later unseen, and the free-slot guard below
		// would then reject a perfectly good target.
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty()) {
				hasFreeSlot = true;
				continue;
			}
			if (similar.shareGroup(hand, stack))
				sharedCategory = true;
		}

		if (!sharedCategory)
			return false;

		if (similar.requireEmptySlot() && !hasFreeSlot)
			return false;

		if (similar.debug()) {
			String[] groups = similar.groupNamesOf(hand.getItem());
			ModLog.info("[cgp] {} -> {} accepted via category {}",
				hand.getItem(), container.getClass().getSimpleName(), String.join(",", groups));
		}
		return true;
	}

	/** Snapshot of what is inside a container, used to refresh a golem's memory. */
	public record ObservedContents(Item firstItem, Set<Item> allItems, boolean hasFreeSlot) {
	}

	public static ObservedContents observe(Container container) {
		Item first = Items.AIR;
		Set<Item> all = new LinkedHashSet<>();
		boolean free = false;

		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty()) {
				free = true;
				continue;
			}
			if (first == Items.AIR)
				first = stack.getItem();
			all.add(stack.getItem());
		}

		return new ObservedContents(first, all, free);
	}

	public static void recordObservation(CopperGolem golem, ChestMemory memory, ChestKey key,
		Container container, boolean copperChest, long now) {
		ObservedContents observed = observe(container);
		memory.recordObservation(key, observed.firstItem(), observed.allItems(), observed.hasFreeSlot(),
			copperChest, now, CgpConfig.MEMORY_MAX_ENTRIES.get());
	}

	/**
	 * Called for every candidate chest while the golem searches for a place to drop its load.
	 * Records what is inside and answers "is this chest worth walking to at all".
	 *
	 * <p>Returning false skips the chest entirely, which is the whole point of the memory: a golem
	 * that already knows a chest holds only planks should not walk 30 blocks to be turned away.
	 */
	public static boolean worthVisiting(CopperGolem golem, Container container, ChestKey key,
		boolean copperChest, long now) {
		if (!CgpConfig.ENABLED.get())
			return true;

		ChestMemory memory = GolemMemoryStore.memoryOf(golem);

		// The deposit hook is only handed a Container, and a double chest's container is a
		// CompoundContainer with no position - so the position observed here is kept for it. The
		// container instance itself is the exact one the deposit will receive, which makes it the
		// reliable answer (the per-golem hint is the fallback).
		CgpTargets.remember(golem, blockPos(key));
		CgpTargets.rememberContainer(container, blockPos(key));

		recordObservation(golem, memory, key, container, copperChest, now);
		GolemMemoryStore.markDirty(golem);

		ItemStack hand = golem.getMainHandItem();
		if (hand.isEmpty()) {
			// Looking for something to pick up. The chest's own list answers whether there is
			// anything to take: every stack in it may be resting after a trip that went nowhere, in
			// which case walking over would only re-carry the same stack around again.
			if (copperChest && !hasPickableNow(golem, container, key, now))
				return false;
			return true;
		}

		// Everything vanilla itself would accept stays untouched.
		if (container.isEmpty()) {
			CarryWatch.targetAccepted(golem);
			return true;
		}

		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (!stack.isEmpty() && ItemStack.isSameItem(stack, hand)) {
				CarryWatch.targetAccepted(golem);
				return true;
			}
		}

		if (acceptsDeposit(golem, container)) {
			CarryWatch.targetAccepted(golem);
			return true;
		}

		if (CgpConfig.SIMILAR_DEBUG.get()) {
			// One line per chest per item was up to 88 lines a second and told nobody anything new:
			// the summary keeps "which item, how many attempts, how many chests" instead.
			SkipSummary.record(hand.getItem().toString(), key.toString());
		}
		return false;
	}

	/** The item types a chest holds, in slot order, one entry per type. */
	public static List<Item> presentItems(Container container) {
		List<Item> present = new ArrayList<>();
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (!stack.isEmpty() && !present.contains(stack.getItem()))
				present.add(stack.getItem());
		}
		return present;
	}

	/** True when the chest's list has something that can be taken right now. */
	public static boolean hasPickableNow(CopperGolem golem, Container container, ChestKey key, long now) {
		return slotToPickUp(golem, container, key, now) >= 0;
	}

	/**
	 * Which slot a pickup should take from, or -1 when the chest has nothing to offer right now.
	 *
	 * <p>The chest's {@link PickupQueue} decides, and only it: the first entry that is still in the
	 * chest and out of its rest period is the one that gets taken. Vanilla would take the first
	 * non-empty slot, which is why this fork used to rewrite the chest instead - choosing the slot
	 * keeps the chest exactly as its owner left it, and there is no second place that has to agree
	 * about what comes first.
	 *
	 * <p>-1 is not an error: it means every stack in the chest is resting after a trip that ended
	 * nowhere, so the chest is left alone until the next one comes due.
	 */
	public static int slotToPickUp(CopperGolem golem, Container container, ChestKey self, long now) {
		if (!CgpConfig.ENABLED.get() || container.isEmpty())
			return -1;

		List<Item> present = presentItems(container);
		PickupQueue queue = queueOf(golem, self);
		if (queue.sync(present, now))
			GolemMemoryStore.markQueuesDirty(golem);

		Item next = queue.next(present, now);
		if (next == null)
			return -1;

		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (!stack.isEmpty() && stack.getItem() == next)
				return slot;
		}
		return -1;
	}

	/**
	 * A carry came back unplaced: that type moves to the back of its chest's list and rests there.
	 * This is the only thing that ever demotes a stack - evidence, never a guess.
	 */
	public static void noteFailure(CopperGolem golem, ChestKey key, Item item, long now) {
		if (!CgpConfig.ENABLED.get() || key == null || item == null || item == Items.AIR)
			return;

		queueOf(golem, key).failed(item, now, CgpConfig.RETRY_SECONDS.get());
		GolemMemoryStore.markQueuesDirty(golem);

		if (CgpConfig.SIMILAR_DEBUG.get())
			ModLog.info("[cgp] {} gave up on {}, back of the list at {}", golem.getName().getString(),
				item, blockPos(key));
	}

	/** A delivery landed, so the type is welcome somewhere: its back-off is forgotten. */
	public static void noteDelivered(CopperGolem golem, ChestKey key, Item item) {
		if (!CgpConfig.ENABLED.get() || key == null || item == null || item == Items.AIR)
			return;

		queueOf(golem, key).delivered(item);
		GolemMemoryStore.markQueuesDirty(golem);
	}

	public static PickupQueue queueOf(CopperGolem golem, ChestKey key) {
		return GolemMemoryStore.queuesOf(golem).get(key);
	}

	private static BlockPos blockPos(ChestKey key) {
		return new BlockPos(key.x(), key.y(), key.z());
	}
}
