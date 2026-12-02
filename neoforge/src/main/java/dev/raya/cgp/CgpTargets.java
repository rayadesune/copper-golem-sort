package dev.raya.cgp;

import java.util.Map;
import java.util.WeakHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.animal.golem.CopperGolem;

/**
 * The block a golem is currently walking to.
 *
 * <p>Vanilla decides on a target in {@code isTargetValidToPick} (which knows the position) but
 * performs the actual deposit in {@code putDownItem} (which is handed only a {@code Container}).
 * A double chest's container is a {@code CompoundContainer} that has no position at all, so the
 * position has to be carried across. Weak keys: it is a hint, never authoritative.
 *
 * <p>The per-golem entry is only a hint because a target search visits many chests and the last one
 * seen is not necessarily the one that was chosen. The container-keyed map is exact: the container
 * a target was built from is the very instance handed to the deposit later, so identity answers
 * "which chest am I actually putting this into" even for a double chest.
 */
public final class CgpTargets {

	private static final Map<CopperGolem, BlockPos> LAST_TARGET = new WeakHashMap<>();
	private static final Map<Container, BlockPos> CONTAINER_POS = new WeakHashMap<>();

	private CgpTargets() {
	}

	public static void remember(CopperGolem golem, BlockPos pos) {
		LAST_TARGET.put(golem, pos.immutable());
	}

	public static BlockPos lastOf(CopperGolem golem) {
		return LAST_TARGET.get(golem);
	}

	/** Ties the container instance a target was built from to its position. Weak: the entry goes
	 * away with the container, and a replaced target takes its position with it. */
	public static void rememberContainer(Container container, BlockPos pos) {
		if (container != null && pos != null)
			CONTAINER_POS.put(container, pos.immutable());
	}

	/** The position of exactly this container instance, or null when it was never seen. */
	public static BlockPos posOf(Container container) {
		return container == null ? null : CONTAINER_POS.get(container);
	}
}
