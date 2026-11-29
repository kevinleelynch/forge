package forge.gamemodes.net;

import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;

public interface IRemote {
    void send(NetEvent event);
    Object sendAndWait(IdentifiableNetEvent event);
    default void write(NetEvent event) { send(event); }
    /** True when the last sendAndWait failed to leave this computer, so its empty reply is not an answer. */
    default boolean lastSendFailed() { return false; }
}
