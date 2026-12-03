package app.gtdial.lab;
import java.util.*;
/** Shared scan policy. Neo identity comes only from the advertised product name. */
final class WatchDiscovery {
 enum Family { GT, NEO }
 static final class Candidate {
  final Family family; final String name,address; final int rssi;
  Candidate(Family family,String name,String address,int rssi){this.family=family;this.name=name;this.address=address;this.rssi=rssi;}
 }
 private final Map<String,Candidate> found=new LinkedHashMap<>();
 boolean add(String advertised,String fallback,String address,int rssi){
  String name=advertised!=null?advertised:fallback;
  Family family;
  if("TECNO Watch Neo".equals(advertised)||"WN01".equals(advertised))family=Family.NEO;
  else if(name!=null&&name.trim().startsWith("TECNO Watch GT")){family=Family.GT;name=name.trim();}
  else return false;
  if(address==null||!address.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))throw new IllegalArgumentException("malformed_scan_address");
  address=address.toUpperCase(Locale.ROOT);
  Candidate old=found.get(address);
  if(old!=null&&old.family!=family)throw new IllegalArgumentException("ambiguous_scan_family");
  if(old==null&&found.size()>=24)throw new IllegalArgumentException("scan_candidate_limit");
  found.put(address,new Candidate(family,name,address,rssi));return true;
 }
 List<Candidate> candidates(){return Collections.unmodifiableList(new ArrayList<>(found.values()));}
 Candidate onlyCandidate(){return found.size()==1?found.values().iterator().next():null;}
 Candidate byAddress(String address){return found.get(address);}
}
