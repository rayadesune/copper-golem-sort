package dev.raya.cgp.memory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
 * Persists one golem's pickup list in its own custom data, under a key of its own so this codec and
 * {@link ChestMemoryCodec} never have to know each other's layout.
 *
 * <p>The order numbers survive a restart, which is what keeps a golem from starting again at the
 * front of the list - the entries that had nowhere to go would otherwise all be retried in one burst
 * every time the server comes up.
 *
 * <p>Items are stored as plain ids and unknown ones are dropped on load: a removed datapack must not
 * make a golem's whole list unreadable.
 */
public final class PickupLedgerCodec {

	private static final String ROOT = "cgp_ledger";

	private PickupLedgerCodec() {
	}

	public static PickupLedger load(CopperGolem golem) {
		CustomData data = golem.get(DataComponents.CUSTOM_DATA);
		if (data == null)
			return new PickupLedger();

		CompoundTag root = data.copyTag();
		if (!root.contains(ROOT))
			return new PickupLedger();

		CompoundTag ledger = root.getCompoundOrEmpty(ROOT);

		ListTag items = ledger.getListOrEmpty("items");
		List<PickupLedger.Entry> entries = new ArrayList<>(items.size());
		for (int index = 0; index < items.size(); index++) {
			CompoundTag tag = items.getCompoundOrEmpty(index);
			Item item = itemFromId(tag.getString("id").orElse(""));
			ChestKey chest = chestOf(tag);
			if (item == Items.AIR || chest == null)
				continue;
			entries.add(new PickupLedger.Entry(item, chest, tag.getLong("order").orElse(0L),
				tag.getInt("failures").orElse(0)));
		}

		ListTag seen = ledger.getListOrEmpty("seen");
		Map<ChestKey, Long> seenAt = new HashMap<>(seen.size());
		for (int index = 0; index < seen.size(); index++) {
			CompoundTag tag = seen.getCompoundOrEmpty(index);
			ChestKey chest = chestOf(tag);
			if (chest != null)
				seenAt.put(chest, tag.getLong("at").orElse(0L));
		}

		return PickupLedger.of(entries, seenAt);
	}

	public static void save(CopperGolem golem, PickupLedger ledger) {
		ListTag items = new ListTag();
		for (PickupLedger.Entry entry : ledger.entries()) {
			CompoundTag tag = chestTag(entry.chest());
			tag.putString("id", itemId(entry.item()));
			tag.putLong("order", entry.order());
			tag.putInt("failures", entry.failures());
			items.add(tag);
		}

		ListTag seen = new ListTag();
		ledger.seenAt().forEach((chest, at) -> {
			CompoundTag tag = chestTag(chest);
			tag.putLong("at", at);
			seen.add(tag);
		});

		CustomData existing = golem.get(DataComponents.CUSTOM_DATA);
		CompoundTag root = existing == null ? new CompoundTag() : existing.copyTag();

		if (items.isEmpty() && seen.isEmpty()) {
			root.remove(ROOT);
		} else {
			CompoundTag tag = new CompoundTag();
			tag.put("items", items);
			tag.put("seen", seen);
			root.put(ROOT, tag);
		}

		golem.setComponent(DataComponents.CUSTOM_DATA, CustomData.of(root));
	}

	private static CompoundTag chestTag(ChestKey chest) {
		CompoundTag tag = new CompoundTag();
		tag.putString("dim", chest.dimension().toString());
		tag.putInt("x", chest.x());
		tag.putInt("y", chest.y());
		tag.putInt("z", chest.z());
		return tag;
	}

	private static ChestKey chestOf(CompoundTag tag) {
		Identifier dimension = Identifier.tryParse(tag.getString("dim").orElse(""));
		if (dimension == null)
			return null;
		return new ChestKey(dimension, tag.getInt("x").orElse(0), tag.getInt("y").orElse(0),
			tag.getInt("z").orElse(0));
	}

	private static String itemId(Item item) {
		Identifier id = BuiltInRegistries.ITEM.getKey(item);
		return id == null ? "minecraft:air" : id.toString();
	}

	private static Item itemFromId(String value) {
		Identifier id = Identifier.tryParse(value);
		if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
			CgpMod.LOGGER.debug("cgp ledger: unknown item {}", value);
			return Items.AIR;
		}
		return BuiltInRegistries.ITEM.getValue(id);
	}
}
