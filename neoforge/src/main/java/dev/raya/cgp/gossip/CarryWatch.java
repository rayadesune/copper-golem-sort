package dev.raya.cgp.gossip;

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
 * <p>Two deadlines, both measured from the moment the hand picked the item up. The soft one fires
 * only while no chest has accepted it - the ordinary successful trip also takes a while. A carry
 * that did get accepted is left to vanilla, which knows when it will arrive.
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

	/** Called once per gossip interval. */
	public static void tick(ServerLevel level) {
		if (!CgpConfig.ENABLED.get() || CARRIES.isEmpty())
			return;

		long now = System.currentTimeMillis();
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
	 * Puts the stack back into the chest it came from - only whatever still will not fit ends up on
	 * the ground, which is what keeps one chest from accumulating everything the other one could
	 * not get rid of.
	 */
	private static void giveUp(ServerLevel level, CopperGolem golem, Carry carry, long now) {
		ItemStack held = golem.getMainHandItem().copy();
		if (held.isEmpty())
			return;

		Item item = held.getItem();
		CgpHandler.markUnplaceable(golem, item);

		ItemStack leftover = held;
		BlockPos origin = carry.origin;
		if (origin != null && level.isLoaded(origin)) {
			BlockState state = level.getBlockState(origin);
			Container container = Containers.fullView(level, origin, state);
			if (container != null && !Containers.isViewed(level, origin, container)) {
				leftover = insert(container, held);
				container.setChanged();
			}
		}

		golem.setItemSlot(EquipmentSlot.MAINHAND, leftover);

		if (!leftover.isEmpty()) {
			// Nothing could hold it: drop it rather than have the golem carry it forever.
			golem.spawnAtLocation(level, leftover);
			golem.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
		}

		CARRIES.remove(golem);

		if (CgpConfig.SIMILAR_DEBUG.get()) {
			CgpMod.LOGGER.info("[cgp] {} gave up on {} - returned to {}",
				golem.getName().getString(), item, origin);
		}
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
