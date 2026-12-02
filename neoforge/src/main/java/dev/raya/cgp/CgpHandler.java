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
 * chest, answered by this golem's {@link PickupLedger} - one sheet per chest, served in rotation,
 * first entry of the active sheet wins, a stack that comes back unplaced moves to the end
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
	 * <p>For a pickup the answer comes from the worklist alone, never from the chest: the walk only
	 * happens when this is the chest whose sheet the rotation is currently serving. Reading the
	 * container here would be an observation without contact, and contact is where a sheet is
	 * refreshed.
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
	 * True when this chest is the one the golem should walk to next.
	 *
	 * <p>The rotation serves one sheet at a time, so this chest is only interesting when it
	 * <em>is</em> that sheet. Before any copper chest has been discovered there is no active sheet,
	 * and then every copper chest is fair game - the first one the golem touches becomes the start
	 * of the rotation.
	 */
	private static boolean isNextPickup(CopperGolem golem, ChestKey key) {
		PickupLedger ledger = GolemMemoryStore.ledgerOf(golem);
		if (ledger.active() == null)
			return true;
		return ledger.isActive(key);
	}

	/**
	 * Vanilla found no chest at all to walk to while this golem was empty-handed. The rotation was
	 * pointing at a chest the golem cannot reach - removed, outside the behaviour's search radius,
	 * or with no path - so give the next sheet its turn instead of standing still until something
	 * else changes.
	 */
	public static void onNoTargetEmptyHanded(CopperGolem golem) {
		if (!CgpConfig.ENABLED.get() || !golem.getMainHandItem().isEmpty())
			return;

		if (GolemMemoryStore.ledgerOf(golem).skipActive())
			GolemMemoryStore.markLedgerDirty(golem);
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
	 * <p>This is one of the two places a sheet is written from a chest, because it is one of the
	 * two places a golem is actually standing at one ({@link #onReachedChest} is the other). The
	 * sheet is brought into line first (gone types leave, new types are inserted at the front),
	 * then the head of the <b>active</b> sheet is taken - a chest that is not this round's turn is
	 * observed but not emptied. Vanilla would take the first non-empty slot; choosing the slot
	 * instead is what lets the chest stay exactly as its owner left it.
	 */
	public static ItemStack pickUp(CopperGolem golem, Container container, ChestKey key, long now) {
		if (!CgpConfig.ENABLED.get())
			return ItemStack.EMPTY;

		PickupLedger ledger = GolemMemoryStore.ledgerOf(golem);
		List<Item> present = presentItems(container);

		if (ledger.observe(golem.level(), key, present, now, CgpConfig.MEMORY_MAX_ENTRIES.get()))
			GolemMemoryStore.markLedgerDirty(golem);

		// Contact with a chest that is not this round's turn refreshes its sheet but never takes
		// from it - otherwise the rotation would mean nothing.
		if (!ledger.isActive(key) || present.isEmpty())
			return ItemStack.EMPTY;

		PickupLedger.Entry next = ledger.head(key, present);
		if (next == null)
			return ItemStack.EMPTY;

		int slot = slotOf(container, next.item());
		if (slot < 0)
			return ItemStack.EMPTY;

		ItemStack taken = container.removeItem(slot, Math.min(16, container.getItem(slot).getCount()));

		boolean changed = false;

		// Contact again: if that was the last of the type, the entry has nothing left to name.
		if (container.getItem(slot).isEmpty() && ledger.remove(key, next.item()))
			changed = true;

		// One entry took its turn; when it was the last one the rotation moves to the next sheet.
		if (ledger.took(key))
			changed = true;

		if (changed)
			GolemMemoryStore.markLedgerDirty(golem);

		return taken;
	}

	/**
	 * A golem arrived at a copper chest. Called from the moment the behaviour stops walking and
	 * starts interacting, which is the only reliable "contact" signal for a chest that turns out to
	 * hold nothing - vanilla never calls {@code pickUpItems} then, so without this a rotation could
	 * be stuck on a chest a player had emptied.
	 *
	 * <p>Refreshes that chest's sheet and, when that was the visit the rotation asked for, lets the
	 * round begin (or finish at once, if the chest really is empty).
	 */
	public static void onReachedChest(CopperGolem golem, Container container, ChestKey key, long now) {
		if (!CgpConfig.ENABLED.get() || key == null)
			return;

		PickupLedger ledger = GolemMemoryStore.ledgerOf(golem);
		if (ledger.observe(golem.level(), key, presentItems(container), now,
			CgpConfig.MEMORY_MAX_ENTRIES.get()))
			GolemMemoryStore.markLedgerDirty(golem);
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
	 * A carry came back unplaced: that type moves to the end of its own sheet. This is the only
	 * thing that ever reorders it - evidence, never a guess. When the rest of the sheet has been
	 * served, this entry is at the front again and gets its next try.
	 */
	public static void noteFailure(CopperGolem golem, ChestKey key, Item item, long now) {
		if (!CgpConfig.ENABLED.get() || key == null || item == null || item == Items.AIR)
			return;

		if (GolemMemoryStore.ledgerOf(golem).failed(key, item))
			GolemMemoryStore.markLedgerDirty(golem);

		if (CgpConfig.SIMILAR_DEBUG.get())
			ModLog.info("[cgp] {} gave up on {}, back of the sheet at {}", golem.getName().getString(),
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
