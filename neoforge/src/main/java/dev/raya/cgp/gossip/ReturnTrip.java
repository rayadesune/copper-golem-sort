package dev.raya.cgp.gossip;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.ModLog;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * The walk back: what a golem does with a load no chest would take.
 *
 * <p>Parking the stack into the copper chest from inside the give-up handler worked - the chest got
 * the item back and the loop broke - but it read as a teleport: the golem stood in the middle of
 * the base holding a stack, and the stack was suddenly in a chest two rooms away. A golem that
 * carries something there and back is the same trip vanilla performs for a real deposit, only with
 * the chest it came from as the destination, so that is what happens here.
 *
 * <p>The mechanism is vanilla's own: while a trip is pending, the target filter
 * ({@code TransportItemsBetweenContainersMixin}) lets exactly one chest through - the current leg's
 * - so the ordinary transport behaviour walks there, plays the interaction and calls
 * {@code putDownItem}. Nothing about the deposit is special: the chest is filled through
 * {@code addItemsToContainer}, so a full chest refuses.
 *
 * <p>The trip is a list of copper chests, not one: the origin first, then the others. A chest that
 * is full, gone or unreachable simply hands over to the next leg, because parking the load where the
 * golem happens to stand is a last resort, not the answer to one full chest. {@link #advance} is
 * that hand-over; the trip ends when no leg is left, and the load is parked there.
 *
 * <p>Per leg there is one deadline ({@link #LEG_TIMEOUT_MILLIS}): standing around that long without
 * arriving (chest removed, path blocked, chunk unloaded) means this leg is not going to happen.
 */
public final class ReturnTrip {

	/** How long a golem may spend walking one leg of the trip before it gives up on that chest. */
	private static final long LEG_TIMEOUT_MILLIS = 20_000L;

	private static final Map<CopperGolem, Trip> TRIPS = new WeakHashMap<>();

	private ReturnTrip() {
	}

	private static final class Trip {
		final List<BlockPos> targets;
		final BlockPos origin;
		final Item item;
		int leg;
		long since;

		Trip(List<BlockPos> targets, BlockPos origin, Item item, long since) {
			this.targets = List.copyOf(targets);
			this.origin = origin;
			this.item = item;
			this.since = since;
		}

		BlockPos current() {
			return targets.get(leg);
		}
	}

	/**
	 * Starts the walk back over {@code targets}, replacing any trip already in progress for this
	 * golem. The list is walked in order; an empty list is the caller's business (it parks instead).
	 */
	static void begin(CopperGolem golem, List<BlockPos> targets, BlockPos origin, Item item, long now) {
		if (targets.isEmpty())
			return;

		Trip trip = new Trip(targets, origin, item, now);
		TRIPS.put(golem, trip);
		releaseCooldown(golem);

		if (CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} walking {} back to {} ({} chest(s) to try)",
				golem.getName().getString(), item, trip.current(), targets.size());
		}
	}

	public static boolean isReturning(CopperGolem golem) {
		return TRIPS.containsKey(golem);
	}

	public static boolean isTarget(CopperGolem golem, BlockPos pos) {
		Trip trip = TRIPS.get(golem);
		return trip != null && pos != null && trip.current().equals(pos);
	}

	public static BlockPos targetOf(CopperGolem golem) {
		Trip trip = TRIPS.get(golem);
		return trip == null ? null : trip.current();
	}

	/**
	 * Vanilla sets a seven-second cooldown whenever a target search comes up empty, and a behaviour
	 * on cooldown does not walk anywhere - including back home. Cleared while the trip is pending;
	 * {@code enterCooldownAfterNoMatchingTargetFound} is exactly where a give-up usually starts, so
	 * this runs both there and on every later tick.
	 */
	public static void releaseCooldown(CopperGolem golem) {
		golem.getBrain().eraseMemory(MemoryModuleType.TRANSPORT_ITEMS_COOLDOWN_TICKS);
	}

	/** The load reached the chest. The list keeps its rotation: this was a give-up, not a delivery. */
	public static void landed(CopperGolem golem) {
		Trip trip = TRIPS.remove(golem);
		if (trip != null && CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} put {} back in {}", golem.getName().getString(), trip.item,
				trip.current());
		}
	}

	/** The chest refused it (full, or gone). No point standing there - try the next copper chest. */
	public static void refused(ServerLevel level, CopperGolem golem, long now) {
		advance(level, golem, now, "refused it");
	}

	/**
	 * Per-pass upkeep: keeps the transport behaviour unblocked while the walk is in progress, and
	 * moves on when the leg has taken too long. Dropping the trip when the hand no longer holds that
	 * item covers a death, a manual pickup and a restart - in all three the walk means nothing.
	 */
	static void tick(ServerLevel level, CopperGolem golem, long now) {
		Trip trip = TRIPS.get(golem);
		if (trip == null)
			return;

		ItemStack hand = golem.getMainHandItem();
		if (!golem.isAlive() || hand.isEmpty() || hand.getItem() != trip.item) {
			TRIPS.remove(golem);
			return;
		}

		if (now - trip.since <= LEG_TIMEOUT_MILLIS) {
			releaseCooldown(golem);
			return;
		}

		advance(level, golem, now, "could not reach");
	}

	/** This leg's chest cannot be offered any more (removed, unreachable, out of scan range). */
	static void targetLost(ServerLevel level, CopperGolem golem, long now) {
		advance(level, golem, now, "could not reach");
	}

	/**
	 * Hands the load to the next chest on the list, or parks it when the list is exhausted.
	 *
	 * <p>The next leg starts with a fresh deadline: what failed was this chest, not the trip. The
	 * cooldown is cleared again because vanilla has just put the behaviour on one after an empty
	 * search, and a behaviour on cooldown does not take a step.
	 */
	private static void advance(ServerLevel level, CopperGolem golem, long now, String why) {
		Trip trip = TRIPS.get(golem);
		if (trip == null)
			return;

		BlockPos failed = trip.current();

		if (trip.leg + 1 < trip.targets.size()) {
			trip.leg++;
			trip.since = now;
			releaseCooldown(golem);

			if (CgpConfig.SIMILAR_DEBUG.get()) {
				ModLog.info("[cgp] {} {} {} - walking on to {}",
					golem.getName().getString(), why, failed, trip.current());
			}
			return;
		}

		TRIPS.remove(golem);
		if (CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} {} {} and no copper chest is left, parking {}",
				golem.getName().getString(), why, failed, trip.item);
		}
		CarryWatch.park(level, golem, trip.origin, now);
	}

	public static void forget(CopperGolem golem) {
		TRIPS.remove(golem);
	}
}
