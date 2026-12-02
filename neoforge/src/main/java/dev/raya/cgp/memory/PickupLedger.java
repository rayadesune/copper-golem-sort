package dev.raya.cgp.memory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * The golem's pickup worklist: <b>one sheet per copper chest</b>, served one sheet at a time, in a
 * rotation that keeps turning.
 *
 * <p>Three chests means three sheets. The golem works the first one until it has gone round - every
 * entry either delivered or carried back once - then moves to the second, then the third, then back
 * to the first, and starts over. A sheet that turns out to be empty also counts as finished: the
 * rotation still moves on, and that sheet gets another look when its turn comes round again. There
 * is no idle state, because something can be put into any chest at any moment and the lap is what
 * finds it.
 *
 * <p>Switching sheets is the one moment a sheet is re-read. That matters because a sheet is written
 * at exactly one other moment: when this golem <em>stands at</em> that chest. Contact is the only
 * point where the mod can see a chest's real contents, so a sheet for a chest nobody has touched
 * for a while may name items that are gone or miss items just placed. The first thing a rotation
 * does is therefore send the golem to the chest to look again ({@code needsRefresh}); the sheet is
 * not trusted for picking until that visit happened.
 *
 * <p>Within one sheet the rule is the one a player would write down:
 *
 * <ol>
 *   <li>Take the first entry. Walk to its chest and take that stack.</li>
 *   <li>If it comes back unplaced, move it to the end. The next entry is now first.</li>
 *   <li>When every entry has had its turn, the sheet is done and the rotation moves on. The failed
 *       entries are at the front again next time this sheet comes round.</li>
 * </ol>
 *
 * <p>New items go to the <b>front</b> of their sheet. An item a player has just put into a chest is
 * far more likely to be placeable than the stack that has already been carried around without a
 * home, so it must not start its life behind the failures.
 *
 * <p>Order is a number, not a list position: an item inserted at the front gets one just below the
 * current minimum, a failure gets one just above the current maximum. Numbers survive a reload,
 * positions do not.
 *
 * <p>The sheets belong to one golem and are stored in that golem's custom data. They are
 * deliberately not shared: gossip only swaps the chest memory (which chest is likely to accept
 * what), and every golem re-reads a chest on arrival anyway, so a copied worklist would only add
 * entries the copying golem has to unlearn.
 */
public final class PickupLedger {

	/** How far a golem will serve a sheet from. Matches the transport behaviour's own search. */
	private static final int SERVE_RADIUS = 32;

	/** One sheet per chest, in rotation order (discovery order). */
	private final Map<ChestKey, Sheet> sheets;
	/** The sheet being worked right now. Null only before a first copper chest is known. */
	private ChestKey active;
	/** Entries of the active sheet that have not had their turn this round. */
	private int pending;

	public PickupLedger() {
		this.sheets = new LinkedHashMap<>();
	}

	private PickupLedger(Map<ChestKey, Sheet> sheets, ChestKey active, int pending) {
		this.sheets = new LinkedHashMap<>(sheets);
		this.active = active;
		this.pending = pending;
	}

	/** Rebuilds a worklist from persisted state. Package-private: only the codec does this. */
	static PickupLedger of(Map<ChestKey, Sheet> sheets, ChestKey active, int pending) {
		return new PickupLedger(sheets, active, pending);
	}

	/** One item type, in the order this sheet should try them. */
	public record Entry(Item item, ChestKey chest, long order, int failures) {
	}

	/** Everything known about one chest: its ordered entries and when it was last looked into. */
	static final class Sheet {
		final List<Entry> entries = new ArrayList<>();
		long seenAt;
		boolean needsRefresh = true;
	}

	// --- reading ------------------------------------------------------------------------------

	/** The sheet currently being worked, or null only before a first copper chest is known. */
	public ChestKey active() {
		return active;
	}

	/** Turns of the current round still owed. Persisted so a restart does not restart the round. */
	public int pending() {
		return pending;
	}

	/** True when this chest is the one the rotation is serving. */
	public boolean isActive(ChestKey chest) {
		return chest != null && chest.equals(active);
	}

