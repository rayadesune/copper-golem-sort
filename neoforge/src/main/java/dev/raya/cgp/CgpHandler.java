package dev.raya.cgp;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

import dev.raya.cgp.gossip.CarryWatch;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.MemoryEntry;
import dev.raya.cgp.memory.UnplaceableRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * The decisions the mixins ask for. Kept out of the mixin classes so the logic can be read (and
 * tested) without mixin plumbing in the way.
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

	/** True when memory says this chest will definitely refuse the golem's current item. */
	public static boolean isKnownMismatch(CopperGolem golem, ChestMemory memory, ChestKey key) {
		Optional<MemoryEntry> entry = memory.get(key);
		if (entry.isEmpty())
			return false;

		MemoryEntry remembered = entry.get();
		if (!remembered.isDepositTarget())
			return true;

		ItemStack hand = golem.getMainHandItem();
		if (hand.isEmpty())
			return false;

		Item item = hand.getItem();
		if (remembered.contains(item))
			return false;

		SimilarItems similar = CgpMod.similarItems();
		if (similar.enabled() && similar.sharesGroupWithAny(item, remembered.allItems()))
			return false;

		return true;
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
		UnplaceableRegistry unplaceable = GolemMemoryStore.unplaceableOf(golem);

		// The deposit hook is only handed a Container, and a double chest's container is a
		// CompoundContainer with no position - so the position observed here is kept for it. The
		// container instance itself is the exact one the deposit will receive, which makes it the
		// reliable answer (the per-golem hint is the fallback).
		CgpTargets.remember(golem, blockPos(key));
		CgpTargets.rememberContainer(container, blockPos(key));

		// Nothing is reordered here, and nothing is reordered anywhere else: the pickup picks the
		// slot it wants (slotToPickUp), so the chest keeps the order its owner left it in.

		recordObservation(golem, memory, key, container, copperChest, now);
		GolemMemoryStore.markDirty(golem);

		if (!copperChest && container.isEmpty()) {
			// A previously-unviable item could now fit here - give every give-up mark a fresh chance
			// instead of waiting out its TTL.
			clearUnplaceableIfEmpty(golem, container);
		}

		ItemStack hand = golem.getMainHandItem();
		if (hand.isEmpty()) {
			// A copper chest whose every stack is known to have nowhere to go can only end a trip
			// one way: pick one up, find nothing that takes it, time out, put it straight back.
			// Let the golem serve the chests that can still move something first; the back-off on
			// the give-up mark re-opens this one later, so a freshly placed destination is noticed.
			if (copperChest && CgpConfig.SKIP_STUCK_CHESTS.get()
				&& onlyHoldsStuck(golem, container))
				return false;
			return true; // looking for something to pick up, leave vanilla alone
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
			// This chest takes the item after all - whatever the golem gave up on earlier is
			// resolved now, so the mark must go or the next trip skips this chest again.
			if (unplaceable.clear(hand.getItem()))
				GolemMemoryStore.markUnplaceableDirty(golem);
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
	 * The ordering verdict for one stack: it is stuck when no remembered deposit target would take
	 * it - either the item already failed a deposit and its back-off has not run out, or the golem
	 * has seen enough chests to conclude that none of them accepts it.
	 *
	 * <p>Only ever used to decide slot order. Being wrong here costs nothing (a misjudged stack is
	 * simply taken after the others); being wrong about skipping is not, which is why the refusal
	 * path asks the stricter {@link #onlyHoldsStuck} instead.
	 */
	public static boolean isStuckNow(CopperGolem golem, ChestKey self, Item item, long now) {
		if (!CgpConfig.ENABLED.get() || item == null || item == Items.AIR)
			return false;

		return isBlockedElsewhere(GolemMemoryStore.memoryOf(golem), self,
			GolemMemoryStore.unplaceableOf(golem), item, now);
	}

	/**
	 * Which slot a pickup should take from, or -1 when the chest holds nothing worth carrying.
	 *
	 * <p>Vanilla takes the first non-empty slot, which is why this fork used to rewrite the chest
	 * so a stuck stack would not sit in front. Choosing the slot makes that rewrite unnecessary:
	 * the chest keeps the order its owner left it in, nothing is written, and a player with the
	 * chest open sees no flicker.
	 *
	 * <p>Priority, decided once per pickup: the first stack that has a destination, then - only
	 * when none has one - the first stack that has not failed yet (it needs one honest attempt
	 * before it can be judged), and nothing at all when every stack is already marked. A marked
	 * stack therefore only comes up once the mark has expired, which is the retry schedule.
	 */
	public static int slotToPickUp(CopperGolem golem, Container container, ChestKey self, long now) {
		int untried = -1;
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty())
				continue;
			if (!isStuckNow(golem, self, stack.getItem(), now))
				return slot;
			if (untried < 0 && !isUnplaceableNow(golem, stack.getItem()))
				untried = slot;
		}
		return untried;
	}

	/**
	 * True when {@code container} holds at least one stack and every one of them has actually
	 * failed a deposit recently. Walking to such a copper chest buys nothing: whatever gets picked
	 * up is carried around until the hold timeout and then put straight back, which is the loop
	 * this check exists to avoid.
	 *
	 * <p>Deliberately stricter than {@link #isStuckNow}: skipping a chest is a decision that can
	 * stall sorting permanently, so it only ever acts on evidence (a deposit that really failed),
	 * never on a guess. The memory-based verdict would misfire here - an empty destination chest
	 * does not count as "would take it" (that rule exists to stop everything from looking
	 * deliverable at once), so emptying a category chest would make its whole category look stuck
	 * and the golem would stop fetching it.
	 */
	public static boolean onlyHoldsStuck(CopperGolem golem, Container container) {
		boolean sawAny = false;
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty())
				continue;
			sawAny = true;
			if (!isUnplaceableNow(golem, stack.getItem()))
				return false;
		}
		return sawAny;
	}

	/**
	 * "Do we know of any chest that would take this?" - the inverse of what the deposit rule
	 * accepts, asked against remembered contents so it can be answered before the golem walks
	 * anywhere.
	 *
	 * <p>Exact matches count even in a full chest (an existing stack can still grow), which mirrors
	 * vanilla's own leaving-items rule.
	 *
	 * <p>An empty chest is deliberately not counted, even though it would accept anything. Every
	 * remembered type would claim it at the same time, so each claim would make all the others look
	 * like they already have a home and nothing would ever be demoted - one empty chest the golems
	 * could not reach stalled sorting outright. Emptiness still makes a chest worth visiting; that
	 * is a reason to walk somewhere, not evidence about where a particular item belongs.
	 */
	private static boolean isDeliverable(ChestMemory memory, ChestKey self, Item item) {
		SimilarItems similarity = CgpMod.similarItems();

		for (MemoryEntry entry : memory.asMap().values()) {
			if (entry.key().equals(self) || !entry.isDepositTarget()) {
				// A copper chest is the golem's own storage; it never receives a deposit, and
				// letting one vouch for the other would make every item they share look deliverable
				// forever.
				continue;
			}
			if (entry.contains(item))
				return true;
			if (!entry.hasFreeSlot())
				continue;
			if (entry.isEmpty())
				continue;
			if (similarity.enabled() && similarity.sharesGroupWithAny(item, entry.allItems()))
				return true;
		}
		return false;
	}

	/**
	 * True when this item type should not be carried: it failed recently, or nothing in the known
	 * chests accepts it.
	 *
	 * <p>The second half only fires once the golem has actually looked at some other chest - with
	 * an empty or single-entry memory "no destination known" is ignorance, not evidence, and
	 * reordering on ignorance would shuffle a player's chest for nothing.
	 */
	private static boolean isBlockedElsewhere(ChestMemory memory, ChestKey self,
		UnplaceableRegistry unplaceable, Item item, long now) {
		if (isDeliverable(memory, self, item))
			return false;
		return isUnplaceable(unplaceable, item, now) || knowsAnyDepositTarget(memory, self);
	}

	/** Has the golem actually looked at a container that could receive items? Only then does "no
	 * destination known" mean anything. */
	private static boolean knowsAnyDepositTarget(ChestMemory memory, ChestKey self) {
		for (MemoryEntry entry : memory.asMap().values()) {
			if (!entry.key().equals(self) && entry.isDepositTarget())
				return true;
		}
		return false;
	}

	private static boolean isUnplaceable(UnplaceableRegistry unplaceable, Item item, long now) {
		// Judged against the per-mark back-off window, not the raw configured TTL: a type that has
		// failed four trips in a row should not be re-probed at the same 20-second cadence, but the
		// first failure still has to expire fast enough to notice a chest placed next to the golem.
		return unplaceable.get(item)
			.filter(mark -> !mark.isStaleForRetry(CgpConfig.UNPLACEABLE_TTL_SECONDS.get(), now))
			.isPresent();
	}

	/**
	 * Records that an item has nowhere to go. Called when a deposit attempt actually fails, which is
	 * the only honest evidence - guessing from memory alone can deadlock, because once nothing is
	 * picked up no destination is ever validated again.
	 */
	public static void markUnplaceable(CopperGolem golem, Item item) {
		if (!CgpConfig.ENABLED.get() || item == null || item == Items.AIR)
			return;

		GolemMemoryStore.unplaceableOf(golem)
			.markUnplaceable(item, System.currentTimeMillis(), CgpConfig.MEMORY_MAX_ENTRIES.get());
		GolemMemoryStore.markUnplaceableDirty(golem);

		if (CgpConfig.SIMILAR_DEBUG.get())
			ModLog.info("[cgp] {} gave up on {}", golem.getName().getString(), item);
	}

	/**
	 * A chest that turned out to be empty could hold a previously-unviable item now, so every
	 * give-up mark gets a fresh chance instead of waiting out its TTL.
	 */
	public static void clearUnplaceableIfEmpty(CopperGolem golem, Container container) {
		if (!CgpConfig.ENABLED.get() || !container.isEmpty())
			return;

		UnplaceableRegistry unplaceable = GolemMemoryStore.unplaceableOf(golem);
		if (unplaceable.clearAll())
			GolemMemoryStore.markUnplaceableDirty(golem);
	}

	/** A deposit actually landed, so the mark for that item is stale by definition. */
	public static void clearUnplaceable(CopperGolem golem, Item item) {
		if (!CgpConfig.ENABLED.get() || item == null || item == Items.AIR)
			return;

		if (GolemMemoryStore.unplaceableOf(golem).clear(item))
			GolemMemoryStore.markUnplaceableDirty(golem);
	}

	/**
	 * True when this item recently had nowhere to go and there is no reason to believe that
	 * changed. Used to keep a golem from picking the same stuck stack back up out of its copper
	 * chest on every pass - the mark expires on its own, so a newly placed chest is still noticed.
	 */
	public static boolean isUnplaceableNow(CopperGolem golem, Item item) {
		return isUnplaceable(GolemMemoryStore.unplaceableOf(golem), item, System.currentTimeMillis());
	}

	private static BlockPos blockPos(ChestKey key) {
		return new BlockPos(key.x(), key.y(), key.z());
	}
}
