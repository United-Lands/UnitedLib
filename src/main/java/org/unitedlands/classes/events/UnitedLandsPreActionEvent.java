package org.unitedlands.classes.events;

import org.bukkit.command.CommandSender;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;

public abstract class UnitedLandsPreActionEvent extends Event implements Cancellable {

    private final CommandSender initiator;
    private boolean cancelled;
    private String cancelMessage;

    protected UnitedLandsPreActionEvent(CommandSender initiator) {
        this.initiator = initiator;
    }

    public CommandSender getInitiator() {
        return initiator;
    }

    public boolean isSystemAction() {
        return initiator == null;
    }

    public String getCancelMessage() {
        return cancelMessage;
    }

    public void setCancelMessage(String cancelMessage) {
        this.cancelMessage = cancelMessage;
    }

    public void cancel(String cancelMessage) {
        this.cancelled = true;
        this.cancelMessage = cancelMessage;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

}
