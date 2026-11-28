package dev.raya.cgp;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;

/**
 * "Similar items" matching, ported from the Paper plugin.
 *
 * <p>Vanilla only accepts a chest that is empty or already holds the exact same item, so a wool
 * chest holding red and white wool rejects cyan wool. This supplies the extra "same category"
 * rule on top: any two items that share a configured group match.
 *
 * <p>Groups are read from {@code data/cgp/similar_items.json}; an entry prefixed with {@code #} is
 * an item tag resolved against the live registry, anything else is a concrete item id. Resolution
 * happens once at load, producing an {@code Item -> group ids} index so a decision is a couple of
 * small int-array comparisons.
 */
public final class SimilarItems {

	private static final SimilarItems DISABLED = new SimilarItems(false, true, false, Map.of(), new String[0]);

	private final boolean enabled;
	private final boolean requireEmptySlot;
	private final boolean debug;
	private final Map<Item, int[]> groupsByItem;
	private final String[] groupNames;

	private SimilarItems(boolean enabled, boolean requireEmptySlot, boolean debug,
		Map<Item, int[]> groupsByItem, String[] groupNames) {
		this.enabled = enabled;
		this.requireEmptySlot = requireEmptySlot;
		this.debug = debug;
		this.groupsByItem = groupsByItem;
		this.groupNames = groupNames;
	}

	public static SimilarItems disabled() {
		return DISABLED;
	}

	public boolean enabled() {
		return enabled;
	}

	public boolean requireEmptySlot() {
		return requireEmptySlot;
	}

	public boolean debug() {
		return debug;
	}

	public int groupCount() {
		return groupNames.length;
	}

	public int coveredItemCount() {
		return groupsByItem.size();
	}

	public String[] groupNamesOf(Item item) {
		int[] ids = groupsByItem.get(item);
		if (ids == null)
			return new String[0];

		String[] names = new String[ids.length];
		for (int i = 0; i < ids.length; i++)
			names[i] = ids[i] < groupNames.length ? groupNames[ids[i]] : "?";
		return names;
	}

	/**
	 * Lowest group id the item belongs to, or {@link Integer#MAX_VALUE} when it is in none. Used as
	 * the primary sort key so a tidied chest reads in config order; ungrouped items sink to the end
	 * rather than to the front, which is what makes the ordering worth looking at.
	 */
	public int firstGroupIndex(Item item) {
		int[] ids = groupsByItem.get(item);
		return ids == null || ids.length == 0 ? Integer.MAX_VALUE : ids[0];
	}

	/** True when any item in {@code present} shares a group with {@code item}. */
	public boolean sharesGroupWithAny(Item item, Iterable<Item> present) {
		if (!enabled)
			return false;

		int[] mine = groupsByItem.get(item);
		if (mine == null || mine.length == 0)
			return false;

		for (Item other : present) {
			int[] theirs = groupsByItem.get(other);
			if (theirs == null)
				continue;
			for (int x : mine) {
				for (int y : theirs) {
					if (x == y)
						return true;
				}
			}
		}
		return false;
	}

	/** True when both stacks are non-empty and their items share at least one group. */
	public boolean shareGroup(ItemStack a, ItemStack b) {
		if (!enabled || a.isEmpty() || b.isEmpty())
			return false;

		int[] ga = groupsByItem.get(a.getItem());
		int[] gb = groupsByItem.get(b.getItem());
		if (ga == null || gb == null)
			return false;

		for (int x : ga) {
			for (int y : gb) {
				if (x == y)
					return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------
	// Loading
	// ------------------------------------------------------------------

	public static SimilarItems load(Logger logger) {
		boolean enabled = CgpConfig.SIMILAR_ENABLED.get();
		boolean requireEmptySlot = CgpConfig.SIMILAR_REQUIRE_EMPTY_SLOT.get();
		boolean debug = CgpConfig.SIMILAR_DEBUG.get();

		JsonArray rawGroups = readGroups(logger);
		if (rawGroups == null)
			return DISABLED;

		Map<Item, List<Integer>> builder = new HashMap<>();
		List<String> names = new ArrayList<>();
		int failedItems = 0;

		for (JsonElement element : rawGroups) {
			if (!element.isJsonObject())
				continue;

			JsonObject group = element.getAsJsonObject();
			String name = group.has("name") ? group.get("name").getAsString() : "group-" + names.size();
			JsonArray items = group.has("items") ? group.getAsJsonArray("items") : null;
			if (items == null || items.isEmpty())
				continue;

			int id = names.size();
			Set<Item> resolved = new LinkedHashSet<>();

			for (JsonElement itemElement : items) {
				String token = itemElement.getAsString().trim();
				if (token.isEmpty())
					continue;
				failedItems += resolveToken(token, resolved, logger) ? 0 : 1;
			}

			if (resolved.isEmpty())
				continue;

			names.add(name);
			for (Item item : resolved)
				builder.computeIfAbsent(item, k -> new ArrayList<>()).add(id);
		}

		Map<Item, int[]> index = new HashMap<>(builder.size() * 2);
		for (Map.Entry<Item, List<Integer>> entry : builder.entrySet()) {
			List<Integer> ids = entry.getValue();
			int[] arr = new int[ids.size()];
			for (int i = 0; i < arr.length; i++)
				arr[i] = ids.get(i);
			index.put(entry.getKey(), arr);
		}

		SimilarItems result = new SimilarItems(enabled, requireEmptySlot, debug, index, names.toArray(new String[0]));
		logger.info("similar-items: {} groups covering {} items{}",
			result.groupCount(), result.coveredItemCount(),
			failedItems > 0 ? " (" + failedItems + " unresolved entries)" : "");
		return result;
	}

	private static JsonArray readGroups(Logger logger) {
		Identifier location = Identifier.fromNamespaceAndPath("cgp", "similar_items.json");
		String path = "/data/" + location.getNamespace() + "/" + location.getPath();

		try (InputStream stream = SimilarItems.class.getResourceAsStream(path)) {
			if (stream == null) {
				logger.warn("similar-items: {} is missing from the jar, feature disabled", path);
				return null;
			}
			JsonElement root = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
			if (!root.isJsonObject() || !root.getAsJsonObject().has("groups")) {
				logger.warn("similar-items: {} has no 'groups' array", path);
				return null;
			}
			return root.getAsJsonObject().getAsJsonArray("groups");
		} catch (Exception e) {
			logger.error("similar-items: failed to read {}", path, e);
			return null;
		}
	}

	private static boolean resolveToken(String token, Set<Item> out, Logger logger) {
		if (token.startsWith("#")) {
			Identifier id = parseOrNull(token.substring(1));
			if (id == null)
				return false;

			TagKey<Item> tag = TagKey.create(Registries.ITEM, id);
			int before = out.size();
			for (Holder<Item> holder : BuiltInRegistries.ITEM.getTagOrEmpty(tag))
				out.add(holder.value());

			if (out.size() == before) {
				logger.debug("similar-items: tag {} is empty or unknown", id);
				return false;
			}
			return true;
		}

		Identifier id = parseOrNull(token);
		if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
			logger.debug("similar-items: unknown item {}", token);
			return false;
		}
		out.add(BuiltInRegistries.ITEM.getValue(id));
		return true;
	}

	/** {@code Identifier.parse} throws on malformed input, which for config data is just "unknown". */
	private static Identifier parseOrNull(String value) {
		try {
			return Identifier.parse(value);
		} catch (Exception e) {
			return null;
		}
	}
}
