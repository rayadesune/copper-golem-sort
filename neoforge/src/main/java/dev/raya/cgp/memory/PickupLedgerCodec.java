package dev.raya.cgp.memory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * Persists one golem's pickup worklist in its own custom data, under a key of its own so this codec
 * and {@link ChestMemoryCodec} never have to know each other's layout.
 *
 * <p>Layout (v2): one entry per sheet, each sheet owning its chest, its entries in order, when it
 * was last looked into, and whether the rotation still owes it a visit. Plus the rotation pointer
 * and how many turns of the current round are still owed. All three have to survive a restart -
 * without them every golem would start again at the front of the first sheet and retry every failed
 * stack in one burst.
 *
 * <p>The older flat layout (one big list of entries plus a "seen" table) is still read: it is
 * grouped by chest into sheets and the rotation starts at the first one. A golem that has been
 * running since 1.8.0 keeps working instead of forgetting what it learned.
 *
 * <p>Items are stored as plain ids and unknown ones are dropped on load: a removed datapack must not
 * make a golem's whole worklist unreadable.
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
		if (ledger.contains("sheets"))
			return loadSheets(ledger);
		return loadFlat(ledger);
	}

	// --- v2 -----------------------------------------------------------------------------------

	private static PickupLedger loadSheets(CompoundTag ledger) {
		ListTag list = ledger.getListOrEmpty("sheets");
		Map<ChestKey, PickupLedger.Sheet> sheets = new LinkedHashMap<>(list.size());

		for (int index = 0; index < list.size(); index++) {
			CompoundTag tag = list.getCompoundOrEmpty(index);
			ChestKey chest = chestOf(tag);
			if (chest == null || sheets.containsKey(chest))
				continue;

			PickupLedger.Sheet sheet = new PickupLedger.Sheet();
			sheet.seenAt = tag.getLong("seen_at").orElse(0L);
			sheet.needsRefresh = tag.getBoolean("refresh").orElse(true);

			ListTag items = tag.getListOrEmpty("items");
			for (int itemIndex = 0; itemIndex < items.size(); itemIndex++) {
				CompoundTag itemTag = items.getCompoundOrEmpty(itemIndex);
				Item item = itemFromId(itemTag.getString("id").orElse(""));
				if (item == Items.AIR)
					continue;
				sheet.entries.add(new PickupLedger.Entry(item, chest,
					itemTag.getLong("order").orElse(0L), itemTag.getInt("failures").orElse(0)));
			}

			sheet.entries.sort(ORDER);
			sheets.put(chest, sheet);
		}

		ChestKey active = chestOf(ledger.getCompoundOrEmpty("active"));
		if (active == null || !sheets.containsKey(active))
			active = sheets.isEmpty() ? null : sheets.keySet().iterator().next();

		return PickupLedger.of(sheets, active, ledger.getInt("pending").orElse(0));
	}

	// --- v1 -----------------------------------------------------------------------------------

	/**
	 * The 1.8.0 layout: every entry in one list, each already naming its chest. Grouping by chest
	 * recovers the sheets; the rotation restarts at the first chest and each sheet is marked for a
	 * fresh look, which is the safe assumption for state written before rotations existed.
	 */
	private static PickupLedger loadFlat(CompoundTag ledger) {
		Map<ChestKey, Long> seenAt = new LinkedHashMap<>();
		ListTag seen = ledger.getListOrEmpty("seen");
		for (int index = 0; index < seen.size(); index++) {
			CompoundTag tag = seen.getCompoundOrEmpty(index);
			ChestKey chest = chestOf(tag);
			if (chest != null)
				seenAt.put(chest, tag.getLong("at").orElse(0L));
		}

		Map<ChestKey, PickupLedger.Sheet> sheets = new LinkedHashMap<>();
		ListTag items = ledger.getListOrEmpty("items");
		for (int index = 0; index < items.size(); index++) {
			CompoundTag tag = items.getCompoundOrEmpty(index);
			Item item = itemFromId(tag.getString("id").orElse(""));
			ChestKey chest = chestOf(tag);
			if (item == Items.AIR || chest == null)
				continue;

			PickupLedger.Sheet sheet = sheets.computeIfAbsent(chest, key -> new PickupLedger.Sheet());
			if (sheet.entries.isEmpty())
				sheet.seenAt = seenAt.getOrDefault(chest, 0L);
			sheet.entries.add(new PickupLedger.Entry(item, chest,
				tag.getLong("order").orElse(0L), tag.getInt("failures").orElse(0)));
		}

		// A chest that had been seen but holds nothing any more still deserves a sheet: the rotation
		// should walk to it once and confirm it is empty.
		for (Map.Entry<ChestKey, Long> entry : seenAt.entrySet()) {
			PickupLedger.Sheet sheet = sheets.computeIfAbsent(entry.getKey(), key -> new PickupLedger.Sheet());
			if (sheet.seenAt == 0L)
				sheet.seenAt = entry.getValue();
		}

		sheets.values().forEach(sheet -> {
			sheet.entries.sort(ORDER);
			sheet.needsRefresh = true;
		});

		ChestKey active = sheets.isEmpty() ? null : sheets.keySet().iterator().next();
		return PickupLedger.of(sheets, active, 0);
	}

	// --- writing ------------------------------------------------------------------------------

	public static void save(CopperGolem golem, PickupLedger ledger) {
		List<PickupLedger.SheetView> views = ledger.sheetViews();

		ListTag sheets = new ListTag();
		for (PickupLedger.SheetView view : views) {
			CompoundTag tag = chestTag(view.chest());
			tag.putLong("seen_at", view.seenAt());
			tag.putBoolean("refresh", view.needsRefresh());

			ListTag items = new ListTag();
			for (PickupLedger.Entry entry : view.entries()) {
				CompoundTag itemTag = new CompoundTag();
				itemTag.putString("id", itemId(entry.item()));
				itemTag.putLong("order", entry.order());
				itemTag.putInt("failures", entry.failures());
				items.add(itemTag);
			}
			tag.put("items", items);
			sheets.add(tag);
		}

		CustomData existing = golem.get(DataComponents.CUSTOM_DATA);
		CompoundTag root = existing == null ? new CompoundTag() : existing.copyTag();

		if (sheets.isEmpty() && ledger.active() == null) {
			root.remove(ROOT);
		} else {
			CompoundTag tag = new CompoundTag();
			tag.put("sheets", sheets);
			if (ledger.active() != null)
				tag.put("active", chestTag(ledger.active()));
			tag.putInt("pending", ledger.pending());
			root.put(ROOT, tag);
		}

		golem.setComponent(DataComponents.CUSTOM_DATA, CustomData.of(root));
	}

	private static final java.util.Comparator<PickupLedger.Entry> ORDER =
		java.util.Comparator.comparingLong(PickupLedger.Entry::order)
			.thenComparing(entry -> entry.item().toString())
			.thenComparing(entry -> entry.chest().toString());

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
