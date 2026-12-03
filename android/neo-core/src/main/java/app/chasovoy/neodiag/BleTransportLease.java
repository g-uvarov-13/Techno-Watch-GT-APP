package app.chasovoy.neodiag;

/** Process-local transport ownership. Tokens are never persisted or accepted across processes. */
public final class BleTransportLease {
    public static final String EXTRA_GRANT = "app.chasovoy.neo.TRANSPORT_GRANT";
    private enum Owner { FREE, GT, NEO_GRANTED, NEO }
    private static Owner owner = Owner.FREE;
    private static long generation;

    private BleTransportLease() {}

    public static synchronized long acquireGt(long previous) {
        if (owner == Owner.GT && previous == generation) return previous;
        if (owner != Owner.FREE) return 0;
        owner = Owner.GT;
        return ++generation;
    }

    public static synchronized boolean ownsGt(long token) {
        return token != 0 && owner == Owner.GT && token == generation;
    }

    public static synchronized long grantNeo(long gtToken) {
        if (owner == Owner.GT && !ownsGt(gtToken)) return 0;
        if (owner != Owner.GT && owner != Owner.FREE) return 0;
        owner = Owner.NEO_GRANTED;
        return ++generation;
    }

    public static synchronized long consumeNeo(long grant) {
        if (owner != Owner.NEO_GRANTED || grant == 0 || grant != generation) return 0;
        owner = Owner.NEO;
        return grant;
    }

    public static synchronized long acquireStandaloneNeo() {
        if (owner != Owner.FREE) return 0;
        owner = Owner.NEO;
        return ++generation;
    }

    public static synchronized boolean ownsNeo(long token) {
        return token != 0 && owner == Owner.NEO && token == generation;
    }

    public static synchronized void release(long token) {
        if (token != 0 && token == generation) {
            owner = Owner.FREE;
            ++generation;
        }
    }
}
