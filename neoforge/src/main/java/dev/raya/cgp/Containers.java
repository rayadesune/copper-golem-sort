package dev.raya.cgp;

import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Small helpers shared by the decision code and the tidier. */
public final class Containers {

	private Containers() {
	}

	/**
	 * The container to read or write at a position. A double chest is two block entities, so the
	 * block entity itself would only ever expose one half; {@code ChestBlock.getContainer}
	 * reassembles both. Copper chests go through the same path - they are chests, just weathered.
	 */
	public static Container fullView(Level level, BlockPos pos, BlockState state) {
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (blockEntity == null)
			return null;

		if (state.getBlock() instanceof ChestBlock chestBlock) {
			Container full = ChestBlock.getContainer(chestBlock, state, level, pos, false);
			if (full != null)
				return full;
		}

		return blockEntity instanceof Container container ? container : null;
	}

	/**
	 * True when a player currently has this container on screen.
	 *
	 * <p>Two reasons this matters: reordering slots under an open window desyncs the client's view
	 * (the player can then pick up a stack that is not there), and a chest being dragged in is not
	 * one a golem should be rearranging mid-gesture.
	 */
	public static boolean isViewed(Level level, BlockPos pos, Container container) {
		if (level.getBlockEntity(pos) instanceof ChestBlockEntity
			&& ChestBlockEntity.getOpenCount(level, pos) > 0) {
			return true;
		}

		// Non-chest containers (barrels, shulkers, hoppers) have no opener counter to ask, and a
		// double chest's CompoundContainer is a fresh object that never compares equal to the
		// container the menu was built from - walking the open menus covers both cases.
		for (Player player : level.players()) {
			for (Slot slot : player.containerMenu.slots) {
				if (slot.container == container)
					return true;
			}
		}
		return false;
	}
}
