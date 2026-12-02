package dev.raya.cgp.memory;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;

/** Identifies one chest across restarts: dimension id plus block position. */
public record ChestKey(Identifier dimension, int x, int y, int z) {

	public static final Codec<ChestKey> CODEC = RecordCodecBuilder.create(instance -> instance.group(
		Identifier.CODEC.fieldOf("dim").forGetter(ChestKey::dimension),
		Codec.INT.fieldOf("x").forGetter(ChestKey::x),
		Codec.INT.fieldOf("y").forGetter(ChestKey::y),
		Codec.INT.fieldOf("z").forGetter(ChestKey::z)
	).apply(instance, ChestKey::new));

	public static ChestKey of(Level level, BlockPos pos) {
		return new ChestKey(level.dimension().identifier(), pos.getX(), pos.getY(), pos.getZ());
	}

	public BlockPos pos() {
		return new BlockPos(x, y, z);
	}
}
