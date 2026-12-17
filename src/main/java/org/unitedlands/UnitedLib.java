package org.unitedlands;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.unitedlands.classes.database.BaseDbService;
import org.unitedlands.commands.CmdUnitedLib;
import org.unitedlands.factories.items.IItemFactory;
import org.unitedlands.factories.items.ItemsAdderFactory;
import org.unitedlands.factories.items.NexoFactory;
import org.unitedlands.factories.items.VanillaItemFactory;
import org.unitedlands.factories.mobs.IMobFactory;
import org.unitedlands.factories.mobs.MythicMobFactory;
import org.unitedlands.factories.mobs.VanillaMobFactory;
import org.unitedlands.menu.UnitedMenuListener;
import org.unitedlands.registrars.UnitedLifecycleListener;
import org.unitedlands.registrars.config.UnitedConfigRegistrar;
import org.unitedlands.registrars.messages.UnitedMessagesRegistrar;
import org.unitedlands.utils.United;
import org.unitedlands.utils.UnitedDataWriter;

public class UnitedLib extends JavaPlugin {

    private static UnitedLib instance;

    private IItemFactory itemFactory;
    private IMobFactory mobFactory;

    public UnitedLib() {
        instance = this;
    }

    @Override
    public void onEnable() {

        UnitedConfigRegistrar.registerAll(this);
        UnitedMessagesRegistrar.registerAll(this);

        loadFactories();
        loadListeners();

        this.getCommand("unitedlib").setExecutor(new CmdUnitedLib());

        United.logger().info("UnitedLib initialized.");
    }

    @Override
    public void onDisable() {
        // All dependent plugins are disabled before UnitedLib and have drained their
        // own writes by now, so it's safe to stop the shared database executors.
        BaseDbService.shutdownExecutors(30);
        // Normally already done per plugin by the lifecycle listener; this catches anything left over.
        UnitedDataWriter.shutdownAll();

        UnitedConfigRegistrar.unregisterAll(this);
        UnitedMessagesRegistrar.unregisterAll(this);
    }

    private void loadFactories() {

        Plugin itemsAdder = Bukkit.getPluginManager().getPlugin("ItemsAdder");
        Plugin nexo = Bukkit.getPluginManager().getPlugin("Nexo");

        if (nexo != null && nexo.isEnabled()) {
            United.logger().info("Nexo found, using custom item factory.");
            itemFactory = new NexoFactory();
        } else if (itemsAdder != null && itemsAdder.isEnabled()) {
            United.logger().info("ItemsAdder found, using custom item factory.");
            itemFactory = new ItemsAdderFactory();
        } else {
            United.logger().info("ItemsAdder not found, using vanilla item factory.");
            itemFactory = new VanillaItemFactory();
        }

        Plugin mythicMobs = Bukkit.getPluginManager().getPlugin("MythicMobs");
        if (mythicMobs != null && mythicMobs.isEnabled()) {
            United.logger().info("MythicMobs found, using custom mob factory.");
            mobFactory = new MythicMobFactory();
        } else {
            United.logger().info("MythicMobs not found, using vanilla mob factory.");
            mobFactory = new VanillaMobFactory();
        }

    }

    private void loadListeners() {
        Bukkit.getPluginManager().registerEvents(new UnitedLifecycleListener(), this);
        Bukkit.getPluginManager().registerEvents(new UnitedMenuListener(), this);
    }

    public static UnitedLib getInstance() {
        return instance;
    }

    public IItemFactory getItemFactory() {
        return itemFactory;
    }

    public IMobFactory getMobFactory() {
        return mobFactory;
    }

}
