package app.gtdial.lab;
final class NotificationRequest {
    final String packageName,title,text; final long epochSeconds;
    final String destinationFamily,destinationAddress;
    NotificationRequest(String packageName,String title,String text,long epochSeconds){this(packageName,title,text,epochSeconds,null,null);}
    NotificationRequest(String packageName,String title,String text,long epochSeconds,String family,String address){
        this.packageName=packageName;this.title=title;this.text=text;this.epochSeconds=epochSeconds;
        destinationFamily=family;destinationAddress=address;
    }
    boolean matchesDestination(String family,String address){
        return destinationFamily==null?"GT".equals(family):destinationFamily.equals(family)&&destinationAddress!=null&&destinationAddress.equals(address);
    }
}
