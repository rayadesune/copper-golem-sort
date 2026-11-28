package dev.raya.cgp.memory;

import java.util.LinkedHashMap;
import java.util.Map;

import dev.raya.cgp.CgpMod;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

/**
 * Persists the give-up marks next to the chest memory, in the same entity custom data but under its
 * own key so the two codecs never have to know about each other's layout.
 */
public final class UnplaceableCodec {

	private static final String ROOT = "cgp_unplaceable";

	private UnplaceableCodec() {
	}

	public static UnplaceableRegistry load(CopperGolem golem) {
		CustomData data = golem.get(DataComponents.CUSTOM_DATA);
		if (data == null)
			return new UnplaceableRegistry();

		CompoundTag root = data.copyTag();
		if (!root.contains(ROOT))
			return new UnplaceableRegistry();

		ListTag list = root.getListOrEmpty(ROOT);
		Map<Item, UnplaceableEntry> entries = new LinkedHashMap<>();

		for (int i = 0; i < list.size(); i++) {
			CompoundTag tag = list.getCompoundOrEmpty(i);
			Item item = itemFromId(tag.getString("id").orElse(""));
			if (item == Items.AIR)
				continue;
			entries.put(item, new UnplaceableEntry(item,
				tag.getLong("at").orElse(0L),
				tag.getInt("attempts").orElse(1)));
		}

		return UnplaceableRegistry.of(entries);
	}

	public static void save(CopperGolem golem, UnplaceableRegistry registry) {
		ListTag list = new ListTag();
		for (UnplaceableEntry entry : registry.asMap().values()) {
			CompoundTag tag = new CompoundTag();
			tag.putString("id", itemId(entry.item()));
			tag.putLong("at", entry.markedAtEpochMillis());
			tag.putInt("attempts", entry.attempts());
			list.add(tag);
		}

		CustomData existing = golem.get(DataComponents.CUSTOM_DATA);
		CompoundTag tag = existing == null ? new CompoundTag() : existing.copyTag();

		if (list.isEmpty())
			tag.remove(ROOT);
		else
			tag.put(ROOT, list);

		golem.setComponent(DataComponents.CUSTOM_DATA, CustomData.of(tag));
	}

	private static String itemId(Item item) {
		Identifier id = BuiltInRegistries.ITEM.getKey(item);
		return id == null ? "minecraft:air" : id.toString();
	}

	private static Item itemFromId(String value) {
		try {
			Identifier id = Identifier.parse(value);
			return BuiltInRegistries.ITEM.containsKey(id) ? BuiltInRegistries.ITEM.getValue(id) : Items.AIR;
		} catch (Exception e) {
			CgpMod.LOGGER.debug("cgp unplaceable: unknown item {}", value);
			return Items.AIR;
		}
	}
}
