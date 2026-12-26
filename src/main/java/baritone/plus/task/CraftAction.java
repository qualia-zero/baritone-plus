package baritone.plus.task;

import baritone.api.IBaritone;
import baritone.plus.BaritonePlusClient;
import baritone.plus.config.BaritonePlusConfig;
import baritone.plus.util.AutoCrafter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.world.inventory.ContainerInput;

import java.util.ArrayList;
import java.util.List;

public class CraftAction implements Action {

    private enum Phase {
        VERIFY,
        CLEAR_INPUTS,
        PLACE_SLOT,
        WAIT_RESULT,
        TAKE_RESULT
    }

    private record SlotPlacement(String item, int slot) {}

    private final String item;
    private final int amount;
    private boolean hasLogged = false;

    private Phase phase = Phase.VERIFY;
    private int clearSlot = 1;
    private List<SlotPlacement> placements = List.of();
    private int placementIndex = 0;

    public CraftAction(String item, int amount) {
        this(item, amount, false);
    }

    CraftAction(String item, int amount, boolean silent) {
        this.item = item;
        this.amount = amount;
        this.hasLogged = silent;
    }

    @Override
    public void execute(Minecraft client, IBaritone baritone) {
        if (client.player == null || client.player.containerMenu == null) {
            BaritonePlusClient.TASK_MANAGER.failTask();
            return;
        }

        boolean is2x2Recipe = item.equals("planks") || item.endsWith("_planks")
                || item.equals("crafting_table") || item.equals("stick") || item.equals("flint_and_steel");
        boolean isCraftingScreen = AutoCrafter.isCraftingScreenOpen(client);

        if (!is2x2Recipe && !isCraftingScreen) {
            AutoCrafter.log(client, "§cError: Crafting screen not open (required for 3x3 recipes)!");
            BaritonePlusClient.TASK_MANAGER.failTask();
            return;
        }

        if (is2x2Recipe && !isCraftingScreen && !(client.gui.screen() instanceof InventoryScreen)) {
            this.hasLogged = true;
            client.gui.setScreen(new InventoryScreen(client.player));
            BaritonePlusClient.TASK_MANAGER.prependAction(this);
            BaritonePlusClient.TASK_MANAGER.setTickDelay(6);
            return;
        }

        int pace = Math.max(2, BaritonePlusConfig.get().container.clickDelayTicks);
        int gridSize = isCraftingScreen ? 9 : 4;
        int searchStart = isCraftingScreen ? 10 : 9;
        int searchEnd = isCraftingScreen ? 46 : 45;
        int syncId = client.player.containerMenu.containerId;
        boolean isTool = isToolItem(item);

        switch (phase) {
            case VERIFY -> {
                String missingItem = findMissingMaterial(client);
                if (missingItem != null) {
                    BaritonePlusClient.TASK_MANAGER.replanCurrentTask(client, "missing " + missingItem);
                    return;
                }
                placements = buildPlacements(isCraftingScreen);
                if (placements.isEmpty()) {
                    AutoCrafter.log(client, "§cError: Unsupported recipe for " + item);
                    BaritonePlusClient.TASK_MANAGER.failTask();
                    return;
                }
                hasLogged = true;
                clearSlot = 1;
                placementIndex = 0;
                phase = Phase.CLEAR_INPUTS;
                BaritonePlusClient.TASK_MANAGER.prependAction(this);
                BaritonePlusClient.TASK_MANAGER.setTickDelay(1);
            }
            case CLEAR_INPUTS -> {
                while (clearSlot <= gridSize
                        && client.player.containerMenu.getSlot(clearSlot).getItem().isEmpty()) {
                    clearSlot++;
                }
                if (clearSlot <= gridSize) {
                    AutoCrafter.clickSlot(client, syncId, clearSlot, 0, ContainerInput.QUICK_MOVE);
                    clearSlot++;
                    BaritonePlusClient.TASK_MANAGER.prependAction(this);
                    BaritonePlusClient.TASK_MANAGER.setTickDelay(pace);
                } else {
                    phase = Phase.PLACE_SLOT;
                    BaritonePlusClient.TASK_MANAGER.prependAction(this);
                    BaritonePlusClient.TASK_MANAGER.setTickDelay(pace);
                }
            }
            case PLACE_SLOT -> {
                if (placementIndex < placements.size()) {
                    SlotPlacement p = placements.get(placementIndex);
                    if (!AutoCrafter.moveItemToSlot(client, p.item(), searchStart, searchEnd, p.slot())) {
                        clearGrid(client, syncId, gridSize);
                        BaritonePlusClient.TASK_MANAGER.replanCurrentTask(client, "missing " + p.item());
                        return;
                    }
                    placementIndex++;
                    BaritonePlusClient.TASK_MANAGER.prependAction(this);
                    BaritonePlusClient.TASK_MANAGER.setTickDelay(pace);
                } else {
                    phase = Phase.WAIT_RESULT;
                    BaritonePlusClient.TASK_MANAGER.prependAction(this);
                    BaritonePlusClient.TASK_MANAGER.setTickDelay(pace);
                }
            }
            case WAIT_RESULT -> {
                if (!client.player.containerMenu.getSlot(0).hasItem()) {
                    clearGrid(client, syncId, gridSize);
                    AutoCrafter.log(client, "§cError: No crafting result produced for " + item);
                    BaritonePlusClient.TASK_MANAGER.failTask();
                    return;
                }
                phase = Phase.TAKE_RESULT;
                BaritonePlusClient.TASK_MANAGER.prependAction(this);
                BaritonePlusClient.TASK_MANAGER.setTickDelay(1);
            }
            case TAKE_RESULT -> {
                AutoCrafter.takeResult(client, 0);

                int yieldPerCraft = (item.equals("planks") || item.endsWith("_planks") || item.equals("stick")) ? 4 : 1;
                int remaining = amount - yieldPerCraft;

                if (remaining > 0) {
                    BaritonePlusClient.TASK_MANAGER.prependAction(new CraftAction(item, remaining, true));
                    BaritonePlusClient.TASK_MANAGER.setTickDelay(Math.max(4, pace + 2));
                } else if (isTool || item.equals("flint_and_steel")) {
                    BaritonePlusClient.TASK_MANAGER.prependAction(new EnsureHotbarAction(item, isCraftingScreen));
                    BaritonePlusClient.TASK_MANAGER.setTickDelay(5);
                }
            }
        }
    }

