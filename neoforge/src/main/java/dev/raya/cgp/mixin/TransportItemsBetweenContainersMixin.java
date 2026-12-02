package dev.raya.cgp.mixin;

import java.util.Set;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.CgpHandler;
import dev.raya.cgp.CgpTargets;
import dev.raya.cgp.gossip.CarryWatch;
import dev.raya.cgp.gossip.ReturnTrip;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.tidy.ContainerTidy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.level.ServerLevel;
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
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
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
 *       records what each chest holds. While a give-up is walking its load back, this is also the
 *       filter that leaves exactly one chest standing - the one the load came from.</li>
 *   <li>{@code addItemsToContainer} - the only observable deposit outcome (did the stack actually
 *       move). Nothing in Paper exposed this; it is what decides "tidy afterwards" versus "mark the
 *       item as having nowhere to go".</li>
 *   <li>{@code pickUpItems} - both ends of a pickup: choose which slot to take (vanilla would take
 *       the first non-empty one), and remember where the carried stack came from so a give-up can
 *       carry it back.</li>
 * </ul>
 *
 * The injections only ever turn a "no" into a "yes", drop a candidate vanilla would have walked to,
 * or record what happened - anything the mod does not care about keeps vanilla behaviour exactly.
 */
@Mixin(TransportItemsBetweenContainers.class)
public abstract class TransportItemsBetweenContainersMixin {

	/** The chest the behaviour is currently walking to. Shadowed so the walk back can keep it
	 * valid: a copper chest is a pickup point, not a destination, so vanilla would throw the
	 * target away on the very next tick and the golem would never take a step. */
	@Shadow
	private TransportItemsBetweenContainers.TransportItemTarget target;

	/** Handed from the pickup's HEAD inject to the static redirect: a redirect handler cannot
	 * receive the mob itself. Server thread only, cleared when the pickup returns. */
	private static final ThreadLocal<CopperGolem> PICKING = new ThreadLocal<>();

	/** Hand count at the start of a deposit. The merge branch mutates the hand stack in place, so
	 * the pre-deposit count cannot be recovered after the fact. */
	private static final ThreadLocal<Integer> HAND_BEFORE = new ThreadLocal<>();

	/**
	 * Keeps the walk back alive.
	 *
	 * <p>Vanilla's {@code hasValidTarget} asks {@code isWantedBlock}, and for a golem carrying
	 * something that predicate is "chest or trapped chest" - a copper chest is its pickup point, not
	 * a destination it would ever choose. So the target this fork hands over would be dropped on the
	 * next tick, {@code updateInvalidTarget} would re-scan instead of walking, and the golem would
	 * stand there. Answering "yes" while the trip is pending is all it takes; the chest still has to
	 * exist, and the trip is abandoned if the walk does not happen.
	 */
	@Inject(method = "hasValidTarget", at = @At("RETURN"), cancellable = true)
	private void cgp$keepWalkBackTarget(Level level, PathfinderMob body,
		CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		if (this.target == null || !ReturnTrip.isTarget(golem, this.target.pos()))
			return;

		if (!this.target.blockEntity().equals(level.getBlockEntity(this.target.pos())))
			return;

		cir.setReturnValue(true);
	}

	@Inject(method = "matchesLeavingItemsRequirement", at = @At("RETURN"), cancellable = true)
	private static void cgp$acceptSameCategory(PathfinderMob body, Container container,
		CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		// Walking a load back to the chest it came from: the chest holds a category, not necessarily
		// this item, so vanilla's "empty or exact match" test would refuse it at the door.
		if (ReturnTrip.isTarget(golem, CgpTargets.posOf(container))) {
			cir.setReturnValue(true);
			return;
		}

		if (CgpHandler.acceptsDeposit(golem, container))
			cir.setReturnValue(true);
	}

