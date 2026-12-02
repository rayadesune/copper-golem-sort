package dev.raya.cgp.memory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;

/**
 * One pickup list: every item type this golem knows about, in the order it should try them, with
 * the copper chest that particular type sits in.
 *
 * <p>The rule is the one a player would write down:
 *
 * <ol>
 *   <li>Take the first entry whose chest is within reach. Walk there and take that stack.</li>
 *   <li>If it comes back unplaced, move it to the end. The next entry is now first.</li>
 *   <li>When the list has gone round, the entries that failed are at the front again and get their
 *       second try. No timers, no rest periods - the rotation itself is the schedule.</li>
 * </ol>
 *
 * <p>New items go to the <b>front</b>. An item a player has just put into a chest is far more
 * likely to be placeable than the stack that has already been carried around without a home, so it
 * must not start its life behind the failures.
 *
 * <p>Order is a number, not a list position: an item inserted at the front gets one just below the
 * current minimum, a failure gets one just above the current maximum. Numbers survive a merge with
 * another golem's list, positions do not.
 *
 * <p>The list belongs to one golem and is stored in that golem's custom data. Golems that work the
 * same area end up with the same list through {@link #merge}, which is what "shared" means here: a
 * golem in another base keeps its own queue instead of inheriting one from across the world.
 *
 * <p>It is written at exactly one moment: when this golem stands at a copper chest and takes
 * something out of it. Contact is the only point where the mod can see a chest's real contents, so
 * it is also the only point where the list learns anything about one.
 */
public final class PickupLedger {

	/** How far a golem will serve an entry from. Matches the transport behaviour's own search. */
	private static final int SERVE_RADIUS = 32;

	private final List<Entry> entries;
	/** When this golem last looked inside each chest. Decides whose copy of a chest wins a merge. */
	private final Map<ChestKey, Long> seenAt;

	public PickupLedger() {
		this.entries = new ArrayList<>();
		this.seenAt = new HashMap<>();
	}

	private PickupLedger(List<Entry> entries, Map<ChestKey, Long> seenAt) {
		this.entries = new ArrayList<>(entries);
		this.seenAt = new HashMap<>(seenAt);
		this.entries.sort(ORDER);
	}

	/** Rebuilds a list from persisted state. Package-private: only the codec does this. */
	static PickupLedger of(List<Entry> entries, Map<ChestKey, Long> seenAt) {
		return new PickupLedger(entries, seenAt);
	}

	/**
	 * One item type in one copper chest.
	 *
	 * <p>{@code failures} is counted for the command and the log only - it no longer decides when
	 * the entry may be tried again, because its position in the list already does that.
	 */
	public record Entry(Item item, ChestKey chest, long order, int failures) {
	}

	private static final Comparator<Entry> ORDER = Comparator.comparingLong(Entry::order)
		.thenComparing(entry -> entry.item().toString())
		.thenComparing(entry -> entry.chest().toString());

	// --- reading ------------------------------------------------------------------------------

	/** The first entry this golem can actually walk to right now, or null when none is in reach. */
	public Entry next(Level level, BlockPos from) {
		for (Entry entry : entries) {
			if (servable(level, from, entry.chest()))
				return entry;
		}
		return null;
	}

	/**
	 * A chest is only worth walking to from a distance this mod can verify: same dimension, inside
	 * the transport behaviour's own 32-block search, still loaded, and still a copper chest. An
	 * unloaded chunk is not this golem's business - reading it would force a synchronous load.
	 */
	private static boolean servable(Level level, BlockPos from, ChestKey key) {
		if (!near(level, from, key))
			return false;
		return level.getBlockState(key.pos()).is(BlockTags.COPPER_CHESTS);
	}

	private static boolean near(Level level, BlockPos from, ChestKey key) {
		if (!key.dimension().equals(level.dimension().identifier()))
			return false;

		BlockPos pos = key.pos();
		if (Math.abs(pos.getY() - from.getY()) > 8)
			return false;
		if (pos.distSqr(from) > (double) SERVE_RADIUS * SERVE_RADIUS)
			return false;

		return level.isLoaded(pos);
	}

	public int size() {
		return entries.size();
	}

	public int chestCount() {
		Set<ChestKey> chests = new HashSet<>();
		for (Entry entry : entries)
			chests.add(entry.chest());
		return chests.size();
	}

	public List<Entry> entries() {
		return List.copyOf(entries);
	}

	public Map<ChestKey, Long> seenAt() {
		return Map.copyOf(seenAt);
	}

	// --- writing ------------------------------------------------------------------------------

