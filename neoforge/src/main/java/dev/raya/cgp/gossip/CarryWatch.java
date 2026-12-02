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
import dev.raya.cgp.CgpMod;
import dev.raya.cgp.Containers;
import dev.raya.cgp.ModLog;
import dev.raya.cgp.memory.ChestKey;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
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
 *
 * <p>A give-up does two things. It moves that item type to the back of the pickup list of the chest
 * it came from ({@link CgpHandler#noteFailure}), which is the retry schedule; and it hands the trip
 * to {@link ReturnTrip}, which walks the load back to a copper chest - the one it came from first,
 * then the others - and deposits it through vanilla's own delivery. When no copper chest can take
 * it at all, the stack is dropped on the ground and the server chat says so, because an item that
 * quietly vanishes into a chest across the base (or despawns out of sight) is worse than one lying
 * there in plain view.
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
	 * The load landed in a real destination chest. The carry is over, and the list of the chest it
	 * came from forgets the failures of that type - this is the one piece of evidence that the item
	 * does have a home.
	 */
	public static void onDelivered(CopperGolem golem) {
		Carry carry = CARRIES.remove(golem);
		ReturnTrip.forget(golem);
		if (carry == null || carry.origin == null)
			return;

		CgpHandler.noteDelivered(golem, ChestKey.of(golem.level(), carry.origin), carry.item);
	}

	/**
	 * Called when vanilla found no candidate chest at all and entered its no-target cooldown. Only
	 * acts on carries that have never been accepted: for those, the cooldown already proves no
	 * destination exists in range, so the hold timeout would add nothing but waiting.
	 */
	public static void onNoTargetFound(ServerLevel level, CopperGolem golem) {
		if (!CgpConfig.ENABLED.get() || !golem.isAlive())
			return;

		// Already walking the load back: an empty search is the expected state on the way (the
		// filter offers that one chest and nothing else), so it must not start the trip over. It
		// does mean this leg is unreachable - the next copper chest gets its turn.
		if (ReturnTrip.isReturning(golem)) {
			ReturnTrip.targetLost(level, golem, System.currentTimeMillis());
			return;
		}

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
				ReturnTrip.forget(golem);
				continue;
			}

			// A different item means the previous carry ended one way or another - including the
			// case where vanilla dropped it and something new was picked up.
			if (hand.getItem() != carry.item) {
				CARRIES.remove(golem);
				ReturnTrip.forget(golem);
				continue;
			}

			// The walk back owns this carry until it arrives or runs out of chests; the deadlines
			// below would otherwise start a second give-up for the same trip.
			if (ReturnTrip.isReturning(golem)) {
				ReturnTrip.tick(level, golem, now);
				continue;
			}

			long age = now - carry.since;
			if (age < (carry.hasValidTarget ? hardMillis : softMillis))
				continue;

			giveUp(level, golem, carry, now);
		}
	}

	/**
	 * Ends a carry that no chest would take.
	 *
	 * <p>First the item goes to the back of this golem's sheet for that chest
	 * ({@link CgpHandler#noteFailure}): it had its turn, so whatever is next on the sheet gets the
	 * next one. There is no separate back-off - the rotation <em>is</em> the schedule, and an entry
	 * that keeps failing simply comes round again once everything ahead of it has been served.
	 *
	 * <p>Then the golem carries the stack back itself. {@link ReturnTrip} walks it to the origin
	 * chest first and to the other copper chests after that, so a full or unreachable origin does
	 * not turn into a teleport into some other container.
	 *
	 * <p>When no copper chest can take it - none within reach, all full, or all of them refused
	 * along the way - the stack is dropped where the golem stands ({@link #dropStack}) and the chat
	 * is told which item went where. Dropping is deliberately the last resort and never silent: an
	 * item that disappears into a chest nobody was walking to, or despawns five minutes later out of
	 * sight, leaves the player with nothing to go on.
	 */
	private static void giveUp(ServerLevel level, CopperGolem golem, Carry carry, long now) {
		ItemStack held = golem.getMainHandItem().copy();
		if (held.isEmpty())
			return;

		Item item = held.getItem();

		if (carry.origin != null)
			CgpHandler.noteFailure(golem, ChestKey.of(level, carry.origin), item, now);

		List<BlockPos> back = copperChestsToWalkBackTo(level, golem, carry.origin, held);
		if (!back.isEmpty()) {
			ReturnTrip.begin(golem, back, carry.origin, item, now);
			return;
		}

		dropStack(level, golem);
	}

	/**
	 * Copper chests a give-up should try, in order: the origin first, then the others by distance.
	 *
	 * <p>Bounded and pre-filtered on purpose. The transport behaviour only scans 32 blocks
	 * horizontally and 8 vertically, so a chest outside that window can never be offered back as a
	 * target and the walk would be a no-op with a timeout on it. A chest that has no room for this
	 * stack is dropped for the same reason - walking there could only end in a refusal. An empty
	 * result drops the load on the ground instead.
	 */
	private static List<BlockPos> copperChestsToWalkBackTo(ServerLevel level, CopperGolem golem,
		BlockPos origin, ItemStack held) {
		BlockPos from = golem.blockPosition();
		List<BlockPos> targets = new ArrayList<>();

		for (StowCandidate candidate : stowCandidates(level, golem, origin)) {
			BlockPos pos = candidate.pos();
			if (Math.abs(pos.getY() - from.getY()) > 6)
				continue;
			if (pos.distSqr(from) > 24 * 24)
				continue;
			if (!canFit(candidate.container(), held))
				continue;

			targets.add(pos);
		}
		return targets;
	}

	/** True when the stack could actually go in: a free slot, or a partial stack of the same item. */
	private static boolean canFit(Container container, ItemStack stack) {
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack existing = container.getItem(slot);
			if (existing.isEmpty())
				return true;
			if (ItemStack.isSameItemSameComponents(existing, stack)
				&& existing.getCount() < existing.getMaxStackSize())
				return true;
		}
		return false;
	}

	/**
	 * Drops the load where the golem stands, and says so in chat.
	 *
	 * <p>This is the end of the line: the walk back found no copper chest that could take the stack
	 * - none in reach, all of them full, or every leg refused on arrival. Leaving it in the golem's
	 * hand instead would freeze that golem for good, because vanilla stops looking for a target once
	 * nothing accepts, so the stack goes on the ground where someone can pick it up. The chat line
	 * names the item and the spot; a silent drop is how items go missing without anyone noticing
	 * until they despawn.
	 */
	static void dropStack(ServerLevel level, CopperGolem golem) {
		ItemStack held = golem.getMainHandItem();
		if (held.isEmpty())
			return;

		ItemStack dropped = held.copy();
		golem.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
		CARRIES.remove(golem);
		ReturnTrip.forget(golem);

		ItemEntity entity = new ItemEntity(level, golem.getX(), golem.getY() + 0.25D, golem.getZ(), dropped);
		entity.setDefaultPickUpDelay();
		level.addFreshEntity(entity);

		BlockPos at = golem.blockPosition();
		Component line = Component.literal("[铜傀儡] 所有铜箱都放不下，丢弃了 ")
			.withStyle(ChatFormatting.YELLOW)
			.append(dropped.getHoverName().copy().withStyle(ChatFormatting.WHITE))
			.append(Component.literal(String.format(" ×%d，位置 (%d, %d, %d)",
				dropped.getCount(), at.getX(), at.getY(), at.getZ())).withStyle(ChatFormatting.YELLOW));
		level.getServer().getPlayerList().broadcastSystemMessage(line, false);

		ModLog.info("[cgp] {} dropped {} x{} at {} - no copper chest could take it",
			golem.getName().getString(), dropped.getItem(), dropped.getCount(), at);
	}

	private record StowCandidate(BlockPos pos, Container container, int rank) {
	}

	/**
	 * Copper chests to try when a golem gives up: the one the carry came from first (rank 0), the
	 * golem's others after it (rank 1), each group ordered by distance.
	 *
	 * <p>Only copper chests: they are the golems' own intake, so a stack can always be handed back
	 * to one of them. Ordinary chests, barrels and the rest are deliberately not candidates - a
	 * stack appearing in a chest the golem never walked to reads as a teleport, and inserting into a
	 * machine (furnace, hopper, brewing stand) behind the player's back is worse.
	 *
	 * <p>Scans the 3x3 chunks around the golem and skips any chunk that is not already loaded:
	 * pulling chunks off disk inside an AI tick would cost far more than the cleanup is worth.
	 */
	private static List<StowCandidate> stowCandidates(ServerLevel level, CopperGolem golem, BlockPos origin) {
		BlockPos center = golem.blockPosition();
		int centerX = center.getX() >> 4;
		int centerZ = center.getZ() >> 4;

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
					if (!state.is(BlockTags.COPPER_CHESTS))
						continue;

					Container container = Containers.fullView(level, pos, state);
					if (container == null || Containers.isViewed(level, pos, container))
						continue;

					found.add(new StowCandidate(pos.immutable(), container, pos.equals(origin) ? 0 : 1));
				}
			}
		}

		found.sort(Comparator.comparingInt(StowCandidate::rank)
			.thenComparingDouble(candidate -> candidate.pos().distSqr(center)));
		return found;
	}

	public static void forget(CopperGolem golem) {
		CARRIES.remove(golem);
	}
}