    private void clearGrid(Minecraft client, int syncId, int gridSize) {
        if (client.player == null || client.player.containerMenu == null) return;
        for (int s = 1; s <= gridSize; s++) {
            if (!client.player.containerMenu.getSlot(s).getItem().isEmpty()) {
                AutoCrafter.clickSlot(client, syncId, s, 0, ContainerInput.QUICK_MOVE);
            }
        }
    }

    private String findMissingMaterial(Minecraft client) {
        if (item.equals("planks")) {
            return AutoCrafter.getItemCount(client, "log") < 1 ? "log" : null;
        }
        if (item.endsWith("_planks")) {
            String requiredLog = AutoCrafter.getLogForPlanks(item);
            return AutoCrafter.getItemCount(client, requiredLog) < 1 ? requiredLog : null;
        }
        if (item.equals("crafting_table")) {
            return AutoCrafter.getItemCount(client, "planks") < 4 ? "planks" : null;
        }
        if (item.equals("stick")) {
            return AutoCrafter.getItemCount(client, "planks") < 2 ? "planks" : null;
        }
        if (isToolItem(item)) {
            String material = getToolMaterial(item);
            int materialCount = getToolMaterialCount(item);
            int stickCount = item.endsWith("_sword") ? 1 : 2;
            if (AutoCrafter.getItemCount(client, material) < materialCount) {
                return material + " (" + materialCount + "x required)";
            }
            if (AutoCrafter.getItemCount(client, "stick") < stickCount) {
                return "stick (" + stickCount + "x required)";
            }
            return null;
        }
        if (item.equals("furnace")) {
            return AutoCrafter.getItemCount(client, "cobblestone") < 8 ? "cobblestone (8x required)" : null;
        }
        if (item.equals("flint_and_steel")) {
            if (AutoCrafter.getItemCount(client, "iron_ingot") < 1) return "iron_ingot";
            if (AutoCrafter.getItemCount(client, "flint") < 1) return "flint";
        }
        return null;
    }

