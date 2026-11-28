package dev.raya.cgp.gossip;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.CgpHandler;
import dev.raya.cgp.CgpMod;
import dev.raya.cgp.Containers;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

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
		long since;
		long lastAcceptedAt;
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

	/** Called whenever a chest agrees to take what the golem is carrying. */
	public static void targetAccepted(CopperGolem golem) {
		Carry carry = CARRIES.get(golem);
		if (carry != null)
			carry.lastAcceptedAt = System.currentTimeMillis();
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
		if (carry == null || carry.lastAcceptedAt != 0)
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
				CgpMod.LOGGER.info("[cgp] re-adopted {} carried by {} after restart/session gap",
					hand.getItem(), golem.getName().getString());
		}

		if (CARRIES.isEmpty())
			return;

		long timeoutMillis = CgpConfig.HOLD_TIMEOUT_TICKS.get() * 50L;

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

			if (now - carry.lastAcceptedAt < timeoutMillis)
				continue;

			giveUp(level, golem, carry, now);
		}
	}

	/**
	 * Disposes of a carry that no chest would take.
	 *
	 * <p>Destination order, when {@code fallback-to-any-container} is on: any remembered,
	 * still-loaded deposit chest with a free slot (nearest first) - that is the escape hatch that
	 * keeps an item with no category match from cycling pick-up/give-up forever - then the copper
	 * chest the stack came from.
	 *
	 * <p>Whatever still does not fit stays in the golem's hand and the carry window resets, so the
	 * attempt retries on the next pass. Nothing is ever dropped on the ground automatically: an
	 * item that despawns while no chest happens to be loaded is silent data loss, and the retry
	 * costs a memory scan every thirty seconds, which is nothing.
	 */
	private static void giveUp(ServerLevel level, CopperGolem golem, Carry carry, long now) {
		ItemStack held = golem.getMainHandItem().copy();
		if (held.isEmpty())
			return;

		Item item = held.getItem();
		CgpHandler.markUnplaceable(golem, item);

		ItemStack leftover = held;

		if (CgpConfig.FALLBACK_TO_ANY_CONTAINER.get())
			leftover = tryFallbackChests(level, golem, leftover);

		BlockPos origin = carry.origin;
		if (!leftover.isEmpty() && origin != null && level.isLoaded(origin)) {
			BlockState state = level.getBlockState(origin);
			Container container = Containers.fullView(level, origin, state);
			if (container != null && !Containers.isViewed(level, origin, container)) {
				leftover = insert(container, leftover);
				container.setChanged();
			}
		}

		if (leftover.isEmpty()) {
			golem.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
			CARRIES.remove(golem);
		} else {
			// Keep holding it and let the window restart - next pass re-runs the scan, and a chest
			// that has since been emptied or loaded gets another chance.
			golem.setItemSlot(EquipmentSlot.MAINHAND, leftover);
			carry.since = now;
		}

		if (CgpConfig.SIMILAR_DEBUG.get())
			CgpMod.LOGGER.info("[cgp] {} gave up on {} - {} (origin {})", golem.getName().getString(),
				item, leftover.isEmpty() ? "stored" : "still carrying", origin);
	}

	/**
	 * Every remembered deposit chest that still has a recorded free slot, nearest first, inserted
	 * into until the stack is gone. The recorded free slot can be stale - another golem may have
	 * filled it since - so each chest is attempted and failures fall through to the next.
	 */
	private static ItemStack tryFallbackChests(ServerLevel level, CopperGolem golem, ItemStack stack) {
		var memory = dev.raya.cgp.memory.GolemMemoryStore.memoryOf(golem).asMap();

		record Candidate(BlockPos pos, double distance) {
		}

		List<Candidate> candidates = new ArrayList<>();
		for (var entry : memory.values()) {
			if (!entry.isDepositTarget() || !entry.hasFreeSlot())
				continue;
			if (!entry.key().dimension().equals(level.dimension().identifier()))
				continue;

			BlockPos pos = new BlockPos(entry.key().x(), entry.key().y(), entry.key().z());
			if (!level.isLoaded(pos))
				continue;

			candidates.add(new Candidate(pos, pos.distSqr(golem.blockPosition())));
		}

		candidates.sort(Comparator.comparingDouble(Candidate::distance));

		ItemStack leftover = stack;
		for (Candidate candidate : candidates) {
			if (leftover.isEmpty())
				break;

			BlockState state = level.getBlockState(candidate.pos());
			Container container = Containers.fullView(level, candidate.pos(), state);
			if (container == null || Containers.isViewed(level, candidate.pos(), container))
				continue;

			leftover = insert(container, leftover);
			container.setChanged();
		}

		return leftover;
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
