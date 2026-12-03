package app.gtdial.lab;
/** Link readiness and product features are separate facts. */
final class WatchCapabilities {
 final WatchDiscovery.Family family;
 final boolean readyLink,gtFeatures;
 private WatchCapabilities(WatchDiscovery.Family family,boolean readyLink){this.family=family;this.readyLink=readyLink;gtFeatures=readyLink&&family==WatchDiscovery.Family.GT;}
 static WatchCapabilities of(WatchDiscovery.Family family,boolean ready){return new WatchCapabilities(family,ready);}
}