	/**
	 * Brings the list in line with the chest this golem is standing at: types that are gone leave,
	 * types that are new are inserted at the front in slot order.
	 *
	 * <p>Also stamps "this golem has seen this chest now", which is what lets a merge tell a fresh
	 * copy of a chest's contents from a stale one - including the case where an item was removed.
	 *
	 * <p>Contact is also where a chest that has been broken since is noticed, so entries naming one
	 * are dropped here rather than being carried around forever.
	 */
	public boolean observe(Level level, ChestKey chest, List<Item> present, long now, int maxEntries) {
		boolean changed = !Long.valueOf(now).equals(seenAt.put(chest, now));

		changed |= entries.removeIf(entry -> entry.chest().equals(chest) && !present.contains(entry.item()));

		changed |= entries.removeIf(entry -> !entry.chest().equals(chest) && entry.chest()
			.dimension().equals(level.dimension().identifier())
			&& level.isLoaded(entry.chest().pos())
			&& !level.getBlockState(entry.chest().pos()).is(BlockTags.COPPER_CHESTS));

		List<Item> fresh = new ArrayList<>();
		for (Item item : present) {
			if (!has(chest, item))
				fresh.add(item);
		}

		if (!fresh.isEmpty()) {
			long base = entries.isEmpty() ? 0L : entries.get(0).order();
			for (int index = 0; index < fresh.size(); index++)
				entries.add(index, new Entry(fresh.get(index), chest, base - fresh.size() + index, 0));
			changed = true;
		}

		while (entries.size() > maxEntries) {
			entries.remove(entries.size() - 1);
			changed = true;
		}

		return changed;
	}

	/** The type came back unplaced: to the end of the list, where it waits for the rotation. */
	public void failed(ChestKey chest, Item item) {
		int failures = 1;

		for (int index = 0; index < entries.size(); index++) {
			Entry entry = entries.get(index);
			if (!entry.chest().equals(chest) || !entry.item().equals(item))
				continue;
			failures = entry.failures() + 1;
			entries.remove(index);
			break;
		}

		long after = entries.isEmpty() ? 0L : entries.get(entries.size() - 1).order() + 1L;
		entries.add(new Entry(item, chest, after, failures));
	}

	/** A delivery landed: the entry keeps its place, only its failure count is forgotten. */
	public boolean delivered(ChestKey chest, Item item) {
		for (int index = 0; index < entries.size(); index++) {
			Entry entry = entries.get(index);
			if (!entry.chest().equals(chest) || !entry.item().equals(item) || entry.failures() == 0)
				continue;
			entries.set(index, new Entry(entry.item(), entry.chest(), entry.order(), 0));
			return true;
		}
		return false;
	}

	/** The last of that type left the chest in a golem's hand - the entry has nothing left to name. */
	public boolean remove(ChestKey chest, Item item) {
		return entries.removeIf(entry -> entry.chest().equals(chest) && entry.item().equals(item));
	}

	private boolean has(ChestKey chest, Item item) {
		for (Entry entry : entries) {
			if (entry.chest().equals(chest) && entry.item().equals(item))
				return true;
		}
		return false;
	}

	// --- sharing ------------------------------------------------------------------------------

	/**
	 * Two golems that pass each other end up with the same list.
	 *
	 * <p>Per chest, the copy that was looked into more recently wins outright - entries it no longer
	 * has were really gone, and merging the two sets instead would resurrect an item the fresher
	 * golem watched a player take out. The union of the winning copies is then re-sorted by order,
	 * so an entry either golem moved to the back stays at the back.
	 *
	 * <p>Returns one of the two inputs untouched when there is nothing to learn, so the common case
	 * (two golems already in agreement, gossiping every 1.5 s) writes nothing.
	 */
	public static PickupLedger merge(PickupLedger left, PickupLedger right, int maxEntries) {
		Map<ChestKey, Long> seen = new HashMap<>(left.seenAt);
		right.seenAt.forEach((chest, at) -> seen.merge(chest, at, Math::max));

		Set<ChestKey> chests = new HashSet<>();
		for (Entry entry : left.entries)
			chests.add(entry.chest());
		for (Entry entry : right.entries)
			chests.add(entry.chest());

		List<Entry> merged = new ArrayList<>();
		for (ChestKey chest : chests) {
			long seenLeft = left.seenAt.getOrDefault(chest, 0L);
			long seenRight = right.seenAt.getOrDefault(chest, 0L);

			if (seenLeft > seenRight) {
				merged.addAll(left.entriesFor(chest));
			} else if (seenRight > seenLeft) {
				merged.addAll(right.entriesFor(chest));
			} else {
				merged.addAll(left.entriesFor(chest));
				for (Entry entry : right.entriesFor(chest)) {
					if (!left.has(chest, entry.item()))
						merged.add(entry);
				}
			}
		}

		merged.sort(ORDER);
		while (merged.size() > maxEntries)
			merged.remove(merged.size() - 1);

		PickupLedger result = new PickupLedger(merged, seen);
		if (result.equals(left))
			return left;
		if (result.equals(right))
			return right;
		return result;
	}

	private List<Entry> entriesFor(ChestKey chest) {
		List<Entry> found = new ArrayList<>();
		for (Entry entry : entries) {
			if (entry.chest().equals(chest))
				found.add(entry);
		}
		return found;
	}

	@Override
	public boolean equals(Object other) {
		if (this == other)
			return true;
		if (!(other instanceof PickupLedger ledger))
			return false;
		return entries.equals(ledger.entries) && seenAt.equals(ledger.seenAt);
	}

	@Override
	public int hashCode() {
		return 31 * entries.hashCode() + seenAt.hashCode();
	}
}
