package app.gtdial.lab;
/** Main-thread ownership and callback generations for exactly one selected backend. */
final class WatchSessionCoordinator {
 interface Backend { void close(); }
 private volatile long generation;
 private volatile WatchDiscovery.Family family=WatchDiscovery.Family.GT;
 private Backend backend;
 long begin(){stop();return generation;}
 boolean current(long token){return token==generation;}
 void selected(long token,WatchDiscovery.Family selected,Backend next){
  if(!current(token)){next.close();return;}
  if(backend!=null)backend.close();family=selected;backend=next;
 }
 boolean gtAllowed(){return family==WatchDiscovery.Family.GT;}
 WatchDiscovery.Family family(){return family;}
 void stop(){++generation;Backend previous=backend;backend=null;if(previous!=null)previous.close();}
}
