package dev.raya.cgp;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * One-to-one with the original Paper plugin's {@code config.yml} scalar options. The 78
 * "similar items" groups are not here - they live in {@code data/cgp/similar_items.json}
 * because a TOML file with nearly 200 list entries is unusable.
 */
public final class CgpConfig {

	public static final ModConfigSpec SPEC;

	public static final ModConfigSpec.BooleanValue ENABLED;

	public static final ModConfigSpec.BooleanValue GOSSIP_ENABLED;
	public static final ModConfigSpec.DoubleValue GOSSIP_RADIUS;
	public static final ModConfigSpec.IntValue GOSSIP_INTERVAL_TICKS;

	public static final ModConfigSpec.IntValue MEMORY_MAX_ENTRIES;
	public static final ModConfigSpec.IntValue MEMORY_TTL_SECONDS;

	public static final ModConfigSpec.IntValue UNPLACEABLE_TTL_SECONDS;
	public static final ModConfigSpec.BooleanValue FALLBACK_TO_ANY_CONTAINER;
	public static final ModConfigSpec.IntValue HOLD_TIMEOUT_TICKS;

	public static final ModConfigSpec.BooleanValue TIDY_ENABLED;
	public static final ModConfigSpec.BooleanValue TIDY_MERGE;
	public static final ModConfigSpec.BooleanValue TIDY_SORT;
	public static final ModConfigSpec.IntValue TIDY_DELAY_TICKS;
	public static final ModConfigSpec.BooleanValue TIDY_SKIP_VIEWED;
	public static final ModConfigSpec.BooleanValue TIDY_DEBUG;

	public static final ModConfigSpec.BooleanValue SIMILAR_ENABLED;
	public static final ModConfigSpec.BooleanValue SIMILAR_REQUIRE_EMPTY_SLOT;
	public static final ModConfigSpec.BooleanValue SIMILAR_DEBUG;

	public static final ModConfigSpec.BooleanValue DEMOTE_BLOCKED;
	public static final ModConfigSpec.BooleanValue SKIP_STUCK_CHESTS;

	static {
		ModConfigSpec.Builder b = new ModConfigSpec.Builder();

		ENABLED = b.comment("Master switch. false restores vanilla golem behaviour without uninstalling.")
			.define("enabled", true);

		b.push("gossip");
		GOSSIP_ENABLED = b.comment("Let nearby golems exchange what they learned about chests.")
			.define("enabled", true);
		GOSSIP_RADIUS = b.comment("How far apart two golems can be and still swap memory, in blocks.")
			.defineInRange("radius", 12.0D, 0.0D, 64.0D);
		GOSSIP_INTERVAL_TICKS = b.comment("Ticks between gossip passes.")
			.defineInRange("interval-ticks", 30, 1, 1200);
		b.pop();

		b.push("memory");
		MEMORY_MAX_ENTRIES = b.comment("Upper bound on remembered chests per golem. Must exceed the number of "
				+ "chests in range, otherwise the golem visits chests it has already forgotten. The base this "
				+ "was tuned on has 51.")
			.defineInRange("max-entries-per-golem", 128, 1, 512);
		MEMORY_TTL_SECONDS = b.comment("Forget a chest after this long without visiting it.")
			.defineInRange("entry-ttl-seconds", 1800, 30, 86400);
		b.pop();

		b.push("give-up");
		UNPLACEABLE_TTL_SECONDS = b.comment("How long an item with nowhere to go stays marked as unplaceable.")
			.defineInRange("unplaceable-ttl-seconds", 20, 1, 600);
		FALLBACK_TO_ANY_CONTAINER = b.comment("When no chest accepts the item, try any nearby container second.")
			.define("fallback-to-any-container", true);
		HOLD_TIMEOUT_TICKS = b.comment("Ticks a golem may hold an undeliverable item before dropping it.")
			.defineInRange("hold-timeout-ticks", 600, 20, 24000);
		b.pop();

		b.push("tidy");
		TIDY_ENABLED = b.comment("Tidy the target container after a deposit.")
			.define("enabled", true);
		TIDY_MERGE = b.comment("Merge partial stacks of the same item (4x16 -> 1x64).")
			.define("merge", true);
		TIDY_SORT = b.comment("Sort merged slots by similar-items group so the same category sits together.")
			.define("sort", true);
		TIDY_DELAY_TICKS = b.comment("Wait this many ticks after the deposit before tidying, so vanilla finishes inserting.")
			.defineInRange("delay-ticks", 40, 0, 200);
		TIDY_SKIP_VIEWED = b.comment("Skip containers a player currently has open. Do not disable.")
			.define("skip-viewed", true);
		TIDY_DEBUG = b.comment("Log the slot-count change for every tidy pass.")
			.define("debug", false);
		b.pop();

		b.push("similar-items");
		SIMILAR_ENABLED = b.comment("Accept an item when the chest already holds another item of the same category.")
			.define("enabled", true);
		SIMILAR_REQUIRE_EMPTY_SLOT = b.comment("The target chest must still have a free slot. Strongly recommended.")
			.define("require-empty-slot", true);
		SIMILAR_DEBUG = b.comment("Log every same-category decision.")
			.define("debug", false);
		b.pop();

		DEMOTE_BLOCKED = b.comment("Order a copper chest at pickup time: deliverable stacks in front, stacks with "
				+ "nowhere to go behind them. This is the only pickup rule - with it off the chest keeps "
				+ "whatever order it has and a stuck front stack is retried on every pass.")
			.define("demote-blocked", true);
		SKIP_STUCK_CHESTS = b.comment("Do not walk to a copper chest whose every stack is known to have nowhere "
				+ "to go. Such a trip can only end in picking a stuck stack up, timing out and putting it back; "
				+ "skipping the chest lets the golem serve the others first. The give-up mark still expires, so "
				+ "the chest is re-probed on the back-off schedule in case a destination appeared since.")
			.define("skip-stuck-chests", true);

		SPEC = b.build();
	}

	private CgpConfig() {
	}
}
