package org.unitedlands.factories.mobs;

import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;

public abstract class BaseMobFactory implements IMobFactory {

    public BaseMobFactory() {

    }

    @Override
    public abstract UUID createMobAtLocation(String mobType, Location location);

    @Override
    public abstract UUID createMobAtLocation(String mobType, Location location, double level);

    @Override
    public abstract UUID createMobAtLocation(String mobType, Location location, double level, String faction);

    public abstract UUID createMobAtLocation(String mobType, Location location, Player owner, double level,
            String faction);

    public abstract void setName(UUID id, String name);
    
    public abstract String getMobType(Entity entity);

    public abstract boolean isCustomMob(Entity entity);

    public abstract boolean isValidMobType(String mobType);

    protected boolean isValidVanillaMobType(String mobType) {
        if (mobType == null)
            return false;
        try {
            var entityType = EntityType.valueOf(mobType);
            return entityType.isAlive() && entityType.isSpawnable();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
