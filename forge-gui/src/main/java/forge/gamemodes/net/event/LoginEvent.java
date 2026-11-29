package forge.gamemodes.net.event;

import forge.util.LogSafe;

public class LoginEvent implements NetEvent {
    private static final long serialVersionUID = -8865183377417377938L;

    private final String username;
    private final int avatarIndex, sleeveIndex;
    private final String version;
    private final boolean libgdx;
    /** The host's code for this player's seat, when they hold one (commander-agents 0.20.8); null otherwise. */
    private final String seatCode;
    public LoginEvent(final String username, final int avatarIndex, final int sleeveIndex, final String version, final boolean libgdx) {
        this(username, avatarIndex, sleeveIndex, version, libgdx, null);
    }
    public LoginEvent(final String username, final int avatarIndex, final int sleeveIndex, final String version, final boolean libgdx,
                      final String seatCode) {
        this.username = username;
        this.avatarIndex = avatarIndex;
        this.sleeveIndex = sleeveIndex;
        this.version = version;
        this.libgdx = libgdx;
        this.seatCode = seatCode;
    }

    public String getSeatCode() {
        return seatCode;
    }

    public String getUsername() {
        return username;
    }

    public int getAvatarIndex() {
        return avatarIndex;
    }

    public int getSleeveIndex() {
        return sleeveIndex;
    }

    public String getVersion() {
        return version;
    }

    public boolean isLibgdx() {
        return libgdx;
    }

    @Override
    public String toString() {
        return String.format("Login: %s, version %s%s", LogSafe.forLog(username), LogSafe.forLog(version), libgdx ? ", mobile" : "");
    }
}
