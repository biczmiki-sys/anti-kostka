package com.example.client;

import com.example.AntiKostka;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import org.lwjgl.glfw.GLFW;

public class AntiKostkaClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		KeyMapping.Category category = KeyMapping.Category.register(AntiKostka.id("main"));
		KeyMapping save = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.anti-kostka.save", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, category));
		KeyMapping restore = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.anti-kostka.restore", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_R, category));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (save.consumeClick()) {
				InventoryLayout.save(client);
			}
			while (restore.consumeClick()) {
				InventoryLayout.restore(client);
			}
		});
	}
}
