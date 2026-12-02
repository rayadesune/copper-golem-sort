package dev.raya.cgp.memory;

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
 * Persists the pickup lists in the golem's own custom data, under their own key so this codec and
 * {@link ChestMemoryCodec} never have to know each other's layout.
 *
 * <p>The rest periods matter across a restart: without them a golem reloaded in the middle of a
 * saturated base would start again at the front of every list and re-carry every homeless stack
 * once more.
 */
public final class PickupQueueCodec {

	private static final String ROOT = "cgp_queue";

	private PickupQueueCodec() {
	}

	public static PickupQueues load(CopperGolem golem) {
		CustomData data = golem.get(DataComponents.CUSTOM_DATA);
		if (data == null)
			return new PickupQueues();

		CompoundTag root = data.copyTag();
		if (!root.contains(ROOT))
			return new PickupQueues();

		Map<ChestKey, PickupQueue> queues = new LinkedHashMap<>();
		ListTag list = root.getListOrEmpty(ROOT);

		for (int i = 0; i < list.size(); i++) {
			CompoundTag tag = list.getCompoundOrEmpty(i);
			Identifier dimension = parseOrNull(tag.getString("dim").orElse(""));
			if (dimension == null)
				continue;

			ChestKey key = new ChestKey(dimension,
				tag.getInt("x").orElse(0),
				tag.getInt("y").orElse(0),
				tag.getInt("z").orElse(0));

			ListTag items = tag.getListOrEmpty("items");
			List<QueueEntry> entries = new java.util.ArrayList<>(items.size());
			for (int j = 0; j < items.size(); j++) {
				CompoundTag itemTag = items.getCompoundOrEmpty(j);
				Item item = itemFromId(itemTag.getString("id").orElse(""));
				if (item == Items.AIR)
					continue;
				entries.add(new QueueEntry(item,
					itemTag.getLong("notBefore").orElse(0L),
					itemTag.getInt("failures").orElse(0)));
			}

			queues.put(key, PickupQueue.of(entries, tag.getLong("touched").orElse(0L)));
		}

		return PickupQueues.of(queues);
	}

	public static void save(CopperGolem golem, PickupQueues queues) {
		ListTag list = new ListTag();

		for (Map.Entry<ChestKey, PickupQueue> queue : queues.asMap().entrySet()) {
			ChestKey key = queue.getKey();
			CompoundTag tag = new CompoundTag();
			tag.putString("dim", key.dimension().toString());
			tag.putInt("x", key.x());
			tag.putInt("y", key.y());
			tag.putInt("z", key.z());
			tag.putLong("touched", queue.getValue().lastTouchedEpochMillis());

			ListTag items = new ListTag();
			for (QueueEntry entry : queue.getValue().entries()) {
				CompoundTag itemTag = new CompoundTag();
				itemTag.putString("id", itemId(entry.item()));
				itemTag.putLong("notBefore", entry.notBeforeEpochMillis());
				itemTag.putInt("failures", entry.failures());
				items.add(itemTag);
			}
			tag.put("items", items);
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
		Identifier id = parseOrNull(value);
		if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
			CgpMod.LOGGER.debug("cgp queue: unknown item {}", value);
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
