package dev.raya.cgp.memory;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;

/** Identifies one chest across restarts: dimension id plus block position. */
public record ChestKey(Identifier dimension, int x, int y, int z) {

	public static ChestKey of(Level level, BlockPos pos) {
		return new ChestKey(level.dimension().identifier(), pos.getX(), pos.getY(), pos.getZ());
	}
}
