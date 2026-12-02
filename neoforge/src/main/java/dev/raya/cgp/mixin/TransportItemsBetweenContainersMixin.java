package dev.raya.cgp.mixin;

import java.util.Set;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.CgpHandler;
import dev.raya.cgp.CgpTargets;
import dev.raya.cgp.gossip.CarryWatch;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.tidy.ContainerTidy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.TransportItemsBetweenContainers;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Every decision the Paper plugin reached through a dedicated event, plus the two outcomes it could
 * only infer, wrapped around the private helpers of {@link TransportItemsBetweenContainers}:
 *
 * <ul>
 *   <li>{@code matchesLeavingItemsRequirement} - "does this chest accept what I am carrying".
 *       Paper fires {@code ItemTransportingEntitySortEvent} from here.</li>
 *   <li>{@code isTargetValidToPick} - "which chest should I walk to". Paper fires
 *       {@code ItemTransportingEntityValidateTargetEvent} from here, which is also where the plugin
 *       records what each chest holds and reorders a copper chest.</li>
 *   <li>{@code addItemsToContainer} - the only observable deposit outcome (did the stack actually
 *       move). Nothing in Paper exposed this; it is what decides "tidy afterwards" versus "mark the
 *       item as having nowhere to go".</li>
 *   <li>{@code pickUpItems} - both ends of a pickup: refuse a stack the golem already gave up on,
 *       and remember where the carried stack came from so a give-up can put it back.</li>
 * </ul>
 *
 * The injections only ever turn a "no" into a "yes", drop a candidate vanilla would have walked to,
 * or record what happened - anything the mod does not care about keeps vanilla behaviour exactly.
 */
@Mixin(TransportItemsBetweenContainers.class)
public abstract class TransportItemsBetweenContainersMixin {

	@Inject(method = "matchesLeavingItemsRequirement", at = @At("RETURN"), cancellable = true)
	private static void cgp$acceptSameCategory(PathfinderMob body, Container container,
		CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		if (CgpHandler.acceptsDeposit(golem, container))
			cir.setReturnValue(true);
	}

	@Inject(method = "isTargetValidToPick", at = @At("RETURN"), cancellable = true)
	private void cgp$rememberAndFilter(PathfinderMob body, Level level, BlockEntity blockEntity,
		Set<GlobalPos> visitedPositions, Set<GlobalPos> unreachablePositions, AABB searchArea,
		CallbackInfoReturnable<TransportItemsBetweenContainers.TransportItemTarget> cir) {

		TransportItemsBetweenContainers.TransportItemTarget target = cir.getReturnValue();
		if (target == null)
			return;

		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		BlockPos pos = target.pos();
		ChestKey key = ChestKey.of(level, pos);
		boolean copperChest = target.state().is(BlockTags.COPPER_CHESTS);

		if (!CgpHandler.worthVisiting(golem, target.container(), key, copperChest, System.currentTimeMillis()))
			cir.setReturnValue(null);
	}

	/**
	 * The one place a deposit outcome is actually observable. {@code addItemsToContainer} is what
	 * moves the stack, and it runs before {@code putDownItem} writes the remainder back onto the
	 * golem, so {@code body.getMainHandItem()} still holds the pre-deposit count here.
	 *
	 * <p>Fewer items on hand afterwards means the chest took the load - that is when a tidy pass is
	 * queued (vanilla drops at most 16 per trip into the frontmost slot, so four trips leave four
	 * fragments behind). An unchanged count means the chest refused: the item is marked as
	 * unplaceable so the golem stops carrying it around and, by gossip, so do its neighbours.
	 */
	@Inject(method = "addItemsToContainer", at = @At("RETURN"))
	private static void cgp$noteDeposit(PathfinderMob body, Container container,
		CallbackInfoReturnable<ItemStack> cir) {
		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		ItemStack before = golem.getMainHandItem();
		if (before.isEmpty())
			return;

		ItemStack after = cir.getReturnValue();
		if (after.getCount() < before.getCount()) {
			CgpHandler.clearUnplaceable(golem, before.getItem());

			BlockPos pos = CgpTargets.lastOf(golem);
			if (pos != null)
				ContainerTidy.schedule(golem.level(), pos);
		} else {
			// Arrived and refused: the acceptance that authorised the walk is stale, so drop the
			// carry back to the soft deadline (Paper's noteDepositRejected) and stop carrying it.
			CarryWatch.targetRejected(golem);
			CgpHandler.markUnplaceable(golem, before.getItem());
		}
	}

	/**
	 * The single pickup rule, applied at the only moment it can still change the outcome: vanilla
	 * takes whatever sits in the first non-empty slot, so the chest is ordered here - deliverable
	 * stacks in front, stuck stacks behind - and a chest that holds nothing but stuck stacks is
	 * refused outright.
	 *
	 * <p>Ordering the chest is what orders the pickups: a batch drains in one pass, the stacks
	 * that have nowhere to go simply stay behind instead of being carried around and timed out.
	 *
	 * <p>The reorder may act on a good guess (no remembered chest takes the item); the refusal
	 * does not - it needs a deposit that actually failed, because skipping on a guess can stall a
	 * whole category once its destination chest is emptied. See {@code CgpHandler#onlyHoldsStuck}.
	 */
	@Inject(method = "pickUpItems", at = @At("HEAD"), cancellable = true)
	private void cgp$skipBlockedPickup(PathfinderMob body, Container container, CallbackInfo ci) {
		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		if (!golem.getMainHandItem().isEmpty())
			return;

		BlockPos pos = container instanceof ChestBlockEntity chest
			? chest.getBlockPos()
			: CgpTargets.lastOf(golem);
		if (pos == null)
			return;

		ChestKey key = ChestKey.of(golem.level(), pos);
		long now = System.currentTimeMillis();

		CgpHandler.putStuckLast(golem, container, key, now);

		if (CgpConfig.SKIP_STUCK_CHESTS.get() && CgpHandler.onlyHoldsStuck(golem, container))
			ci.cancel();
	}

	/**
	 * Vanilla's "searched every candidate chest and none qualifies" cooldown. For a carry that has
	 * never been accepted anywhere this is the earliest honest proof that no destination exists in
	 * range, so dispose of the carry right away instead of idling out the hold timeout - the
	 * fallback scan runs here, which is what keeps an item with no matching category from costing
	 * half a minute of standstill each cycle.
	 */
	@Inject(method = "enterCooldownAfterNoMatchingTargetFound", at = @At("RETURN"))
	private void cgp$onNoTargetCooldown(PathfinderMob body, CallbackInfo ci) {
		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		if (!(golem.level() instanceof net.minecraft.server.level.ServerLevel level))
			return;

		CarryWatch.onNoTargetFound(level, golem);
	}

	/** A pickup succeeded: start the carry clock and remember which copper chest it came from.
	 *
	 * <p>The container itself is the authoritative answer for a single copper chest (it *is* the
	 * block entity); {@code CgpTargets} is only the fallback, because a double chest's
	 * {@code CompoundContainer} has no position of its own. A give-up puts the stack back at this
	 * position, so getting it wrong means the item migrates between copper chests. */
	@Inject(method = "pickUpItems", at = @At("RETURN"))
	private void cgp$notePickup(PathfinderMob body, Container container, CallbackInfo ci) {
		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		if (golem.getMainHandItem().isEmpty())
			return;

		BlockPos origin = container instanceof ChestBlockEntity chest
			? chest.getBlockPos()
			: CgpTargets.lastOf(golem);
		CarryWatch.onPickup(golem, origin);
	}
}
