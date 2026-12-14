package org.unitedlands.factories.mobs;

import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

public interface IMobFactory {
    UUID createMobAtLocation(String mobType, Location location);
    UUID createMobAtLocation(String mobType, Location location, double level);
    UUID createMobAtLocation(String mobType, Location location, Player owner, double level);
    UUID createMobAtLocation(String mobType, Location location, double level, String faction); 
    UUID createMobAtLocation(String mobType, Location location, Player owner, double level, String faction); 

    void setName(UUID id, String name);

    String getMobType(Entity entity);

    boolean isCustomMob(Entity entity);

    boolean isValidMobType(String mobType);
}
