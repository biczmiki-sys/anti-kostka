package com.example.client;

import com.example.AntiKostka;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

/** Zapisuje układ ekwipunku i odtwarza go, przekładając przedmioty, które gracz ma przy sobie. */
final class InventoryLayout {
	// Numery slotów w InventoryMenu: 5-8 zbroja, 9-35 plecak, 36-44 hotbar, 45 druga ręka.
	private static final int FIRST = 5;
	private static final int FIRST_MAIN = 9;
	private static final int FIRST_HOTBAR = 36;
	private static final int OFFHAND = 45;
	/** Numer drugiej ręki dla ClickType.SWAP. */
	private static final int OFFHAND_BUTTON = 40;

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("anti-kostka.json");

	private InventoryLayout() {
	}

	static void save(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null) {
			return;
		}
		DynamicOps<JsonElement> ops = player.registryAccess().createSerializationContext(JsonOps.INSTANCE);
		JsonObject json = new JsonObject();
		for (int slot = FIRST; slot <= OFFHAND; slot++) {
			ItemStack stack = player.inventoryMenu.getSlot(slot).getItem();
			if (stack.isEmpty()) {
				continue;
			}
			String key = Integer.toString(slot);
			ItemStack.CODEC.encodeStart(ops, stack)
					.resultOrPartial(error -> AntiKostka.LOGGER.warn("Nie zapisano slotu {}: {}", key, error))
					.ifPresent(element -> json.add(key, element));
		}
		try {
			Files.writeString(FILE, json.toString(), StandardCharsets.UTF_8);
			message(player, "message.anti-kostka.saved");
		} catch (IOException e) {
			AntiKostka.LOGGER.error("Nie udało się zapisać {}", FILE, e);
			message(player, "message.anti-kostka.save_failed");
		}
	}

	static void restore(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null || client.gameMode == null || player.isSpectator()) {
			return;
		}
		// Tylko własny ekwipunek i pusty kursor, inaczej kliknięcia trafiłyby w złe miejsce.
		if (player.containerMenu != player.inventoryMenu || !player.inventoryMenu.getCarried().isEmpty()) {
			return;
		}
		if (!Files.exists(FILE)) {
			message(player, "message.anti-kostka.nothing_saved");
			return;
		}
		Map<Integer, ItemStack> wanted;
		try {
			wanted = load(player);
		} catch (IOException | RuntimeException e) {
			AntiKostka.LOGGER.error("Nie udało się odczytać {}", FILE, e);
			message(player, "message.anti-kostka.load_failed");
			return;
		}

		Set<Integer> done = new HashSet<>();
		// Najpierw blokujemy to, co już leży dobrze.
		wanted.forEach((slot, stack) -> {
			if (ItemStack.isSameItemSameComponents(item(player, slot), stack)) {
				done.add(slot);
			}
		});
		// Potem identyczne przedmioty, a na końcu podobne (np. z inną wytrzymałością).
		arrange(client, wanted, done, ItemStack::isSameItemSameComponents);
		arrange(client, wanted, done, InventoryLayout::isSimilar);

		int missing = wanted.size() - done.size();
		if (missing == 0) {
			message(player, "message.anti-kostka.restored");
		} else {
			message(player, "message.anti-kostka.restored_partly", missing);
		}
	}

	private static Map<Integer, ItemStack> load(LocalPlayer player) throws IOException {
		DynamicOps<JsonElement> ops = player.registryAccess().createSerializationContext(JsonOps.INSTANCE);
		JsonObject json = JsonParser.parseString(Files.readString(FILE, StandardCharsets.UTF_8)).getAsJsonObject();
		Map<Integer, ItemStack> wanted = new HashMap<>();
		for (int slot = FIRST; slot <= OFFHAND; slot++) {
			JsonElement element = json.get(Integer.toString(slot));
			if (element == null) {
				continue;
			}
			int target = slot;
			ItemStack.CODEC.parse(ops, element)
					.resultOrPartial(error -> AntiKostka.LOGGER.warn("Nie odczytano slotu {}: {}", target, error))
					.ifPresent(stack -> wanted.put(target, stack));
		}
		return wanted;
	}

	private static void arrange(Minecraft client, Map<Integer, ItemStack> wanted, Set<Integer> done,
			BiPredicate<ItemStack, ItemStack> matches) {
		LocalPlayer player = client.player;
		for (int target = FIRST; target <= OFFHAND; target++) {
			ItemStack stack = wanted.get(target);
			if (stack == null || done.contains(target)) {
				continue;
			}
			if (matches.test(item(player, target), stack)) {
				done.add(target);
				continue;
			}
			// Z pasujących stosów bierzemy największy.
			int source = -1;
			for (int slot = FIRST; slot <= OFFHAND; slot++) {
				if (slot != target && !done.contains(slot) && matches.test(item(player, slot), stack)
						&& (source < 0 || item(player, slot).getCount() > item(player, source).getCount())) {
					source = slot;
				}
			}
			if (source < 0) {
				continue;
			}
			move(client, source, target);
			if (matches.test(item(player, target), stack)) {
				done.add(target);
			}
		}
	}

	/** Przenosi przedmiot ze slotu source do target; to, co leżało w target, trafia zwykle do source. */
	private static void move(Minecraft client, int source, int target) {
		LocalPlayer player = client.player;
		if (source < FIRST_MAIN) {
			// Zdejmowanie zbroi: do slotu zbroi nie da się odłożyć dowolnego przedmiotu.
			if (!item(player, target).isEmpty()) {
				int empty = findEmpty(player);
				if (empty < 0) {
					return;
				}
				swap(client, target, empty);
			}
			click(client, source, 0, ClickType.PICKUP);
			click(client, target, 0, ClickType.PICKUP);
			// Jeśli slot docelowy nie przyjął przedmiotu, odkładamy go z powrotem.
			if (!player.inventoryMenu.getCarried().isEmpty()) {
				click(client, source, 0, ClickType.PICKUP);
			}
			return;
		}
		swap(client, source, target);
	}

	/** Zamienia zawartość dwóch slotów; source nie może być slotem zbroi. */
	private static void swap(Minecraft client, int source, int target) {
		if (isSwapButton(source)) {
			click(client, target, button(source), ClickType.SWAP);
		} else if (isSwapButton(target)) {
			click(client, source, button(target), ClickType.SWAP);
		} else {
			// Żaden slot nie jest na hotbarze, więc używamy pierwszego slotu hotbara jako pośrednika.
			click(client, source, 0, ClickType.SWAP);
			click(client, target, 0, ClickType.SWAP);
			click(client, source, 0, ClickType.SWAP);
		}
	}

	private static boolean isSwapButton(int slot) {
		return slot >= FIRST_HOTBAR;
	}

	private static int button(int slot) {
		return slot == OFFHAND ? OFFHAND_BUTTON : slot - FIRST_HOTBAR;
	}

	private static int findEmpty(LocalPlayer player) {
		for (int slot = FIRST_MAIN; slot < OFFHAND; slot++) {
			if (item(player, slot).isEmpty()) {
				return slot;
			}
		}
		return -1;
	}

	private static boolean isSimilar(ItemStack actual, ItemStack saved) {
		// Nazwa i rodzaj mikstury muszą się zgadzać, żeby nie pomylić np. dwóch różnych mikstur.
		return ItemStack.isSameItem(actual, saved)
				&& Objects.equals(actual.get(DataComponents.CUSTOM_NAME), saved.get(DataComponents.CUSTOM_NAME))
				&& Objects.equals(actual.get(DataComponents.POTION_CONTENTS), saved.get(DataComponents.POTION_CONTENTS));
	}

	private static ItemStack item(LocalPlayer player, int slot) {
		return player.inventoryMenu.getSlot(slot).getItem();
	}

	private static void click(Minecraft client, int slot, int button, ClickType type) {
		client.gameMode.handleInventoryMouseClick(client.player.inventoryMenu.containerId, slot, button, type, client.player);
	}

	private static void message(LocalPlayer player, String key, Object... args) {
		player.displayClientMessage(Component.translatable(key, args), true);
	}
}
