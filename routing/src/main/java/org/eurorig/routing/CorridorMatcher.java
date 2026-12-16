package org.eurorig.routing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Heading-weighted corridor map matcher for live GPS guidance. Snaps each fix to the route polyline
 * with forward continuity, rejects parallel opposite-carriageway and crossing segments by heading,
 * scales the off-route threshold with GPS accuracy, and only demands a reroute after three
 * consecutive diverging fixes spaced at least 15 seconds apart (calm, storm-free rerouting).
 */
public final class CorridorMatcher {
    public static final class MatchResult {
        public final int segmentIndex;
        public final double snappedLat, snappedLon, segmentBearing;
        public final double alongRouteMetres, crossTrackMetres, headingDiffDeg;
        public final boolean offRoute, triggerReroute;
        public final int consecutiveOffRoute;
        MatchResult(int segmentIndex,double snappedLat,double snappedLon,double segmentBearing,
                     double alongRouteMetres,double crossTrackMetres,double headingDiffDeg,
                     boolean offRoute,boolean triggerReroute,int consecutiveOffRoute){
            this.segmentIndex=segmentIndex;this.snappedLat=snappedLat;this.snappedLon=snappedLon;
            this.segmentBearing=segmentBearing;this.alongRouteMetres=alongRouteMetres;
            this.crossTrackMetres=crossTrackMetres;this.headingDiffDeg=headingDiffDeg;
            this.offRoute=offRoute;this.triggerReroute=triggerReroute;this.consecutiveOffRoute=consecutiveOffRoute;
        }
    }

    private static final long REROUTE_COOLDOWN_MS=15_000;
    private static final long LARGE_GAP_MS=90_000;
    private static final double BACKWARD_WINDOW_METRES=80.0;
    private static final double BACKWARD_JUMP_TOLERANCE_METRES=25.0;
    private static final double BACKWARD_PENALTY_PER_METRE=3.0;

    private final List<Graph.Node> nodes;
    private final double[] cumulativeMetres, segmentBearingDeg, segmentLengths;
    private boolean hasLastAlong=false;
    private double lastAlongMetres=0;
    private int consecutiveOffRoute=0;
    private long lastRerouteMs=Long.MIN_VALUE/2;
    private long lastFixMs=-1;

    public CorridorMatcher(List<Graph.Node> polyline){
        nodes=Collections.unmodifiableList(new ArrayList<>(polyline));
        int n=nodes.size();
        cumulativeMetres=new double[n];
        segmentBearingDeg=new double[Math.max(0,n-1)];
        segmentLengths=new double[Math.max(0,n-1)];
        for(int i=1;i<n;i++){
            Graph.Node a=nodes.get(i-1),b=nodes.get(i);
            segmentLengths[i-1]=Geo.distance(a.lat,a.lon,b.lat,b.lon);
            cumulativeMetres[i]=cumulativeMetres[i-1]+segmentLengths[i-1];
            segmentBearingDeg[i-1]=Geo.bearing(a,b);
        }
    }

    /**
     * Match one GPS fix against the route corridor. The search window is forward-biased around the
     * last matched position; a full-route scan runs only on the first fix or after a large gap.
     */
    public MatchResult update(double lat,double lon,double bearingDeg,double speedMps,float accuracyMetres,long nowMs){
        if(nodes.size()<2) return new MatchResult(-1,lat,lon,0,0,Double.POSITIVE_INFINITY,0,true,false,consecutiveOffRoute+1);
        double total=cumulativeMetres[nodes.size()-1];
        boolean largeGap=lastFixMs>=0&&nowMs-lastFixMs>LARGE_GAP_MS;
        double dt=lastFixMs>=0?Math.max(0,(nowMs-lastFixMs)/1000.0):0;
        int from,to;
        if(!hasLastAlong||largeGap){from=0;to=nodes.size()-2;}
        else{
            double lo=Math.max(0,lastAlongMetres-BACKWARD_WINDOW_METRES);
            double hi=Math.min(total,lastAlongMetres+Math.max(400.0,speedMps*dt*2.5+250.0));
            if(hi<=lo){from=0;to=nodes.size()-2;}
            else{from=segmentAt(lo);to=segmentAt(hi);}
        }
        int best=-1; double bestScore=Double.POSITIVE_INFINITY,bestCross=0,bestAlong=0,bestHeadingDiff=0,bestFraction=0;
        for(int i=from;i<=to;i++){
            Graph.Node a=nodes.get(i),b=nodes.get(i+1);
            double[] p=Geo.project(lat,lon,a,b);
            double along=cumulativeMetres[i]+p[0]*segmentLengths[i];
            double headingDiff=Double.isFinite(bearingDeg)?Math.abs(NavigationCamera3D.shortestAngleDelta(bearingDeg,segmentBearingDeg[i])):0;
            double headingPenalty=0;
            if(speedMps>=3.0&&Double.isFinite(bearingDeg)) headingPenalty=headingDiff>60?(headingDiff-60)*1.5:headingDiff*0.2;
            double backwardPenalty=hasLastAlong&&along<lastAlongMetres-BACKWARD_JUMP_TOLERANCE_METRES
                    ?(lastAlongMetres-BACKWARD_JUMP_TOLERANCE_METRES-along)*BACKWARD_PENALTY_PER_METRE:0;
            double score=p[1]+headingPenalty+backwardPenalty;
            if(score<bestScore){bestScore=score;best=i;bestCross=p[1];bestAlong=along;bestHeadingDiff=headingDiff;bestFraction=p[0];}
        }
        if(best<0) return new MatchResult(-1,lat,lon,0,0,Double.POSITIVE_INFINITY,0,true,false,consecutiveOffRoute+1);
        Graph.Node a=nodes.get(best),b=nodes.get(best+1);
        double snappedLat=a.lat+bestFraction*(b.lat-a.lat);
        double snappedLon=a.lon+bestFraction*(b.lon-a.lon);
        float acc=Float.isFinite(accuracyMetres)?Math.max(0,accuracyMetres):0;
        double threshold=Math.max(45.0,Math.min(90.0,35.0+acc*1.2));
        boolean offRoute=bestCross>threshold||(speedMps>=5.0&&bestHeadingDiff>110.0&&bestCross>20.0);
        consecutiveOffRoute=offRoute?consecutiveOffRoute+1:0;
        boolean triggerReroute=consecutiveOffRoute>=3&&nowMs-lastRerouteMs>=REROUTE_COOLDOWN_MS;
        lastAlongMetres=bestAlong;hasLastAlong=true;lastFixMs=nowMs;
        return new MatchResult(best,snappedLat,snappedLon,segmentBearingDeg[best],bestAlong,bestCross,bestHeadingDiff,offRoute,triggerReroute,consecutiveOffRoute);
    }

    /** Record that a reroute was issued: resets the diverging-fix counter and starts the cooldown. */
    public void markRerouteTriggered(long nowMs){lastRerouteMs=nowMs;consecutiveOffRoute=0;}

    private int segmentAt(double metres){
        for(int i=0;i<segmentLengths.length;i++) if(cumulativeMetres[i+1]>=metres) return i;
        return segmentLengths.length-1;
    }
}