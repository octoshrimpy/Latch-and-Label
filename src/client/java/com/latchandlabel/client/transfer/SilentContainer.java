package com.latchandlabel.client.transfer;

import com.latchandlabel.client.find.ContainerObserver;
import com.latchandlabel.client.model.ChestKey;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * The one container a bot (alt-punch move, sort, dump) has open without a screen. Whatever left or
 * entered the player inventory while it was open is shown flying between the player and the chest.
 */
public final class SilentContainer {
    private static ChestKey target;
    private static List<ItemStack> before = List.of();

    private SilentContainer() {
    }

    /** Chest being opened or held open, or null. */
    public static ChestKey target() {
        return target;
    }

    /** Call right before the interaction that opens {@code chest}. */
    public static void expect(Minecraft client, ChestKey chest) {
        target = chest;
        before = totals(client.player.getInventory());
    }

    public static boolean isOpen(Minecraft client) {
        return client.player.containerMenu != client.player.inventoryMenu;
    }

    /** Closes without touching screens, so chat or the pause menu stay up while a bot works. */
    public static void close(Minecraft client) {
        if (target != null && client != null && client.player != null && isOpen(client)) {
            client.player.connection.send(new ServerboundContainerClosePacket(client.player.containerMenu.containerId));
            client.player.containerMenu = client.player.inventoryMenu;
            ContainerObserver.onContainerClosed();
            animate(client, target);
        }
        target = null;
    }

    private static void animate(Minecraft client, ChestKey chest) {
        Vec3 top = Vec3.atCenterOf(chest.pos()).add(0, 0.6, 0);
        List<ItemStack> after = totals(client.player.getInventory());
        int delay = fly(client, before, after, top, true, 0);
        fly(client, after, before, top, false, delay);
    }

    /** One flying stack per item kind that {@code from} has more of than {@code to}. */
    private static int fly(Minecraft client, List<ItemStack> from, List<ItemStack> to,
                           Vec3 chestTop, boolean toChest, int delay) {
        for (ItemStack stack : from) {
            int moved = stack.getCount() - to.stream()
                    .filter(other -> ItemStack.isSameItemSameComponents(stack, other))
                    .mapToInt(ItemStack::getCount).sum();
            if (moved > 0) {
                FlyingItem.spawn(client, stack.copyWithCount(Math.min(moved, stack.getMaxStackSize())),
                        chestTop, toChest, delay);
                delay += 2;
            }
        }
        return delay;
    }

    /** Inventory contents merged by item and components. */
    private static List<ItemStack> totals(Inventory inventory) {
        List<ItemStack> totals = new ArrayList<>();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            totals.stream()
                    .filter(total -> ItemStack.isSameItemSameComponents(total, stack))
                    .findFirst()
                    .ifPresentOrElse(total -> total.grow(stack.getCount()), () -> totals.add(stack.copy()));
        }
        return totals;
    }
}