    private List<SlotPlacement> buildPlacements(boolean isCraftingScreen) {
        List<SlotPlacement> list = new ArrayList<>();
        if (item.equals("planks")) {
            list.add(new SlotPlacement("log", 1));
        } else if (item.endsWith("_planks")) {
            list.add(new SlotPlacement(AutoCrafter.getLogForPlanks(item), 1));
        } else if (item.equals("crafting_table")) {
            int[] slots = isCraftingScreen ? new int[]{1, 2, 4, 5} : new int[]{1, 2, 3, 4};
            for (int s : slots) list.add(new SlotPlacement("planks", s));
        } else if (item.equals("stick")) {
            int[] slots = isCraftingScreen ? new int[]{2, 5} : new int[]{1, 3};
            for (int s : slots) list.add(new SlotPlacement("planks", s));
        } else if (isToolItem(item)) {
            String material = getToolMaterial(item);
            int[] materialSlots = new int[0];
            int[] stickSlots = new int[0];
            if (item.endsWith("_pickaxe")) {
                materialSlots = new int[]{1, 2, 3};
                stickSlots = new int[]{5, 8};
            } else if (item.endsWith("_axe")) {
                materialSlots = new int[]{1, 2, 4};
                stickSlots = new int[]{5, 8};
            } else if (item.endsWith("_shovel")) {
                materialSlots = new int[]{2};
                stickSlots = new int[]{5, 8};
            } else if (item.endsWith("_hoe")) {
                materialSlots = new int[]{1, 2};
                stickSlots = new int[]{5, 8};
            } else if (item.endsWith("_sword")) {
                materialSlots = new int[]{2, 5};
                stickSlots = new int[]{8};
            }
            for (int s : materialSlots) list.add(new SlotPlacement(material, s));
            for (int s : stickSlots) list.add(new SlotPlacement("stick", s));
        } else if (item.equals("furnace")) {
            for (int s : new int[]{1, 2, 3, 4, 6, 7, 8, 9}) {
                list.add(new SlotPlacement("cobblestone", s));
            }
        } else if (item.equals("flint_and_steel")) {
            list.add(new SlotPlacement("iron_ingot", 1));
            list.add(new SlotPlacement("flint", isCraftingScreen ? 5 : 4));
        }
        return list;
    }

    private static boolean isToolItem(String item) {
        return item.endsWith("_pickaxe") || item.endsWith("_axe")
                || item.endsWith("_shovel") || item.endsWith("_hoe") || item.endsWith("_sword");
    }

    private static String getToolMaterial(String item) {
        if (item.startsWith("wooden_")) return "planks";
        if (item.startsWith("stone_")) return "cobblestone";
        if (item.startsWith("iron_")) return "iron_ingot";
        if (item.startsWith("diamond_")) return "diamond";
        return "";
    }

    private static int getToolMaterialCount(String item) {
        if (item.endsWith("_pickaxe") || item.endsWith("_axe")) return 3;
        if (item.endsWith("_shovel")) return 1;
        return 2; // hoe, sword
    }

    @Override
    public String getDescription() {
        return "Crafting " + amount + "x " + item;
    }

    @Override
    public boolean shouldLog() {
        return !hasLogged;
    }
}
