package app.gtdial.lab;

/** Durable state for one device's automatic Neo weather delivery. */
final class NeoWeatherDeliveryState {
    enum Phase { READY, TRANSMITTING, WAITING_FOR_FRESH, PAUSED }

    final Phase phase;
    final String lastAttempt;

    NeoWeatherDeliveryState(Phase phase, String lastAttempt) {
        this.phase = phase;
        this.lastAttempt = lastAttempt;
    }

    static String identity(String address, String selection, String current, String forecast) {
        String scope=address+"|"+selection+"|"+current+"|"+(forecast==null?"current":"weekly|"+forecast);
        return DialImageNormalizer.hash(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    boolean canStart(String snapshot) {
        return (phase == Phase.READY || phase == Phase.WAITING_FOR_FRESH) && !snapshot.isEmpty() && !snapshot.equals(lastAttempt);
    }

    NeoWeatherDeliveryState start(String snapshot) {
        if (!canStart(snapshot)) throw new IllegalStateException("Neo weather delivery is unavailable");
        return new NeoWeatherDeliveryState(Phase.TRANSMITTING, snapshot);
    }

    NeoWeatherDeliveryState finish(boolean transmitted) {
        if (phase != Phase.TRANSMITTING) return this;
        return new NeoWeatherDeliveryState(transmitted ? Phase.READY : Phase.PAUSED, lastAttempt);
    }

    NeoWeatherDeliveryState resume() {
        return phase == Phase.PAUSED ? new NeoWeatherDeliveryState(Phase.READY, lastAttempt) : this;
    }
}
