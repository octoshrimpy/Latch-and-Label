package com.latchandlabel.client.transfer;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/** A client-only item entity that arcs between the player and a chest, then vanishes. Purely visual. */
final class FlyingItem extends ItemEntity {
    private static final int FLIGHT_TICKS = 8;
    private static final double ARC_HEIGHT = 0.6;
    // Negative ids can't collide with server entities.
    private static int nextId = -1_000_000;

    private final Minecraft client;
    private final Vec3 chest;
    private final boolean toChest;
    private int flown;

    private FlyingItem(Minecraft client, ItemStack stack, Vec3 chest, boolean toChest, int delay) {
        super(client.level, chest.x, chest.y, chest.z, stack);
        this.client = client;
        this.chest = chest;
        this.toChest = toChest;
        this.flown = -delay;
    }

    static void spawn(Minecraft client, ItemStack stack, Vec3 chest, boolean toChest, int delay) {
        if (client.level == null) {
            return;
        }
        FlyingItem item = new FlyingItem(client, stack, chest, toChest, delay);
        item.setId(nextId--);
        Vec3 start = toChest ? item.playerPoint() : chest;
        item.setPos(start.x, start.y, start.z);
        item.setOldPosAndRot();
        client.level.addEntity(item);
    }

    private Vec3 playerPoint() {
        return client.player.position().add(0, 0.9, 0);
    }

    // No super.tick(): gravity, collision, merging and despawn don't apply to a visual.
    @Override
    public void tick() {
        if (client.player == null || ++flown > FLIGHT_TICKS) {
            discard();
            return;
        }
        double t = Math.max(0, flown) / (double) FLIGHT_TICKS;
        Vec3 from = toChest ? playerPoint() : chest;
        Vec3 to = toChest ? chest : playerPoint();
        Vec3 pos = from.lerp(to, t);
        setPos(pos.x, pos.y + Math.sin(Math.PI * t) * ARC_HEIGHT, pos.z);
    }
}
