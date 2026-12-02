package dev.raya.cgp.gossip;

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
 * ({@code TransportItemsBetweenContainersMixin}) lets exactly one chest through - the one the load
 * came from - so the ordinary transport behaviour walks there, plays the interaction and calls
 * {@code putDownItem}. Nothing about the deposit is special: the chest is filled through
 * {@code addItemsToContainer}, so a full chest refuses, and the fallback below takes over.
 *
 * <p>Two ways out. Reaching the chest and being refused ends the walk at once, because a chest that
 * is full will still be full a second later. Standing around for {@link #TIMEOUT_MILLIS} without
 * arriving (chest removed, path blocked, chunk unloaded) also ends it - with the item parked where
 * the golem stands, which is the old behaviour and better than holding it forever.
 */
public final class ReturnTrip {

	/** How long a golem may spend walking a load back before it just puts it down. */
	private static final long TIMEOUT_MILLIS = 20_000L;

	private static final Map<CopperGolem, Trip> TRIPS = new WeakHashMap<>();

	private ReturnTrip() {
	}

	private static final class Trip {
		final BlockPos target;
		final BlockPos origin;
		final Item item;
		final long since;

		Trip(BlockPos target, BlockPos origin, Item item, long since) {
			this.target = target;
			this.origin = origin;
			this.item = item;
			this.since = since;
		}
	}

	/** Starts the walk back, replacing any trip already in progress for this golem. */
	static void begin(CopperGolem golem, BlockPos target, BlockPos origin, Item item, long now) {
		TRIPS.put(golem, new Trip(target, origin, item, now));
		releaseCooldown(golem);

		if (CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} walking {} back to {}", golem.getName().getString(), item, target);
		}
	}

	public static boolean isReturning(CopperGolem golem) {
		return TRIPS.containsKey(golem);
	}

	public static boolean isTarget(CopperGolem golem, BlockPos pos) {
		Trip trip = TRIPS.get(golem);
		return trip != null && pos != null && trip.target.equals(pos);
	}

	public static BlockPos targetOf(CopperGolem golem) {
		Trip trip = TRIPS.get(golem);
		return trip == null ? null : trip.target;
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

	/** The load reached the chest. The mark stays: this was a give-up, not a delivery. */
	public static void landed(CopperGolem golem) {
		Trip trip = TRIPS.remove(golem);
		if (trip != null && CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} put {} back in {}", golem.getName().getString(), trip.item,
				trip.target);
		}
	}

	/** The chest refused it (full, or gone). No point standing there - park it and move on. */
	public static void refused(ServerLevel level, CopperGolem golem, long now) {
		Trip trip = TRIPS.remove(golem);
		if (trip == null)
			return;

		if (CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} could not put {} back in {}, parking it", golem.getName().getString(),
				trip.item, trip.target);
		}
		CarryWatch.park(level, golem, trip.origin, now);
	}

	/**
	 * Per-pass upkeep: keeps the transport behaviour unblocked while the walk is in progress, and
	 * falls back to parking when the chest is out of reach or the trip has taken too long. Dropping
	 * the trip when the hand no longer holds that item covers a death, a manual pickup and a
	 * restart - in all three the walk no longer means anything.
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

		if (now - trip.since <= TIMEOUT_MILLIS) {
			releaseCooldown(golem);
			return;
		}

		TRIPS.remove(golem);
		if (CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} could not reach {}, parking {}", golem.getName().getString(),
				trip.target, trip.item);
		}
		CarryWatch.park(level, golem, trip.origin, now);
	}

	/** The trip's chest disappeared mid-walk (the target search found nothing at all). */
	static void targetLost(ServerLevel level, CopperGolem golem, long now) {
		Trip trip = TRIPS.remove(golem);
		if (trip == null)
			return;

		if (CgpConfig.SIMILAR_DEBUG.get()) {
			ModLog.info("[cgp] {} lost {} on the way back, parking {}", golem.getName().getString(),
				trip.target, trip.item);
		}
		CarryWatch.park(level, golem, trip.origin, now);
	}

	public static void forget(CopperGolem golem) {
		TRIPS.remove(golem);
	}
}
