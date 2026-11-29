package dev.raya.cgp;

import dev.raya.cgp.command.CgpCommand;
import dev.raya.cgp.gossip.GossipTask;
import dev.raya.cgp.memory.GolemMemoryStore;
import dev.raya.cgp.tidy.ContainerTidy;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copper golem sorting: persistent chest memory, memory sharing between golems, same-category
 * deposits, post-deposit tidying, and copper-chest pickup ordering. Ported from the Paper plugin of
 * the same name.
 */
@Mod(CgpMod.MOD_ID)
public class CgpMod {

	public static final String MOD_ID = "cgp";
	public static final Logger LOGGER = LoggerFactory.getLogger("CopperGolemSort");

	private static volatile SimilarItems similarItems = SimilarItems.disabled();

	public CgpMod(IEventBus modBus, ModContainer container) {
		// Own file with a hard 8 MB x 3 budget. latest.log has no cap, and this module's per-chest
		// skip log once produced 170 MB in a single morning.
		ModLog.init(FMLPaths.GAMEDIR.get().resolve("logs").toFile(), "cgp", 8L << 20, 2);

		container.registerConfig(ModConfig.Type.LOCAL, CgpConfig.SPEC);
		NeoForge.EVENT_BUS.addListener(CgpMod::onServerAboutToStart);
		NeoForge.EVENT_BUS.addListener(CgpMod::onServerTick);
		NeoForge.EVENT_BUS.addListener(CgpCommand::register);
	}

	private static int flushCounter;

	/**
	 * Everything time-based runs from here: NeoForge has no scheduler, so the delayed tidy pass, the
	 * tidy sweep and the gossip/interaction sweep are all driven by the server tick.
	 */
	private static void onServerTick(ServerTickEvent.Post event) {
		ContainerTidy.tick(event.getServer());
		GossipTask.tick(event.getServer());

		// Gossip flushes on its own interval; this is the safety net for memory written by the
		// mixins when gossip is switched off entirely.
		if (++flushCounter % 20 == 0)
			GolemMemoryStore.flushDirty();
	}

	/** Item tags are only bound once the server is coming up, so this cannot run any earlier. */
	private static void onServerAboutToStart(ServerAboutToStartEvent event) {
		reloadSimilarItems();
	}

	public static void reloadSimilarItems() {
		similarItems = SimilarItems.load(LOGGER);
	}

	public static SimilarItems similarItems() {
		return similarItems;
	}
}
