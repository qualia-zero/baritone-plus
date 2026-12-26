package baritone.plus.task;

import baritone.api.IBaritone;
import baritone.plus.BaritonePlusClient;
import baritone.plus.config.BaritonePlusConfig;
import baritone.plus.util.AutoCrafter;
import net.minecraft.client.Minecraft;

public class SmeltAction implements Action {

    private final String item;
    private final int amount;
    private final String fuel;
    private final int fuelAmount;

    private int remainingItems;
    private int remainingFuel;
    private boolean hasLogged = false;

    public SmeltAction(String item, int amount, String fuel, int fuelAmount) {
        this.item = item;
        this.amount = amount;
        this.fuel = fuel;
        this.fuelAmount = fuelAmount;
        this.remainingItems = amount;
        this.remainingFuel = fuelAmount;
    }

    @Override
    public void execute(Minecraft client, IBaritone baritone) {
        if (!AutoCrafter.isFurnaceScreenOpen(client)) {
            AutoCrafter.log(client, "§cError: Furnace screen not open!");
            BaritonePlusClient.TASK_MANAGER.failTask();
            return;
        }
        hasLogged = true;

        int pace = Math.max(2, BaritonePlusConfig.get().container.clickDelayTicks);

        // Furnace slots:
        // 0: Ingredient, 1: Fuel, 2: Result, 3-38: Inventory
        if (remainingItems > 0) {
            if (!AutoCrafter.moveItemToSlot(client, item, 3, 39, 0)) {
                AutoCrafter.log(client, "§cError: Missing smelting ingredient: " + item);
                BaritonePlusClient.TASK_MANAGER.replanCurrentTask(client, "missing " + item);
                return;
            }
            remainingItems--;
        } else if (remainingFuel > 0) {
            if (!AutoCrafter.moveItemToSlot(client, fuel, 3, 39, 1)) {
                AutoCrafter.log(client, "§cError: Missing smelting fuel: " + fuel);
                BaritonePlusClient.TASK_MANAGER.replanCurrentTask(client, "missing " + fuel);
                return;
            }
            remainingFuel--;
        }

        if (remainingItems > 0 || remainingFuel > 0) {
            BaritonePlusClient.TASK_MANAGER.prependAction(this);
            BaritonePlusClient.TASK_MANAGER.setTickDelay(pace);
        } else {
            BaritonePlusClient.TASK_MANAGER.setTickDelay(pace);
        }
    }

    @Override
    public String getDescription() {
        return "Smelting " + amount + "x " + item;
    }

    @Override
    public boolean shouldLog() {
        return !hasLogged;
    }
}
