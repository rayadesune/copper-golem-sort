package dev.raya.cgp;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dev.raya.cgp.gossip.CarryWatch;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.PickupLedger;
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
 * chest, answered by this golem's {@link PickupLedger} - one ordered list of (item, chest) pairs,
 * first entry within reach wins, a stack that comes back unplaced moves to the end
 * ({@link #pickUp}, {@link #noteFailure}).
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
	 * Called for every candidate chest while the golem searches for a place to drop its load - or,
	 * empty-handed, for something to fetch.
	 *
	 * <p>For a deposit this records what is inside and answers "is this chest worth walking to at
	 * all": a golem that already knows a chest holds only planks should not walk 30 blocks to be
	 * turned away.
	 *
	 * <p>For a pickup the answer comes from the shared ledger alone, never from the chest: the walk
	 * only happens when this is the chest holding the entry that is currently first for this golem.
	 * Reading the container here would be an observation without contact, and contact is where the
	 * list is updated.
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
			if (!copperChest)
				return true;
			return isNextPickup(golem, key);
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

	/**
	 * True when this chest holds the entry the list is currently serving to this golem.
	 *
	 * <p>When the list has nothing within reach, every copper chest is fair game - that is how a
	 * golem discovers items nobody has looked at yet, and it is also what lets a golem whose list
	 * names only broken chests recover. The list itself only ever learns from contact, so this test
	 * never reads the container.
	 */
	private static boolean isNextPickup(CopperGolem golem, ChestKey key) {
		PickupLedger.Entry next = GolemMemoryStore.ledgerOf(golem)
			.next(golem.level(), golem.blockPosition());
		return next == null || next.chest().equals(key);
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

	/**
	 * Takes the next stack out of a copper chest, or returns an empty stack when there is nothing
	 * for this golem to take.
	 *
	 * <p>This is the one place the list is written from a chest, because it is the one place a golem
	 * is actually standing at one. The chest is brought into line first (gone types leave, new types
	 * are inserted at the front), then the first entry for this chest is taken. Vanilla would take
	 * the first non-empty slot; choosing the slot instead is what lets the chest stay exactly as its
	 * owner left it.
	 */
	public static ItemStack pickUp(CopperGolem golem, Container container, ChestKey key, long now) {
		if (!CgpConfig.ENABLED.get())
			return ItemStack.EMPTY;

		List<Item> present = presentItems(container);
		if (present.isEmpty())
			return ItemStack.EMPTY;

		PickupLedger ledger = GolemMemoryStore.ledgerOf(golem);
		if (ledger.observe(golem.level(), key, present, now, CgpConfig.MEMORY_MAX_ENTRIES.get()))
			GolemMemoryStore.markLedgerDirty(golem);

		Item next = choose(ledger, key, present);
		if (next == null)
			return ItemStack.EMPTY;

		int slot = slotOf(container, next);
		if (slot < 0)
			return ItemStack.EMPTY;

		ItemStack taken = container.removeItem(slot, Math.min(16, container.getItem(slot).getCount()));

		// Contact again: if that was the last of the type, the entry has nothing left to name.
		if (container.getItem(slot).isEmpty() && ledger.remove(key, next))
			GolemMemoryStore.markLedgerDirty(golem);

		return taken;
	}

	private static Item choose(PickupLedger ledger, ChestKey key, List<Item> present) {
		for (PickupLedger.Entry entry : ledger.entries()) {
			if (entry.chest().equals(key) && present.contains(entry.item()))
				return entry.item();
		}
		return null;
	}

	private static int slotOf(Container container, Item item) {
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (!stack.isEmpty() && stack.getItem() == item)
				return slot;
		}
		return -1;
	}

	/**
	 * A carry came back unplaced: that type moves to the end of the list. This is the only thing
	 * that ever reorders it - evidence, never a guess. When the rest of the list has been served,
	 * this entry is at the front again and gets its next try.
	 */
	public static void noteFailure(CopperGolem golem, ChestKey key, Item item, long now) {
		if (!CgpConfig.ENABLED.get() || key == null || item == null || item == Items.AIR)
			return;

		GolemMemoryStore.ledgerOf(golem).failed(key, item);
		GolemMemoryStore.markLedgerDirty(golem);

		if (CgpConfig.SIMILAR_DEBUG.get())
			ModLog.info("[cgp] {} gave up on {}, back of the list at {}", golem.getName().getString(),
				item, blockPos(key));
	}

	/** A delivery landed, so the type is welcome somewhere: its failure count is forgotten. */
	public static void noteDelivered(CopperGolem golem, ChestKey key, Item item) {
		if (!CgpConfig.ENABLED.get() || key == null || item == null || item == Items.AIR)
			return;

		if (GolemMemoryStore.ledgerOf(golem).delivered(key, item))
			GolemMemoryStore.markLedgerDirty(golem);
	}

	private static BlockPos blockPos(ChestKey key) {
		return new BlockPos(key.x(), key.y(), key.z());
	}
}
