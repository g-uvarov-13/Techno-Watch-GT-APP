package app.gtdial.lab;

/** Stable BLE connection facts, kept separate from the most recent operation result. */
final class ConnectionSnapshot {
    private final WatchDiscovery.Family family;
    private final boolean connecting;
    private final boolean ready;
    private final boolean connected;
    private final String connectionMessage;
    private final String operationMessage;

    private ConnectionSnapshot(boolean connected,boolean ready, String connectionMessage, String operationMessage) {
        this(connected,ready,connectionMessage,operationMessage,WatchDiscovery.Family.GT);
    }
    private ConnectionSnapshot(boolean connected,boolean ready,String connectionMessage,String operationMessage,WatchDiscovery.Family family){
        this(connected,ready,connectionMessage,operationMessage,family,false);
    }
    private ConnectionSnapshot(boolean connected,boolean ready,String connectionMessage,String operationMessage,WatchDiscovery.Family family,boolean connecting){
        this.connecting=connecting;
        this.family=family;
        this.connected=connected;
        this.ready = ready;
        this.connectionMessage = connectionMessage;
        this.operationMessage = operationMessage;
    }

    static ConnectionSnapshot ready(String message) {
        return new ConnectionSnapshot(true,true, message, null);
    }

    static ConnectionSnapshot notReady(String message) {
        return new ConnectionSnapshot(false,false, message, null);
    }

    WatchCapabilities capabilities(){return WatchCapabilities.of(family,ready);}
    static ConnectionSnapshot neo(boolean connected,boolean ready,String message){return new ConnectionSnapshot(connected,ready,message,null,WatchDiscovery.Family.NEO);}
    boolean isReady() { return ready; }
    boolean isConnecting(){return connecting;}
    static ConnectionSnapshot neoConnecting(String message){return new ConnectionSnapshot(false,false,message,null,WatchDiscovery.Family.NEO,true);}
    boolean isConnected(){return connected;}
    static ConnectionSnapshot connected(String message){return new ConnectionSnapshot(true,false,message,null);}
    ConnectionSnapshot withReady(boolean value){return new ConnectionSnapshot(connected,connected&&value,connectionMessage,operationMessage,family,connecting);}
    String connectionMessage() { return connectionMessage; }
    String operationMessage() { return operationMessage; }

    ConnectionSnapshot withOperationMessage(String message) {
        return new ConnectionSnapshot(connected,ready, connectionMessage, message,family,connecting);
    }

    ConnectionSnapshot disconnected(String message) {
        return family==WatchDiscovery.Family.NEO?neo(false,false,message):notReady(message);
    }
}