	/** True when this chest has been chosen but not yet looked into since. */
	public boolean needsRefresh(ChestKey chest) {
		Sheet sheet = chest == null ? null : sheets.get(chest);
		return sheet != null && sheet.needsRefresh;
	}

	/**
	 * The entry the golem should take next, or null when there is nothing in reach.
	 *
	 * <p>Only the active sheet is served - that is the whole point of the rotation. While that
	 * sheet is marked {@code needsRefresh} its first entry is still answered, because the golem has
	 * to walk to the chest before anything can be believed; the actual take happens after
	 * {@link #observe} has refreshed the sheet.
	 */
	public Entry next(Level level, BlockPos from) {
		Sheet sheet = active == null ? null : sheets.get(active);
		if (sheet == null || sheet.entries.isEmpty())
			return null;
		if (sheet.needsRefresh)
			return sheet.entries.get(0);
		if (!servable(level, from, active))
			return null;
		return sheet.entries.get(0);
	}

	/** The first entry of a sheet that this chest's contents still contain, or null. */
	public Entry head(ChestKey chest, List<Item> present) {
		Sheet sheet = sheets.get(chest);
		if (sheet == null)
			return null;
		for (Entry entry : sheet.entries) {
			if (present.contains(entry.item()))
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

	/** Total entries across every sheet. */
	public int size() {
		int total = 0;
		for (Sheet sheet : sheets.values())
			total += sheet.entries.size();
		return total;
	}

	/** How many chests have a sheet. */
	public int sheetCount() {
		return sheets.size();
	}

	/** The active sheet's entries, head first. Empty when nothing is active. */
	public List<Entry> entries() {
		Sheet sheet = active == null ? null : sheets.get(active);
		return sheet == null ? List.of() : List.copyOf(sheet.entries);
	}

	/** Every sheet, in rotation order, as (chest, entries, needsRefresh). Read-only view. */
	public List<SheetView> sheetViews() {
		List<SheetView> views = new ArrayList<>(sheets.size());
		sheets.forEach((chest, sheet) -> views.add(new SheetView(chest, List.copyOf(sheet.entries),
			sheet.needsRefresh, sheet.seenAt, chest.equals(active))));
		return views;
	}

	public record SheetView(ChestKey chest, List<Entry> entries, boolean needsRefresh, long seenAt,
		boolean active) {
	}

	// --- writing ------------------------------------------------------------------------------

	/**
	 * Brings this chest's sheet in line with what the golem is standing at: types that are gone
	 * leave, types that are new are inserted at the front in slot order.
	 *
	 * <p>Also stamps "this golem has seen this chest now", which is what a look at the sheets can
	 * report - including the case where an item was removed.
	 *
	 * <p>When this chest is the active sheet and still marked {@code needsRefresh}, this contact is
	 * the visit the rotation asked for: the mark clears and the round starts with the sheet as it
	 * really is now. A contact at the active chest with the round already spent also starts the
	 * next round - that is the single-chest case, where the next sheet in the rotation is this one.
	 * Any other contact (walking past another copper chest, dropping a load back) only refreshes
	 * that sheet's contents - it does not reset the current round.
	 */
	public boolean observe(Level level, ChestKey chest, List<Item> present, long now, int maxEntries) {
		boolean changed = false;

		Sheet sheet = sheets.get(chest);
		if (sheet == null) {
			sheet = new Sheet();
			sheets.put(chest, sheet);
			changed = true;
		}

		// Only before the first chest is known: whichever chest the golem touches first becomes the
		// start of the rotation.
		if (active == null) {
			active = chest;
			sheet.needsRefresh = true;
			changed = true;
		}

		if (sheet.seenAt != now) {
			sheet.seenAt = now;
			changed = true;
		}

		changed |= sheet.entries.removeIf(entry -> !present.contains(entry.item()));

		List<Item> fresh = new ArrayList<>();
		for (Item item : present) {
			if (!has(sheet, item))
				fresh.add(item);
		}

		if (!fresh.isEmpty()) {
			long base = sheet.entries.isEmpty() ? 0L : sheet.entries.get(0).order();
			for (int index = 0; index < fresh.size(); index++)
				sheet.entries.add(index, new Entry(fresh.get(index), chest, base - fresh.size() + index, 0));
			changed = true;
		}

		while (sheet.entries.size() > maxEntries) {
			sheet.entries.remove(sheet.entries.size() - 1);
			changed = true;
		}

		changed |= dropDeadSheets(level, chest);

		if (chest.equals(active) && sheets.get(chest) == sheet) {
			if (sheet.needsRefresh) {
				sheet.needsRefresh = false;
				pending = sheet.entries.size();
				changed = true;
			} else if (pending == 0 && !sheet.entries.isEmpty()) {
				// The round was spent and the rotation came back round to this sheet. Looking at the
				// chest again is the start of the next round.
				pending = sheet.entries.size();
				changed = true;
			}
		}

		if (chest.equals(active) && sheet.entries.isEmpty() && finishRound())
			changed = true;

		return changed;
	}

	/** The type came back unplaced: to the end of its sheet, where it waits for the rotation. */
	public boolean failed(ChestKey chest, Item item) {
		Sheet sheet = sheets.get(chest);
		if (sheet == null)
			return false;

		int failures = 1;

		for (int index = 0; index < sheet.entries.size(); index++) {
			Entry entry = sheet.entries.get(index);
			if (!entry.item().equals(item))
				continue;
			failures = entry.failures() + 1;
			sheet.entries.remove(index);
			break;
		}

		long after = sheet.entries.isEmpty() ? 0L : sheet.entries.get(sheet.entries.size() - 1).order() + 1L;
		sheet.entries.add(new Entry(item, chest, after, failures));
		return true;
	}

	/** A delivery landed: the entry keeps its place, only its failure count is forgotten. */
	public boolean delivered(ChestKey chest, Item item) {
		Sheet sheet = sheets.get(chest);
		if (sheet == null)
			return false;

		for (int index = 0; index < sheet.entries.size(); index++) {
			Entry entry = sheet.entries.get(index);
			if (!entry.item().equals(item) || entry.failures() == 0)
				continue;
			sheet.entries.set(index, new Entry(entry.item(), entry.chest(), entry.order(), 0));
			return true;
		}
		return false;
	}

	/** The last of that type left the chest in a golem's hand - the entry has nothing left to name. */
	public boolean remove(ChestKey chest, Item item) {
		Sheet sheet = sheets.get(chest);
		return sheet != null && sheet.entries.removeIf(entry -> entry.item().equals(item));
	}

	/**
	 * One entry of the active sheet was taken. That is one turn spent; when the last turn is gone
	 * the rotation moves to the next sheet.
	 */
	public boolean took(ChestKey chest) {
		if (!chest.equals(active))
			return false;
		if (pending > 0)
			pending--;
		return finishRound();
	}

	/**
	 * The golem found nothing it could walk to at all. That means the active sheet names a chest
	 * this golem cannot reach - removed, out of the behaviour's search radius, or with no path -
	 * and standing there would freeze the rotation on it. Move to the next sheet instead, which is
	 * re-read before anything is taken from it.
	 */
	public boolean skipActive() {
		Sheet sheet = active == null ? null : sheets.get(active);
		if (sheet == null)
			return false;

		boolean changed = !sheet.needsRefresh || pending != 0;
		sheet.needsRefresh = true;
		pending = 0;
		return advance() || changed;
	}

	private boolean has(Sheet sheet, Item item) {
		for (Entry entry : sheet.entries) {
			if (entry.item().equals(item))
				return true;
		}
		return false;
	}

	/**
	 * A sheet whose chest is no longer a copper chest has nothing left to name.
	 *
	 * <p>{@code contact} is the chest being looked at right now and is never dropped - the check
	 * would be a race against a block the golem is standing next to. Every other sheet, including
	 * the active one, is fair game: a rotation pointing at a chest a player removed would otherwise
	 * send the golem to a block that is not there, forever.
	 */
	private boolean dropDeadSheets(Level level, ChestKey contact) {
		boolean changed = false;
		var iterator = sheets.entrySet().iterator();

		while (iterator.hasNext()) {
			Map.Entry<ChestKey, Sheet> entry = iterator.next();
			ChestKey key = entry.getKey();
			if (key.equals(contact))
				continue;
			if (!key.dimension().equals(level.dimension().identifier()))
				continue;
			if (!level.isLoaded(key.pos()))
				continue;
			if (level.getBlockState(key.pos()).is(BlockTags.COPPER_CHESTS))
				continue;

			iterator.remove();
			changed = true;
		}

		if (active != null && !sheets.containsKey(active)) {
			// The chest this round was being worked from is gone. Start at the front of what is
			// left; that sheet is re-read before anything is taken from it.
			active = sheets.isEmpty() ? null : sheets.keySet().iterator().next();
			pending = 0;
			if (active != null)
				sheets.get(active).needsRefresh = true;
			changed = true;
		}

		return changed;
	}

	/** Ends the current round if every entry on the active sheet has had its turn. */
	private boolean finishRound() {
		Sheet sheet = active == null ? null : sheets.get(active);
		if (sheet == null || sheet.needsRefresh)
			return false;
		if (!sheet.entries.isEmpty() && pending > 0)
			return false;
		return advance();
	}

	/**
	 * Moves to the next sheet in the rotation, wrapping round to the first.
	 *
	 * <p>Nothing is skipped. An empty sheet is still a turn: the golem walks to that chest, looks
	 * inside, finds it empty (or not - that is exactly what the look is for) and moves on. Skipping
	 * "recently seen empty" sheets is what used to leave the rotation with nothing to do, and a
	 * chest being empty a moment ago says nothing about whether a player has filled it since.
	 *
	 * <p>With a single sheet the next sheet is this one. There is nothing to switch to, so the round
	 * simply ends; the next contact with that chest starts the next round.
	 */
	private boolean advance() {
		if (sheets.isEmpty()) {
			boolean changed = active != null;
			active = null;
			pending = 0;
			return changed;
		}

		List<ChestKey> keys = new ArrayList<>(sheets.keySet());
		int index = active == null ? -1 : keys.indexOf(active);
		ChestKey next = keys.get((index + 1) % keys.size());

		if (next.equals(active))
			return false;

		active = next;
		pending = 0;
		sheets.get(next).needsRefresh = true;
		return true;
	}

	// --- discovery ----------------------------------------------------------------------------

	/**
	 * Adds every copper chest near the golem that has no sheet yet, and makes sure the rotation has
	 * somewhere to start.
	 *
	 * <p>Chests are ordered by position so every golem that scans the same area builds the same
	 * rotation. New chests are appended after the ones already known, so a base that grows from
	 * three chests to four only adds a fourth turn to the cycle instead of reshuffling it.
	 */
	public boolean discover(Level level, BlockPos center, int radius) {
		boolean changed = dropDeadSheets(level, null);

		List<ChestKey> found = new ArrayList<>();
		int centerX = center.getX() >> 4;
		int centerZ = center.getZ() >> 4;
		long radiusSquared = (long) radius * radius;

		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(centerX + dx, centerZ + dz);
				if (chunk == null)
					continue;

				for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
					BlockPos pos = blockEntity.getBlockPos();
					if (!level.getBlockState(pos).is(BlockTags.COPPER_CHESTS))
						continue;
					if (horizontalDistSqr(pos, center) > radiusSquared)
						continue;

					ChestKey key = ChestKey.of(level, pos);
					if (!sheets.containsKey(key))
						found.add(key);
				}
			}
		}

		found.sort((left, right) -> {
			int byX = Integer.compare(left.x(), right.x());
			if (byX != 0)
				return byX;
			int byZ = Integer.compare(left.z(), right.z());
			if (byZ != 0)
				return byZ;
			return Integer.compare(left.y(), right.y());
		});

		changed |= addNewSheets(found);

		if (active == null && !sheets.isEmpty()) {
			active = sheets.keySet().iterator().next();
			sheets.get(active).needsRefresh = true;
			changed = true;
		}

		return changed;
	}

	private static long horizontalDistSqr(BlockPos pos, BlockPos center) {
		long dx = pos.getX() - center.getX();
		long dz = pos.getZ() - center.getZ();
		return dx * dx + dz * dz;
	}

	private boolean addNewSheets(List<ChestKey> found) {
		boolean changed = false;
		for (ChestKey key : found) {
			sheets.put(key, new Sheet());
			changed = true;
		}
		return changed;
	}

}
