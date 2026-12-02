package dev.raya.cgp.tidy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.CgpMod;
import dev.raya.cgp.Containers;
import dev.raya.cgp.ModLog;
import dev.raya.cgp.SimilarItems;
import dev.raya.cgp.memory.ChestKey;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Merges partial stacks inside a container a golem has just deposited into, then optionally groups
 * the contents by category.
 *
 * <p>Vanilla moves at most 16 items per trip and drops them into the frontmost usable slot, so four
 * trips of 64 cobblestone produce four slots of 16 instead of one slot of 64. There is no hook that
 * exposes a slot choice, so the only place this can be corrected is after the fact: let vanilla
 * deposit, then consolidate. That is why {@link #schedule} is called from {@code putDownItem} -
 * after the write, not before it.
 *
 * <p>Deliberately conservative: only containers a golem actually touched are ever tidied
 * automatically, and a container someone is currently viewing is skipped so a live drag cannot be
 * raced. A copper chest is merged in place but never sorted or compacted: the pickup path picks by
 * item type from the chest's own sheet, so slot order no longer matters to the golem, and the
 * arrangement the player gave that chest should stay where it is. Containers the golems never visit
 * are only reached through the explicit {@code /cgp tidy} sweep, which is what {@link #tidyArea} is
 * for.
 *
 * <p>NeoForge has no scheduler, so both the delay and the sweep are driven from the server tick
 * hook in {@link CgpMod}.
 */
public final class ContainerTidy {

	private static final List<Pending> PENDING = new ArrayList<>();
	private static final List<Sweep> SWEEPS = new ArrayList<>();

	/** Containers per tick during a {@code /cgp tidy} sweep. A hundred chests is a few thousand slot
	 * writes - fine in aggregate, awful in a single tick on a 2 GB server. */
	private static final int SWEEP_PER_TICK = 6;

	private static long ticks;

	private ContainerTidy() {
	}

	private static final class Pending {
		final ChestKey key;
		final ResourceKey<Level> dimension;
		final BlockPos pos;
		long dueTick;

		Pending(ChestKey key, ResourceKey<Level> dimension, BlockPos pos, long dueTick) {
			this.key = key;
			this.dimension = dimension;
			this.pos = pos;
			this.dueTick = dueTick;
		}
	}

	private static final class Sweep {
		final ServerLevel level;
		final List<BlockPos> targets;
		final java.util.function.IntConsumer onDone;
		int cursor;
		int touched;

		Sweep(ServerLevel level, List<BlockPos> targets, java.util.function.IntConsumer onDone) {
			this.level = level;
			this.targets = targets;
			this.onDone = onDone;
		}
	}

	/**
	 * Queues a tidy pass for a container a golem has just deposited into. Repeated calls for the
	 * same block within the delay window collapse into the later of the two, so a golem that
	 * deposits twice in a row still ends with exactly one pass after the last write.
	 */
	public static void schedule(Level level, BlockPos pos) {
		if (!CgpConfig.TIDY_ENABLED.get() || level == null || pos == null)
			return;

		ChestKey key = ChestKey.of(level, pos);
		long due = ticks + CgpConfig.TIDY_DELAY_TICKS.get();

		for (Pending pending : PENDING) {
			if (pending.key.equals(key)) {
				if (due > pending.dueTick)
					pending.dueTick = due;
				return;
			}
		}

		PENDING.add(new Pending(key, level.dimension(), pos.immutable(), due));
	}

	/** Called once per server tick from {@link CgpMod}. */
	public static void tick(MinecraftServer server) {
		ticks++;

		if (!PENDING.isEmpty()) {
			Iterator<Pending> iterator = PENDING.iterator();
			while (iterator.hasNext()) {
				Pending pending = iterator.next();
				if (pending.dueTick > ticks)
					continue;
				iterator.remove();

				ServerLevel level = server.getLevel(pending.dimension);
				if (level == null)
					continue;
				try {
					tidy(level, pending.pos);
				} catch (Throwable failure) {
					CgpMod.LOGGER.warn("tidy failed at {}: {}", pending.key, failure.toString());
				}
			}
		}

		if (SWEEPS.isEmpty())
			return;

		Iterator<Sweep> sweeps = SWEEPS.iterator();
		while (sweeps.hasNext()) {
			Sweep sweep = sweeps.next();
			int processed = 0;
			while (sweep.cursor < sweep.targets.size() && processed < SWEEP_PER_TICK) {
				if (tidy(sweep.level, sweep.targets.get(sweep.cursor++)))
					sweep.touched++;
				processed++;
			}
			if (sweep.cursor >= sweep.targets.size()) {
				sweeps.remove();
				if (sweep.onDone != null)
					sweep.onDone.accept(sweep.touched);
			}
		}
	}

	/**
	 * Tidies every container within {@code radius} blocks of {@code center}.
	 *
	 * <p>Only already-loaded chunks are visited: pulling chunks from disk to rearrange chests nobody
	 * is standing next to would cost far more than the cleanliness is worth, and a golem cannot
	 * reach those chunks either.
	 *
	 * @param onDone receives the number of containers actually rewritten.
	 */
	public static void tidyArea(ServerLevel level, BlockPos center, int radius,
		java.util.function.IntConsumer onDone) {
		if (!CgpConfig.TIDY_ENABLED.get()) {
			onDone.accept(0);
			return;
		}

		int r = Math.max(1, Math.min(radius, 64));
		double rSquared = (double) r * r;
		List<BlockPos> targets = new ArrayList<>();

		int minChunkX = (center.getX() - r) >> 4;
		int maxChunkX = (center.getX() + r) >> 4;
		int minChunkZ = (center.getZ() - r) >> 4;
		int maxChunkZ = (center.getZ() + r) >> 4;

		for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
			for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
				if (chunk == null)
					continue;

				for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
					if (!(blockEntity instanceof Container))
						continue;
					BlockPos pos = blockEntity.getBlockPos();
					if (pos.distSqr(center) > rSquared)
						continue;
					targets.add(pos);
				}
			}
		}

		if (targets.isEmpty()) {
			onDone.accept(0);
			return;
		}

		SWEEPS.add(new Sweep(level, targets, onDone));
	}

	/** @return true when at least one slot was rewritten (i.e. the container was actually untidy). */
	static boolean tidy(ServerLevel level, BlockPos pos) {
		if (!CgpConfig.TIDY_ENABLED.get())
			return false;
		if (!level.isLoaded(pos))
			return false;

		BlockState state = level.getBlockState(pos);
		boolean copperChest = state.is(BlockTags.COPPER_CHESTS);

		Container container = Containers.fullView(level, pos, state);
		if (container == null)
			return false;

		if (CgpConfig.TIDY_SKIP_VIEWED.get() && Containers.isViewed(level, pos, container))
			return false;

		// A copper chest keeps the arrangement its owner gave it. The pickup path no longer cares
		// about slot order - it picks by item type from the chest's sheet - so merging fragments in
		// place is the whole job here; compacting or sorting would move stacks the player put down.
		if (copperChest)
			return CgpConfig.TIDY_MERGE.get() && mergeInPlace(container);

		int size = container.getContainerSize();
		ItemStack[] before = new ItemStack[size];
		List<ItemStack> items = new ArrayList<>(size);

		for (int slot = 0; slot < size; slot++) {
			ItemStack stack = container.getItem(slot);
			before[slot] = stack.copy();
			if (!stack.isEmpty())
				items.add(stack.copy());
		}

		if (items.size() < 2)
			return false;

		List<ItemStack> next = CgpConfig.TIDY_MERGE.get() ? merged(items) : items;
		if (CgpConfig.TIDY_SORT.get())
			next.sort(orderByCategory());

		int changed = 0;
		for (int slot = 0; slot < size; slot++) {
			ItemStack target = slot < next.size() ? next.get(slot) : ItemStack.EMPTY;
			if (!ItemStack.matches(before[slot], target)) {
				container.setItem(slot, target);
				changed++;
			}
		}

		if (changed > 0)
			container.setChanged();

		int freed = items.size() - next.size();
		if (CgpConfig.TIDY_DEBUG.get() && (changed > 0 || freed > 0)) {
			ModLog.info("tidy {}: {} stacks -> {} stacks ({} slot(s) freed), wrote {} slot(s)",
				pos, items.size(), next.size(), freed, changed);
		}
		return changed > 0;
	}

	/**
	 * Fills fragments of the same item into the first slot that already holds it, leaving every
	 * other slot exactly where it is. This is what a copper chest gets: a golem deposits 16 at a
	 * time, so the same item can end up in several slots, but the slots themselves belong to the
	 * player.
	 *
	 * <p>Same item <b>and</b> same components, stackable items only - the same safety gate as
	 * {@link #merged}, so an item whose contents live in a component (shulker box, bundle, written
	 * book) can never be folded into another stack.
	 */
	private static boolean mergeInPlace(Container container) {
		int size = container.getContainerSize();
		boolean changed = false;

		for (int slot = 0; slot < size; slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty() || stack.getMaxStackSize() <= 1)
				continue;

			int max = stack.getMaxStackSize();
			int count = stack.getCount();

			for (int other = slot + 1; other < size && count < max; other++) {
				ItemStack candidate = container.getItem(other);
				if (candidate.isEmpty() || !ItemStack.isSameItemSameComponents(stack, candidate))
					continue;

				int moved = Math.min(max - count, candidate.getCount());
				if (moved <= 0)
					continue;

				count += moved;
				int left = candidate.getCount() - moved;
				if (left <= 0) {
					container.setItem(other, ItemStack.EMPTY);
				} else {
					ItemStack remainder = candidate.copy();
					remainder.setCount(left);
					container.setItem(other, remainder);
				}
				changed = true;
			}

			if (count != stack.getCount()) {
				ItemStack filled = stack.copy();
				filled.setCount(count);
				container.setItem(slot, filled);
			}
		}

		if (changed)
			container.setChanged();

		return changed;
	}

	/**
	 * Fills existing stacks before opening new ones, so 4x16 becomes 1x64.
	 * {@code isSameItemSameComponents} is what keeps two differently-enchanted pickaxes from being
	 * treated as the same item.
	 */
	private static List<ItemStack> merged(List<ItemStack> items) {
		List<ItemStack> result = new ArrayList<>(items.size());

		for (ItemStack item : items) {
			// Non-stackables never merge, and this is also the safety gate that keeps anything
			// carrying a hidden payload (shulker boxes, bundles, written books, filled maps) out of
			// the merge path: an item whose contents live in a data component is one equality
			// regression away from having its contents silently overwritten. Refusing to touch them
			// costs nothing - they cannot be merged.
			if (item.getMaxStackSize() <= 1) {
				result.add(item.copy());
				continue;
			}

			ItemStack remaining = item.copy();
			int max = Math.max(1, remaining.getMaxStackSize());

			for (ItemStack target : result) {
				if (remaining.isEmpty())
					break;
				if (!ItemStack.isSameItemSameComponents(target, remaining))
					continue;

				int space = max - target.getCount();
				if (space <= 0)
					continue;

				int moved = Math.min(space, remaining.getCount());
				target.setCount(target.getCount() + moved);
				remaining.setCount(remaining.getCount() - moved);
			}

			if (!remaining.isEmpty())
				result.add(remaining);
		}

		return result;
	}

	/** Category first (config order), then item id, then fullest first. */
	private static Comparator<ItemStack> orderByCategory() {
		SimilarItems similar = CgpMod.similarItems();
		return (left, right) -> {
			int leftGroup = similar.firstGroupIndex(left.getItem());
			int rightGroup = similar.firstGroupIndex(right.getItem());
			if (leftGroup != rightGroup)
				return Integer.compare(leftGroup, rightGroup);

			int byName = itemId(left.getItem()).compareTo(itemId(right.getItem()));
			if (byName != 0)
				return byName;

			return Integer.compare(right.getCount(), left.getCount());
		};
	}

	private static String itemId(Item item) {
		var id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item);
		return id == null ? "" : id.toString();
	}

	/** Visible for the command's "nothing scheduled" diagnostics and for reload cleanup. */
	public static void clearPending() {
		PENDING.clear();
		SWEEPS.clear();
	}
}
