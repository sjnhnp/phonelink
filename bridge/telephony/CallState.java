/** Signal-only state model. OFFHOOK never implies an answered call. */
final class CallState {
    int coarse, ringing=-1, foreground=-1, background=-1;
    int disconnectCause=-1, preciseDisconnectCause=-1;
    int subscriptionId=-1;
    boolean precise, observed;
    String number="";
    long at=System.currentTimeMillis();
    static String phase(int value) {
        switch(value){case 0:return "idle";case 1:return "active";case 2:return "holding";
            case 3:return "dialing";case 4:return "alerting";case 5:return "incoming";
            case 6:return "waiting";case 7:return "disconnected";case 8:return "disconnecting";default:return "unknown";}
    }
    String phase() {
        if(!observed)return "unknown";
        if(ringing==5 || ringing==6)return phase(ringing);
        if(foreground>0)return phase(foreground);
        if(background>0)return phase(background);
        return foreground==0?"idle":"unknown";
    }
    boolean active(){return precise && observed && foreground==1;}
    static String cleanNumber(String raw){
        if(raw==null)return "";
        String trimmed=raw.trim();
        if(trimmed.isEmpty() || trimmed.equals("-1") || trimmed.equals("-2") || trimmed.equals("-3") || trimmed.equalsIgnoreCase("unknown"))return "";
        return trimmed;
    }
    void coarse(int value,String incoming){coarse=value;String clean=cleanNumber(incoming);if(!clean.isEmpty())number=clean;at=System.currentTimeMillis();}
    void precise(int[] values){
        boolean wasIdle=foreground<=0 && ringing<=0 && background<=0;
        ringing=values[0];foreground=values[1];background=values[2];observed=true;
        if(wasIdle && (ringing>0 || foreground>0 || background>0)){disconnectCause=-1;preciseDisconnectCause=-1;}
        if(values[3]>=0)disconnectCause=values[3];if(values[4]>=0)preciseDisconnectCause=values[4];
        at=System.currentTimeMillis();
    }
}
