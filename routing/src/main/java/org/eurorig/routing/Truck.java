package org.eurorig.routing;

/** Actual loaded dimensions and weight, in metres and tonnes. */
public final class Truck {
    /** Standard European truck configurations. */
    public enum VehicleType { RIGID, TRACTOR_SEMITRAILER, DRAWBAR }

    /** Euro emission classes for Low Emission Zones; 7 marks a zero-emission vehicle. */
    public static final int EURO_UNKNOWN = 0;
    public static final int EURO_1 = 1;
    public static final int EURO_2 = 2;
    public static final int EURO_3 = 3;
    public static final int EURO_4 = 4;
    public static final int EURO_5 = 5;
    public static final int EURO_6 = 6;
    public static final int EURO_ZERO_EMISSION = 7;

    public final double height, width, length, weight, axleWeight;
    /** Documented permitted maximum mass. Informational only: routing always uses the loaded mass. */
    public final double permittedWeight;
    public final boolean hazmat, avoidTolls, avoidFerries, avoidUnpaved;
    public final int axles, hazardousLoad, tunnelCode;
    public final double topSpeed;
    public final VehicleType vehicleType;
    public final int euroClass;
    public final int trailers;

    public Truck(double height, double width, double length, double weight, double axleWeight,
                 boolean hazmat, boolean avoidTolls, boolean avoidFerries, boolean avoidUnpaved) {
        this(height,width,length,weight,axleWeight,hazmat,avoidTolls,avoidFerries,avoidUnpaved,5,80,hazmat?1:0,0);
    }
    public Truck(double height,double width,double length,double weight,double axleWeight,
                 boolean hazmat,boolean avoidTolls,boolean avoidFerries,boolean avoidUnpaved,
                 int axles,double topSpeed,int hazardousLoad,int tunnelCode){
        this(height,width,length,weight,axleWeight,hazmat,avoidTolls,avoidFerries,avoidUnpaved,
             axles,topSpeed,hazardousLoad,tunnelCode,weight);
    }
    public Truck(double height,double width,double length,double weight,double axleWeight,
                 boolean hazmat,boolean avoidTolls,boolean avoidFerries,boolean avoidUnpaved,
                 int axles,double topSpeed,int hazardousLoad,int tunnelCode,double permittedWeight){
        this(height,width,length,weight,axleWeight,hazmat,avoidTolls,avoidFerries,avoidUnpaved,
             axles,topSpeed,hazardousLoad,tunnelCode,permittedWeight,
             VehicleType.TRACTOR_SEMITRAILER,EURO_6,1);
    }
    /** Canonical constructor: every physical and emission limit is validated here, never relaxed. */
    public Truck(double height,double width,double length,double weight,double axleWeight,
                 boolean hazmat,boolean avoidTolls,boolean avoidFerries,boolean avoidUnpaved,
                 int axles,double topSpeed,int hazardousLoad,int tunnelCode,double permittedWeight,
                 VehicleType vehicleType,int euroClass,int trailers){
        double[] values = {height, width, length, weight, axleWeight};
        double[] maxima = {10, 10, 50, 200, 40};
        for (int i = 0; i < values.length; i++)
            if (!Double.isFinite(values[i]) || values[i] <= 0 || values[i] > maxima[i])
                throw new IllegalArgumentException("Enter valid positive truck dimensions and loaded weights.");
        if (axleWeight > weight) throw new IllegalArgumentException("Axle weight cannot exceed gross weight.");
        if (!Double.isFinite(permittedWeight) || permittedWeight <= 0 || permittedWeight > 200)
            throw new IllegalArgumentException("Enter the permitted maximum mass from the vehicle documents.");
        if(axles<2||axles>20||!Double.isFinite(topSpeed)||topSpeed<10||topSpeed>120||hazardousLoad<0||hazardousLoad>7||tunnelCode<0||tunnelCode>5||tunnelCode==1)
            throw new IllegalArgumentException("Check total axles, maximum speed, hazardous load and tunnel code.");
        if (vehicleType == null) throw new IllegalArgumentException("Select a vehicle configuration.");
        if (euroClass < EURO_UNKNOWN || euroClass > EURO_ZERO_EMISSION)
            throw new IllegalArgumentException("Euro emission class must be between 0 and 7.");
        if (trailers < 0 || trailers > 2)
            throw new IllegalArgumentException("Trailers count must be between 0 and 2.");
        this.axles=axles;this.topSpeed=topSpeed;this.hazardousLoad=hazardousLoad;this.tunnelCode=tunnelCode;
        this.permittedWeight = permittedWeight;
        this.height = height; this.width = width; this.length = length; this.weight = weight;
        this.axleWeight = axleWeight; this.hazmat = hazmat||hazardousLoad!=0||tunnelCode!=0; this.avoidTolls = avoidTolls;
        this.avoidFerries = avoidFerries; this.avoidUnpaved = avoidUnpaved;
        this.vehicleType = vehicleType; this.euroClass = euroClass; this.trailers = trailers;
    }
    /**
     * LEZ compliance: a zone requiring no class (0) is always passed; an unknown emission class fails
     * any active zone (fail-closed); otherwise the truck's class must be at least the required one.
     */
    public boolean meetsEmissionZone(int requiredEuroClass) {
        if (requiredEuroClass <= 0) return true;
        if (euroClass == EURO_UNKNOWN) return false;
        return euroClass >= requiredEuroClass;
    }
    /** Loaded mass exceeds the documented permitted mass: report it, never silently reconcile it. */
    public boolean exceedsPermittedMass(){return weight>permittedWeight+0.001;}
    public static Truck standard() { return new Truck(4, 2.55, 16.5, 40, 11.5, false, false, true, true); }
}