	@Inject(method = "isTargetValidToPick", at = @At("RETURN"), cancellable = true)
	private void cgp$rememberAndFilter(PathfinderMob body, Level level, BlockEntity blockEntity,
		Set<GlobalPos> visitedPositions, Set<GlobalPos> unreachablePositions, AABB searchArea,
		CallbackInfoReturnable<TransportItemsBetweenContainers.TransportItemTarget> cir) {

		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		TransportItemsBetweenContainers.TransportItemTarget target = cir.getReturnValue();
		BlockPos candidate = blockEntity.getBlockPos();

		// Walking a load back: exactly one chest is a legal destination, and it has to be offered
		// even though vanilla already visited it (which is why it returned null here). Everything
		// else is dropped, so the walk cannot be diverted into another chest on the way.
		if (ReturnTrip.isReturning(golem)) {
			if (!ReturnTrip.isTarget(golem, candidate)
				|| unreachablePositions.contains(new GlobalPos(level.dimension(), candidate))) {
				cir.setReturnValue(null);
				return;
			}

			if (target == null) {
				target = TransportItemsBetweenContainers.TransportItemTarget
					.tryCreatePossibleTarget(blockEntity, level);
				if (target == null)
					return;
				cir.setReturnValue(target);
			}

			// No worthVisiting filter and no memory observation: this is not a deposit decision, and
			// a copper chest is never a destination anyway.
			CgpTargets.rememberContainer(target.container(), target.pos());
			return;
		}

		if (target == null)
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
	 * golem.
	 *
	 * <p>Fewer items on hand afterwards means the chest took the load - that is when a tidy pass is
	 * queued (vanilla drops at most 16 per trip into the frontmost slot, so four trips leave four
	 * fragments behind). An unchanged count means the chest refused: the item is marked as
	 * unplaceable so the golem stops carrying it around and, by gossip, so do its neighbours.
	 *
	 * <p>The count has to be taken at HEAD. The merge branch adds to an existing stack by calling
	 * {@code setCount} on the hand stack itself, so reading the hand after the method has run gives
	 * the reduced count on both sides - and a perfectly good merge then looked like a refusal.
	 */
	@Inject(method = "addItemsToContainer", at = @At("HEAD"))
	private static void cgp$noteCountBeforeDeposit(PathfinderMob body, Container container,
		CallbackInfoReturnable<ItemStack> cir) {
		HAND_BEFORE.set(body.getMainHandItem().getCount());
	}

	@Inject(method = "addItemsToContainer", at = @At("RETURN"))
	private static void cgp$noteDeposit(PathfinderMob body, Container container,
		CallbackInfoReturnable<ItemStack> cir) {
		Integer before = HAND_BEFORE.get();
		HAND_BEFORE.remove();

		if (!CgpConfig.ENABLED.get() || before == null || before <= 0)
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		// Identity, not the per-golem hint: a double chest's container is the only thing that says
		// which chest this really was, and it is the same instance the target was built from.
		BlockPos pos = CgpTargets.posOf(container);
		boolean returning = ReturnTrip.isTarget(golem, pos);

		ItemStack after = cir.getReturnValue();
		if (after.getCount() < before) {
			if (returning) {
				// The load is back where it came from. The give-up mark stays - this was a return,
				// not a delivery, and clearing it would send the golem straight back for the stack.
				ReturnTrip.landed(golem);
				return;
			}

			ItemStack hand = golem.getMainHandItem();
			if (!hand.isEmpty())
				CgpHandler.clearUnplaceable(golem, hand.getItem());

			if (pos != null)
				ContainerTidy.schedule(golem.level(), pos);
		} else {
			// Arrived and refused: the acceptance that authorised the walk is stale, so drop the
			// carry back to the soft deadline (Paper's noteDepositRejected) and stop carrying it.
			CarryWatch.targetRejected(golem);

			if (returning) {
				if (golem.level() instanceof ServerLevel level)
					ReturnTrip.refused(level, golem, System.currentTimeMillis());
				return;
			}

			ItemStack hand = golem.getMainHandItem();
			if (!hand.isEmpty())
				CgpHandler.markUnplaceable(golem, hand.getItem());
		}
	}

	/**
	 * The pickup rule, applied where it actually decides something: vanilla's
	 * {@code pickupItemFromContainer} always walks to the first non-empty slot, so the choice is
	 * replaced here instead of being coaxed out of the chest by reordering its contents.
	 *
	 * <p>Choosing the slot has a real advantage over reordering: the chest is not written to at
	 * all, so its owner keeps the order they left it in, a player with the chest open sees no
	 * flicker, and there is no second place that has to agree about what "stuck" means.
	 * {@code CgpHandler.slotToPickUp} answers with a deliverable stack when there is one, the
	 * first untried stack when there is not, and -1 when every stack has already failed, in which
	 * case nothing is taken and the chest is left alone until a mark expires.
	 *
	 * <p>The mob is handed over through {@link #PICKING} because a {@code @Redirect} handler only
	 * receives the redirected method's own arguments - unlike {@code @Inject}, it cannot capture
	 * the enclosing method's. Both happen on the server thread, and the value is cleared as soon
	 * as the pickup returns.
	 */
	@Inject(method = "pickUpItems", at = @At("HEAD"))
	private void cgp$rememberPicker(PathfinderMob body, Container container, CallbackInfo ci) {
		if (CgpConfig.ENABLED.get() && body instanceof CopperGolem golem)
			PICKING.set(golem);
		else
			PICKING.remove();
	}

	@Redirect(method = "pickUpItems",
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/entity/ai/behavior/TransportItemsBetweenContainers;pickupItemFromContainer(Lnet/minecraft/world/Container;)Lnet/minecraft/world/item/ItemStack;"))
	private static ItemStack cgp$pickFromChosenSlot(Container container) {
		CopperGolem golem = PICKING.get();
		if (golem == null)
			return pickupFirstNonEmpty(container);

		BlockPos pos = CgpTargets.posOf(container);
		if (pos == null)
			pos = container instanceof ChestBlockEntity chest ? chest.getBlockPos()
				: CgpTargets.lastOf(golem);
		if (pos == null)
			return pickupFirstNonEmpty(container);

		int slot = CgpHandler.slotToPickUp(golem, container, ChestKey.of(golem.level(), pos),
			System.currentTimeMillis());
		if (slot < 0)
			return ItemStack.EMPTY;

		return container.removeItem(slot, Math.min(16, container.getItem(slot).getCount()));
	}

	/** Vanilla's own rule, kept for the cases this fork has no opinion about (other mobs, mods
	 * that reuse the behaviour, a delivery that arrived without a recorded position). */
	private static ItemStack pickupFirstNonEmpty(Container container) {
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			ItemStack stack = container.getItem(slot);
			if (!stack.isEmpty())
				return container.removeItem(slot, Math.min(16, stack.getCount()));
		}
		return ItemStack.EMPTY;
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

		// A give-up just started the walk back, and vanilla has only this moment put the behaviour
		// on a seven-second cooldown - which would keep it standing still instead of walking.
		if (ReturnTrip.isReturning(golem))
			ReturnTrip.releaseCooldown(golem);
	}

	/** A pickup succeeded: start the carry clock and remember which copper chest it came from.
	 *
	 * <p>The container instance decides it: {@code CgpTargets.posOf} is exact even for a double
	 * chest (whose {@code CompoundContainer} has no position of its own), the block entity answers
	 * for a single copper chest, and the per-golem hint is the last resort. A give-up walks the
	 * stack back to this position, so getting it wrong means the item migrates between chests. */
	@Inject(method = "pickUpItems", at = @At("RETURN"))
	private void cgp$notePickup(PathfinderMob body, Container container, CallbackInfo ci) {
		PICKING.remove();

		if (!CgpConfig.ENABLED.get())
			return;

		if (!(body instanceof CopperGolem golem))
			return;

		if (golem.getMainHandItem().isEmpty())
			return;

		BlockPos origin = CgpTargets.posOf(container);
		if (origin == null)
			origin = container instanceof ChestBlockEntity chest ? chest.getBlockPos()
				: CgpTargets.lastOf(golem);
		CarryWatch.onPickup(golem, origin);
	}
}
