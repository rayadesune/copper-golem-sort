package dev.raya.cgp.memory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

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
 * Persists a golem's chest memory inside the entity itself, mirroring the Paper plugin's use of a
 * {@code PersistentDataContainer}: the memory survives a server restart and travels with the entity
 * (chunk reload, /data, etc.).
 */
public final class ChestMemoryCodec {

	private static final String ROOT = "cgp_memory";

	private ChestMemoryCodec() {
	}

	public static ChestMemory load(CopperGolem golem) {
		CustomData data = golem.get(DataComponents.CUSTOM_DATA);
		if (data == null)
			return new ChestMemory();

		CompoundTag root = data.copyTag();
		if (!root.contains(ROOT))
			return new ChestMemory();

		ListTag list = root.getListOrEmpty(ROOT);
		Map<ChestKey, MemoryEntry> entries = new LinkedHashMap<>();

		for (int i = 0; i < list.size(); i++) {
			CompoundTag tag = list.getCompoundOrEmpty(i);
			MemoryEntry entry = readEntry(tag);
			if (entry != null)
				entries.put(entry.key(), entry);
		}

		return ChestMemory.of(entries);
	}

	public static void save(CopperGolem golem, ChestMemory memory) {
		ListTag list = new ListTag();
		for (MemoryEntry entry : memory.asMap().values())
			list.add(writeEntry(entry));

		CustomData existing = golem.get(DataComponents.CUSTOM_DATA);
		CompoundTag tag = existing == null ? new CompoundTag() : existing.copyTag();

		if (list.isEmpty())
			tag.remove(ROOT);
		else
			tag.put(ROOT, list);

		golem.setComponent(DataComponents.CUSTOM_DATA, CustomData.of(tag));
	}

	private static CompoundTag writeEntry(MemoryEntry entry) {
		CompoundTag tag = new CompoundTag();
		tag.putString("dim", entry.key().dimension().toString());
		tag.putInt("x", entry.key().x());
		tag.putInt("y", entry.key().y());
		tag.putInt("z", entry.key().z());
		tag.putString("first", itemId(entry.firstItem()));
		tag.putBoolean("free", entry.hasFreeSlot());
		tag.putBoolean("copper", entry.copperChest());
		tag.putLong("seen", entry.lastSeenEpochMillis());

		ListTag items = new ListTag();
		for (Item item : entry.allItems()) {
			CompoundTag itemTag = new CompoundTag();
			itemTag.putString("id", itemId(item));
			items.add(itemTag);
		}
		tag.put("items", items);
		return tag;
	}

	private static MemoryEntry readEntry(CompoundTag tag) {
		Identifier dimension = parseOrNull(tag.getString("dim").orElse(""));
		if (dimension == null)
			return null;

		ChestKey key = new ChestKey(dimension, tag.getInt("x").orElse(0), tag.getInt("y").orElse(0), tag.getInt("z").orElse(0));
		Item first = itemFromId(tag.getString("first").orElse(""));

		Set<Item> all = new LinkedHashSet<>();
		ListTag items = tag.getListOrEmpty("items");
		for (int i = 0; i < items.size(); i++) {
			Item item = itemFromId(items.getCompoundOrEmpty(i).getString("id").orElse(""));
			if (item != Items.AIR)
				all.add(item);
		}

		return new MemoryEntry(key, first, all,
			tag.getBoolean("free").orElse(true),
			tag.getBoolean("copper").orElse(false),
			tag.getLong("seen").orElse(0L));
	}

	private static String itemId(Item item) {
		Identifier id = BuiltInRegistries.ITEM.getKey(item);
		return id == null ? "minecraft:air" : id.toString();
	}

	private static Item itemFromId(String value) {
		Identifier id = parseOrNull(value);
		if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
			CgpMod.LOGGER.debug("cgp memory: unknown item {}", value);
			return Items.AIR;
		}
		return BuiltInRegistries.ITEM.getValue(id);
	}

	private static Identifier parseOrNull(String value) {
		try {
			return Identifier.parse(value);
		} catch (Exception e) {
			return null;
		}
	}
}
