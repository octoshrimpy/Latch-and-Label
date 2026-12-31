package com.latchandlabel.client.dump;

import com.latchandlabel.client.McCompat;
import com.latchandlabel.client.transfer.SilentContainer;
import com.latchandlabel.client.LatchLabelClientState;
import com.latchandlabel.client.find.ContainerObserver;
import com.latchandlabel.client.model.ChestKey;
import com.latchandlabel.client.ui.ContainerTagButtonManager;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class DumpService {

    private static final int OPEN_TIMEOUT_TICKS = 20;

    private record DumpTarget(ChestKey key, String categoryId) {}

    private static final Deque<DumpTarget> dumpQueue = new ArrayDeque<>();
    private static boolean active = false;
    private static boolean autoCloseNext = false;
    private static boolean awaiting = false;
    private static int cooldownTicks = 0;
    private static int openTimeoutTicks = 0;
    private static long openRequestedMs = 0L;
    private static int containersVisited = 0;
    private static DumpTarget currentTarget = null;

    private DumpService() {
    }

    public static void start(Minecraft client) {
        if (client.level == null || client.player == null) {
            return;
        }

        // Collect categories present in player inventory
        Set<String> inventoryCategories = collectInventoryCategories(client.player);
        if (inventoryCategories.isEmpty()) {
            if (client.player != null) {
                client.player.sendOverlayMessage(Component.translatable("latchlabel.dump.no_matching_items"));
            }
            return;
        }

        // Collect tagged containers whose category matches inventory categories
        Map<ChestKey, String> allTags = LatchLabelClientState.tagStore().snapshotTags();
        Player player = client.player;

        stop(client);

        // Filter and sort by distance
        allTags.entrySet().stream()
                .filter(entry -> entry.getKey().dimensionId().equals(McCompat.dimensionId(client.level)))
                .filter(entry -> inventoryCategories.contains(entry.getValue()))
                .filter(entry -> DumpSettings.queueMode() || isWithinRange(player, entry.getKey()))
                .sorted(Comparator.comparingDouble(entry -> distanceSq(player, entry.getKey())))
                .forEach(entry -> dumpQueue.add(new DumpTarget(entry.getKey(), entry.getValue())));

        if (dumpQueue.isEmpty()) {
            if (client.player != null) {
                client.player.sendOverlayMessage(Component.translatable("latchlabel.dump.no_containers_in_range"));
            }
            return;
        }

        active = true;
        if (client.player != null) {
            client.player.sendOverlayMessage(Component.translatable("latchlabel.dump.starting", dumpQueue.size()));
        }
    }

    public static void onClientTick(Minecraft client) {
        if (!active) {
            return;
        }
        if (client.player == null || client.level == null) {
            stop(client);
            return;
        }

        if (autoCloseNext) {
            SilentContainer.close(client);
            autoCloseNext = false;
            currentTarget = null;
            cooldownTicks = 2;
            return;
        }

        if (cooldownTicks > 0) {
            cooldownTicks--;
            return;
        }

        // Waiting on a container we interacted with: move once its contents arrive, or give up.
        if (awaiting) {
            if (SilentContainer.isOpen(client) && ContainerObserver.lastContentsSyncMs() > openRequestedMs) {
                int moved = ContainerTagButtonManager.moveMatchingFromPlayerToStorage(
                        client, client.player.containerMenu, currentTarget.categoryId());
                if (moved > 0) {
                    containersVisited++;
                }
                autoCloseNext = true;
                awaiting = false;
            } else if (--openTimeoutTicks <= 0) {
                autoCloseNext = true;
                awaiting = false;
            }
            return;
        }

        // Don't process while a screen is open, or another bot holds a container
        if (McCompat.getScreen(client) != null || SilentContainer.target() != null) {
            return;
        }

        if (dumpQueue.isEmpty()) {
            if (client.player != null) {
                client.player.sendOverlayMessage(Component.translatable("latchlabel.dump.done", containersVisited));
            }
            stop(client);
            return;
        }

        Player player = client.player;

        if (DumpSettings.queueMode()) {
            // In queue mode: look for the first container in reach; skip out-of-reach ones back to end
            int queueSize = dumpQueue.size();
            DumpTarget next = null;
            int checked = 0;
            while (!dumpQueue.isEmpty() && checked < queueSize) {
                DumpTarget candidate = dumpQueue.poll();
                checked++;
                if (!candidate.key().dimensionId().equals(McCompat.dimensionId(client.level))) {
                    continue; // discard dimension mismatches
                }
                if (isWithinRange(player, candidate.key())) {
                    next = candidate;
                    break;
                }
                dumpQueue.add(candidate); // put back at end
            }
            if (next == null) {
                // Nothing in reach yet; show waiting message every so often
                return;
            }
            openContainer(client, next);
        } else {
            // Reach-only mode: poll and discard anything not in reach
            DumpTarget next = null;
            while (!dumpQueue.isEmpty()) {
                DumpTarget candidate = dumpQueue.poll();
                if (!candidate.key().dimensionId().equals(McCompat.dimensionId(client.level))) {
                    continue;
                }
                if (isWithinRange(player, candidate.key())) {
                    next = candidate;
                    break;
                }
            }
            if (next == null) {
                if (client.player != null) {
                    client.player.sendOverlayMessage(Component.translatable("latchlabel.dump.done", containersVisited));
                }
                stop(client);
                return;
            }
            openContainer(client, next);
        }
    }

    private static void openContainer(Minecraft client, DumpTarget target) {
        currentTarget = target;
        BlockPos pos = target.key().pos();
        BlockHitResult hitResult = new BlockHitResult(
                Vec3.atCenterOf(pos),
                Direction.UP,
                pos,
                false
        );
        SilentContainer.expect(client, target.key());
        openRequestedMs = System.currentTimeMillis();
        openTimeoutTicks = OPEN_TIMEOUT_TICKS;
        client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hitResult);
        awaiting = true;
        cooldownTicks = 2;
    }

    private static void stop(Minecraft client) {
        SilentContainer.close(client);
        active = false;
        dumpQueue.clear();
        autoCloseNext = false;
        awaiting = false;
        cooldownTicks = 0;
        containersVisited = 0;
        currentTarget = null;
    }

    private static Set<String> collectInventoryCategories(Player player) {
        Set<String> categories = new HashSet<>();
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            LatchLabelClientState.itemCategoryMappingService()
                    .categoryIdFor(stack)
                    .ifPresent(categories::add);
        }
        return categories;
    }

    private static boolean isWithinRange(Player player, ChestKey key) {
        BlockPos pos = key.pos();
        double range = DumpSettings.dumpRange();
        return player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= range * range;
    }

    private static double distanceSq(Player player, ChestKey key) {
        BlockPos pos = key.pos();
        return player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }
}
