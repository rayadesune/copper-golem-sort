package dev.raya.cgp.gossip;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.CgpHandler;
import dev.raya.cgp.ModLog;
import dev.raya.cgp.CgpMod;
import dev.raya.cgp.Containers;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.memory.GolemMemoryStore;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * The one judge of "this carry is going nowhere".
 *
 * <p>It reads the golem's hand instead of trusting a callback, because the case it exists for is
 * precisely the one that produces no callback at all: once no chest accepts the item, vanilla stops
 * validating candidates and the golem stands there holding it for good. The mod's own
 * {@code isTargetValidToPick} filter makes that state <em>more</em> likely, not less - it skips
 * chests before the golem walks to them.
 *
 * <p>Three ways a carry ends in a give-up:
 *
 * <ul>
 *   <li>Vanilla entered its "no matching target found" cooldown while the item had never been
 *       accepted anywhere - {@link #onNoTargetFound}. That cooldown is honest evidence: every
 *       candidate chest in range was rejected, so waiting out the hold timeout would only stall the
 *       golem for another half a minute.</li>
 *   <li>The hold timeout elapsed without a single acceptance (the original path, kept for carries
 *       that never produce a cooldown - e.g. while the target search keeps returning candidates the
 *       golem cannot reach).</li>
 *   <li>A server restart wiped {@link #CARRIES} while golems were mid-carry. Tick re-adopts any
 *       holder it finds, which is what keeps the restart gap from turning into a permanent hold -
 *       the pre-2.x behaviour where the golem stood frozen forever.</li>
 * </ul>
 *
 * <p>Two deadlines, both measured from the moment the hand picked the item up (or was re-adopted).
 * The soft one fires only while no chest has accepted it - the ordinary successful trip also takes
 * a while. A carry that did get accepted is left to vanilla, which knows when it will arrive.
 */
public final class CarryWatch {

	private static final Map<CopperGolem, Carry> CARRIES = new WeakHashMap<>();

	private CarryWatch() {
	}

	private static final class Carry {
		Item item;
		/** When the hand picked the stack up. Only ever reset by a give-up that could not store the
		 * item - never by a chest merely saying yes. */
		long since;
		/** Has any chest accepted this carry yet? Chooses between the soft and the hard deadline. */
		boolean hasValidTarget;
		BlockPos origin;

		Carry(Item item, long since, BlockPos origin) {
			this.item = item;
			this.since = since;
			this.origin = origin;
		}
	}

	/** Called after a successful pickup, with the copper chest the stack came from. */
	public static void onPickup(CopperGolem golem, BlockPos origin) {
		if (!CgpConfig.ENABLED.get())
			return;

		ItemStack hand = golem.getMainHandItem();
		if (hand.isEmpty()) {
			CARRIES.remove(golem);
			return;
		}

		CARRIES.put(golem, new Carry(hand.getItem(), System.currentTimeMillis(), origin));
	}

	/**
	 * Called whenever a chest agrees to take what the golem is carrying. It does <b>not</b> extend
	 * the deadline - it only switches the carry from the soft deadline to the hard one, exactly as
	 * the original does. Letting it reset the clock instead means a chest the golem can see but
	 * never actually walk to keeps saying yes forever, and the carry is never disposed of.
	 */
	public static void targetAccepted(CopperGolem golem) {
		Carry carry = CARRIES.get(golem);
		if (carry != null)
			carry.hasValidTarget = true;
	}

	/**
	 * Called when the golem actually arrived and the deposit was refused. The acceptance it got
	 * before walking was by definition stale (another golem filled the chest, or the category it
	 * was remembered for is gone), so the carry drops back to the soft deadline instead of being
	 * held for the hard one - two minutes of standing still per cycle is the bulk of a "stuck"
	 * carry on a saturated base.
	 */
	public static void targetRejected(CopperGolem golem) {
		Carry carry = CARRIES.get(golem);
		if (carry != null)
			carry.hasValidTarget = false;
	}

	/**
	 * Called when vanilla found no candidate chest at all and entered its no-target cooldown. Only
	 * acts on carries that have never been accepted: for those, the cooldown already proves no
	 * destination exists in range, so the hold timeout would add nothing but waiting.
	 */
	public static void onNoTargetFound(ServerLevel level, CopperGolem golem) {
		if (!CgpConfig.ENABLED.get() || !golem.isAlive())
			return;

		Carry carry = CARRIES.get(golem);
		if (carry == null || carry.hasValidTarget)
			return;

		ItemStack hand = golem.getMainHandItem();
		if (hand.isEmpty() || hand.getItem() != carry.item)
			return;

		giveUp(level, golem, carry, System.currentTimeMillis());
	}

	/** Called once per gossip interval, with the golems found in this level. */
	public static void tick(ServerLevel level, List<CopperGolem> golems) {
		if (!CgpConfig.ENABLED.get())
			return;

		long now = System.currentTimeMillis();

		// Re-adopt carries that predate this server session: CARRIES is RAM-only, but a golem's
		// hand survives a restart. Without this, a golem holding an undeliverable item at restart
		// time is never re-registered, never gives up, and stands there holding it forever.
		for (CopperGolem golem : golems) {
			if (!golem.isAlive() || golem.getMainHandItem().isEmpty() || CARRIES.containsKey(golem))
				continue;

			ItemStack hand = golem.getMainHandItem();
			CARRIES.put(golem, new Carry(hand.getItem(), now, null));

			if (CgpConfig.SIMILAR_DEBUG.get())
				ModLog.info("[cgp] re-adopted {} carried by {} after restart/session gap",
					hand.getItem(), golem.getName().getString());
		}

		if (CARRIES.isEmpty())
			return;

		// Two deadlines, both measured from the moment the hand picked the item up: the soft one
		// while no chest has accepted it, four times that once one has. The hard one is what a
		// golem needs when a chest keeps accepting and it still never arrives (blocked path, chest
		// removed mid-trip, a container it can see but cannot walk to) - without it such a carry is
		// held for good, and the copper chest it came from never drains.
		long softMillis = Math.max(2000L, CgpConfig.HOLD_TIMEOUT_TICKS.get() * 50L);
		long hardMillis = softMillis * 4L;

		for (Map.Entry<CopperGolem, Carry> entry : Map.copyOf(CARRIES).entrySet()) {
			CopperGolem golem = entry.getKey();
			Carry carry = entry.getValue();

			if (!golem.isAlive() || !golem.level().dimension().equals(level.dimension())) {
				continue;
			}

			ItemStack hand = golem.getMainHandItem();
			if (hand.isEmpty()) {
				CARRIES.remove(golem);
				continue;
			}

			// A different item means the previous carry ended one way or another - including the
			// case where vanilla dropped it and something new was picked up.
			if (hand.getItem() != carry.item) {
				CARRIES.remove(golem);
				continue;
			}

			long age = now - carry.since;
			if (age < (carry.hasValidTarget ? hardMillis : softMillis))
				continue;

			giveUp(level, golem, carry, now);
		}
	}

	/**
	 * Disposes of a carry that no chest would take.
	 *
	 * <p>Order is Paper's, and it is the whole point: the copper chest the stack was picked from
	 * first, then the golem's other copper chests by distance, then - only with
	 * {@code fallback-to-any-container} - nearby chests and barrels. Handing the item back where it
	 * came from is what keeps the unplaceable stuff visibly parked in the input chest (where the
	 * pickup path then demotes it to the back slots) instead of being scattered into the sorted
	 * storage chests, which would also teach the memory that those chests accept it.
	 *
	 * <p>{@code giveUpFallbackToAnyContainer} widens which blocks qualify, not the order - exactly
	 * as in the original.
	 *
	 * <p>Whatever still does not fit stays in the golem's hand and the carry window resets, so the
	 * attempt retries on the next pass. Nothing is ever dropped on the ground automatically: an
	 * item that despawns while no chest happens to be loaded is silent data loss, and the retry
	 * costs one chunk scan every thirty seconds, which is nothing.
	 */
	private static void giveUp(ServerLevel level, CopperGolem golem, Carry carry, long now) {
		ItemStack held = golem.getMainHandItem().copy();
		if (held.isEmpty())
			return;

		Item item = held.getItem();
		CgpHandler.markUnplaceable(golem, item);

		ItemStack leftover = held;

		for (StowCandidate candidate : stowCandidates(level, golem, carry.origin)) {
			if (leftover.isEmpty())
				break;
			leftover = insert(candidate.container(), leftover);
			candidate.container().setChanged();
		}

		if (leftover.isEmpty()) {
			golem.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
			CARRIES.remove(golem);
			demoteOnGiveUp(level, golem, carry.origin, now);
		} else {
			// Keep holding it and let the window restart - next pass re-runs the scan, and a chest
			// that has since been emptied or loaded gets another chance.
			golem.setItemSlot(EquipmentSlot.MAINHAND, leftover);
			carry.since = now;
			carry.hasValidTarget = false;
		}

		if (CgpConfig.SIMILAR_DEBUG.get())
			ModLog.info("[cgp] {} gave up on {} - {} (origin {})", golem.getName().getString(),
				item, leftover.isEmpty() ? "stored" : "still carrying", carry.origin);
	}

	/**
	 * Runs one demote pass on the chest the carry came from, in the same tick the give-up put the
	 * stack back into it.
	 *
	 * <p>Without this the freshly rejected stack stays at the front of the copper chest until the
	 * golem happens to come back empty-handed, and by then the unplaceable mark has usually
	 * expired - so the very same stack is picked up again, rejected again, and the loop never
	 * breaks. Marking and demoting while the mark is still fresh is what makes a give-up stick.
	 */
	private static void demoteOnGiveUp(ServerLevel level, CopperGolem golem, BlockPos origin, long now) {
		if (origin == null)
			return;

		BlockState state = level.getBlockState(origin);
		if (!state.is(BlockTags.COPPER_CHESTS))
			return;

		Container container = Containers.fullView(level, origin, state);
		if (container == null)
			return;

		ChestKey key = ChestKey.of(level, origin);
		if (CgpHandler.demoteBlockedItems(golem, container, GolemMemoryStore.memoryOf(golem), key,
			GolemMemoryStore.unplaceableOf(golem), now))
			GolemMemoryStore.markDirty(golem);
	}

	private record StowCandidate(BlockPos pos, Container container, int rank) {
	}

	/**
	 * Containers to try when a golem gives up, best first: rank 0 is the copper chest the carry came
	 * from, rank 1 the golem's other copper chests, rank 2 everything else that qualifies - each
	 * group ordered by distance.
	 *
	 * <p>Copper chests always qualify; chests, trapped chests and barrels only with
	 * {@code fallback-to-any-container}. Furnaces, hoppers, dispensers, brewing stands and shulker
	 * boxes are deliberately excluded - they are machines or carried storage, and quietly inserting
	 * a stack into one would break whatever the player built.
	 *
	 * <p>Scans the 3x3 chunks around the golem and skips any chunk that is not already loaded:
	 * pulling chunks off disk inside an AI tick would cost far more than the cleanup is worth.
	 */
	private static List<StowCandidate> stowCandidates(ServerLevel level, CopperGolem golem, BlockPos origin) {
		BlockPos center = golem.blockPosition();
		int centerX = center.getX() >> 4;
		int centerZ = center.getZ() >> 4;
		boolean anyContainer = CgpConfig.FALLBACK_TO_ANY_CONTAINER.get();

		List<StowCandidate> found = new ArrayList<>();
		Set<BlockPos> seen = new HashSet<>();

		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(centerX + dx, centerZ + dz);
				if (chunk == null)
					continue;

				for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
					BlockPos pos = blockEntity.getBlockPos();
					if (!seen.add(pos))
						continue;

					BlockState state = level.getBlockState(pos);
					int rank;
					if (state.is(BlockTags.COPPER_CHESTS))
						rank = 1;
					else if (anyContainer
						&& (state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL)))
						rank = 2;
					else
						continue;

					Container container = Containers.fullView(level, pos, state);
					if (container == null || Containers.isViewed(level, pos, container))
						continue;

					found.add(new StowCandidate(pos.immutable(), container, pos.equals(origin) ? 0 : rank));
				}
			}
		}

		found.sort(Comparator.comparingInt(StowCandidate::rank)
			.thenComparingDouble(candidate -> candidate.pos().distSqr(center)));
		return found;
	}

	/** Fills matching stacks first, then empty slots. Returns what did not fit. */
	private static ItemStack insert(Container container, ItemStack stack) {
		ItemStack remaining = stack.copy();
		int size = container.getContainerSize();

		for (int slot = 0; slot < size && !remaining.isEmpty(); slot++) {
			ItemStack existing = container.getItem(slot);
			if (existing.isEmpty() || !ItemStack.isSameItemSameComponents(existing, remaining))
				continue;

			int space = existing.getMaxStackSize() - existing.getCount();
			if (space <= 0)
				continue;

			int moved = Math.min(space, remaining.getCount());
			existing.setCount(existing.getCount() + moved);
			remaining.setCount(remaining.getCount() - moved);
		}

		for (int slot = 0; slot < size && !remaining.isEmpty(); slot++) {
			if (!container.getItem(slot).isEmpty())
				continue;
			container.setItem(slot, remaining.copy());
			remaining = ItemStack.EMPTY;
		}

		return remaining;
	}

	public static void forget(CopperGolem golem) {
		CARRIES.remove(golem);
	}
}
