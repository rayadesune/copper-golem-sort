package dev.raya.cgp;

import java.util.Map;
import java.util.WeakHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.animal.golem.CopperGolem;

/**
 * The block a golem is currently walking to.
 *
 * <p>Vanilla decides on a target in {@code isTargetValidToPick} (which knows the position) but
 * performs the actual deposit in {@code putDownItem} (which is handed only a {@code Container}).
 * A double chest's container is a {@code CompoundContainer} that has no position at all, so the
 * position has to be carried across. Weak keys: it is a hint, never authoritative.
 */
public final class CgpTargets {

	private static final Map<CopperGolem, BlockPos> LAST_TARGET = new WeakHashMap<>();

	private CgpTargets() {
	}

	public static void remember(CopperGolem golem, BlockPos pos) {
		LAST_TARGET.put(golem, pos.immutable());
	}

	public static BlockPos lastOf(CopperGolem golem) {
		return LAST_TARGET.get(golem);
	}
}
