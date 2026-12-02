package dev.raya.cgp.command;

import java.util.Comparator;
import java.util.Map;
import java.util.Optional;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;

import dev.raya.cgp.CgpConfig;
import dev.raya.cgp.CgpMod;
import dev.raya.cgp.memory.ChestKey;
import dev.raya.cgp.memory.ChestMemory;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.memory.MemoryEntry;
import dev.raya.cgp.memory.PickupQueue;
import dev.raya.cgp.memory.PickupQueues;
import dev.raya.cgp.memory.QueueEntry;
import dev.raya.cgp.tidy.ContainerTidy;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

/**
 * {@code /cgp reload|info|toggle|tidy [radius]}, the operator side of the mod.
 *
 * <p>{@code tidy} exists because the automatic pass only ever reaches containers a golem walks up
 * to, which by definition excludes every chest the golems never touch - and those are exactly the
 * ones that pile up. One sweep fixes a base that is already messy; afterwards the golems keep their
 * own chests in shape.
 */
public final class CgpCommand {

	private static final String PREFIX = "[Copper Golem Sort] ";

	private CgpCommand() {
	}

	public static void register(RegisterCommandsEvent event) {
		event.getDispatcher().register(
			Commands.literal("cgp")
				.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				.then(Commands.literal("reload").executes(CgpCommand::reload))
				.then(Commands.literal("info").executes(CgpCommand::info))
				.then(Commands.literal("toggle").executes(CgpCommand::toggle))
				.then(Commands.literal("tidy")
					.executes(context -> tidy(context, 32))
					.then(Commands.argument("radius", IntegerArgumentType.integer(1, 64))
						.executes(context -> tidy(context, IntegerArgumentType.getInteger(context, "radius"))))));
	}

	private static int reload(CommandContext<CommandSourceStack> context) {
		CgpMod.reloadSimilarItems();
		ContainerTidy.clearPending();
		reply(context, "Configuration reloaded ("
			+ CgpMod.similarItems().groupCount() + " groups, "
			+ CgpMod.similarItems().coveredItemCount() + " items).");
		return 1;
	}

	private static int toggle(CommandContext<CommandSourceStack> context) {
		boolean next = !CgpConfig.ENABLED.get();
		CgpConfig.ENABLED.set(next);
		reply(context, "enabled = " + next);
		return 1;
	}

	private static int info(CommandContext<CommandSourceStack> context) {
		ServerPlayer player = context.getSource().getPlayer();
		if (player == null) {
			reply(context, "Run this in-game, next to a golem.");
			return 0;
		}

		Optional<CopperGolem> nearest = player.level()
			.getEntitiesOfClass(CopperGolem.class, player.getBoundingBox().inflate(10.0D))
			.stream()
			.min(Comparator.comparingDouble(golem -> golem.distanceToSqr(player)));

		if (nearest.isEmpty()) {
			reply(context, "No copper golem within 10 blocks.");
			return 0;
		}

		CopperGolem golem = nearest.get();
		ChestMemory memory = GolemMemoryStore.memoryOf(golem);
		PickupQueues queues = GolemMemoryStore.queuesOf(golem);

		if (memory.size() == 0 && queues.size() == 0) {
			reply(context, "That golem has no chest memory yet.");
			return 1;
		}

		long oldest = memory.asMap().values().stream()
			.mapToLong(MemoryEntry::lastSeenEpochMillis).min().orElse(0L);
		long newest = memory.asMap().values().stream()
			.mapToLong(MemoryEntry::lastSeenEpochMillis).max().orElse(0L);

		reply(context, String.format("%d known chest(s) - oldest %s, newest %s - %d pickup list(s)",
			memory.size(), ago(oldest), ago(newest), queues.size()));

		// The lists are the whole pickup rule, so seeing one is the only way to tell why a golem
		// took the stack it took. "resting" is the back-off of a stack that came back unplaced.
		if (CgpConfig.SIMILAR_DEBUG.get()) {
			long now = System.currentTimeMillis();
			for (Map.Entry<ChestKey, PickupQueue> entry : queues.asMap().entrySet()) {
				PickupQueue queue = entry.getValue();
				if (queue.isEmpty())
					continue;

				StringBuilder line = new StringBuilder("(")
					.append(entry.getKey().x()).append(',').append(entry.getKey().y())
					.append(',').append(entry.getKey().z()).append("): ");

				for (QueueEntry item : queue.entries()) {
					if (!line.toString().endsWith(": "))
						line.append(" -> ");
					line.append(shortName(item.item()));
					if (!item.isReady(now))
						line.append(" (resting)");
				}
				reply(context, line.toString());
			}
		}
		return 1;
	}

	private static String shortName(Item item) {
		Identifier id = BuiltInRegistries.ITEM.getKey(item);
		return id == null ? item.toString() : id.getPath();
	}

	private static int tidy(CommandContext<CommandSourceStack> context, int radius) {
		CommandSourceStack source = context.getSource();
		ServerLevel level = source.getLevel();

		reply(context, "Tidying containers within " + radius + " blocks...");
		ContainerTidy.tidyArea(level, net.minecraft.core.BlockPos.containing(source.getPosition()), radius,
			changed -> source.getServer().execute(() -> source.sendSuccess(
				() -> Component.literal(PREFIX + "Done: " + changed + " container(s) reorganised."), false)));
		return 1;
	}

	private static String ago(long epochMillis) {
		if (epochMillis <= 0L)
			return "never";
		long seconds = Math.max(0L, (System.currentTimeMillis() - epochMillis) / 1000L);
		if (seconds < 60)
			return seconds + "s ago";
		if (seconds < 3600)
			return (seconds / 60) + "m ago";
		return (seconds / 3600) + "h ago";
	}

	private static void reply(CommandContext<CommandSourceStack> context, String message) {
		context.getSource().sendSuccess(() -> Component.literal(PREFIX + message), false);
	}
}
