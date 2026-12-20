package labnet.media.live;
/** Two quality levels with hysteresis. One observation per authenticated relay probe. */
public final class AdaptiveQuality {
    private boolean low;private int good,bad;
    /** Uses round-trip time in milliseconds and loss percentage to select quality. Two bad samples lower it and
     * five good samples restore it. */
    public synchronized boolean observe(double rtt,double loss){
        if(!Double.isFinite(rtt)||!Double.isFinite(loss)||rtt<0||loss<0)return low;
        if(rtt>250||loss>4){bad++;good=0;if(bad>=2)low=true;}
        else if(rtt<160&&loss<1){good++;bad=0;if(good>=5)low=false;}
        else{good=0;bad=0;}return low;
    }
    /** Reports whether the reduced quality level is active. */
    public synchronized boolean low(){return low;}
}
