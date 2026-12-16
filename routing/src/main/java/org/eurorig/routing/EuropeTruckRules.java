package org.eurorig.routing;

import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Data-driven offline European country truck rules engine. Pure Java 17 stdlib only. */
public final class EuropeTruckRules {

    public enum RoadClass { MOTORWAY, TRUNK, RURAL, URBAN }

    public static final class BanWindow {
        public final DayOfWeek startDay, endDay;
        public final int startHour, endHour;
        public final double minGrossTonnes;
        public final String description;

        public BanWindow(DayOfWeek startDay, DayOfWeek endDay, int startHour, int endHour,
                         double minGrossTonnes, String description) {
            this.startDay = startDay; this.endDay = endDay;
            this.startHour = startHour; this.endHour = endHour;
            this.minGrossTonnes = minGrossTonnes; this.description = description;
        }

        /** Handles same-day windows, overnight windows (startHour>endHour) and multi-day weekend windows. */
        public boolean activeAt(DayOfWeek day, int hourOfDay, double truckWeightTonnes) {
            if (truckWeightTonnes < minGrossTonnes) return false;
            int s = startDay.getValue(), e = endDay.getValue(), d = day.getValue();
            if (s == e) {
                if (startHour <= endHour) return d == s && startHour <= hourOfDay && hourOfDay < endHour;
                // overnight same-day: spans startHour on s through endHour on next day
                int next = (e % 7) + 1;
                return (d == s && hourOfDay >= startHour) || (d == next && hourOfDay < endHour);
            }
            // multi-day window from startHour on s through endHour on e (cyclic forward)
            int distToDay = (d - s + 7) % 7;
            int distToEnd = (e - s + 7) % 7;
            if (distToDay > distToEnd) return false;
            if (distToDay == 0) return hourOfDay >= startHour;
            if (distToDay == distToEnd) return hourOfDay < endHour;
            return true; // strictly between start and end day: active all hours
        }
    }

    public static final class CountryRule {
        public final String countryCode, countryName, tollSystem, advisoryNote;
        public final int motorwayKmh, trunkKmh, ruralKmh, urbanKmh;
        public final boolean sundayBan;
        public final int sundayBanStartHour, sundayBanEndHour;
        public final List<BanWindow> recurringBans;

        CountryRule(String code, String name, int mw, int tr, int ru, int ur, String toll,
                     boolean sunday, int ss, int se, List<BanWindow> bans, String note) {
            countryCode = code; countryName = name;
            motorwayKmh = mw; trunkKmh = tr; ruralKmh = ru; urbanKmh = ur;
            tollSystem = toll; sundayBan = sunday; sundayBanStartHour = ss; sundayBanEndHour = se;
            recurringBans = List.copyOf(bans); advisoryNote = note;
        }

        public int speedLimit(RoadClass rc) {
            switch (rc) {
                case MOTORWAY: return motorwayKmh;
                case TRUNK: return trunkKmh;
                case RURAL: return ruralKmh;
                default: return urbanKmh;
            }
        }
    }

    public static final class Evaluation {
        public final CountryRule rule;
        public final int legalSpeedLimitKmh;
        public final List<BanWindow> activeBans;
        public final String tollDisclosure;

        Evaluation(CountryRule rule, int limit, List<BanWindow> active, String toll) {
            this.rule = rule; legalSpeedLimitKmh = limit; activeBans = List.copyOf(active); tollDisclosure = toll;
        }
    }

    private static final Map<String, CountryRule> REGISTRY = new LinkedHashMap<>();

    static {
        add("DE","Germany",80,80,80,50,"Toll Collect (LKW-Maut)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("RO","Romania",90,80,80,50,"Rovinieta",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("HU","Hungary",80,80,70,50,"HU-GO",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("AT","Austria",80,80,70,50,"ASFINAG GO-Box",true,15,22,
            List.of(new BanWindow(DayOfWeek.SATURDAY,DayOfWeek.SUNDAY,15,22,7.5,"Weekend ban Saturday 15:00 to Sunday 22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("FR","France",90,80,80,50,"Autoroute Peage",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("IT","Italy",80,80,70,50,"Autostrade Telepass",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("ES","Spain",90,80,80,50,"AP-90 / Telepeaje",false,0,0,List.of(),
            "Check seasonal/holiday extensions and local road signs.");
        add("PL","Poland",80,80,70,50,"e-TOLL",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("NL","Netherlands",80,80,60,50,"Eurovignette / distance toll",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("BE","Belgium",80,80,70,50,"Viapass",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("CH","Switzerland",80,80,70,50,"LSVA",true,15,22,
            List.of(new BanWindow(DayOfWeek.SATURDAY,DayOfWeek.SUNDAY,15,22,3.5,"Weekend ban Saturday 15:00 to Sunday 22:00 for trucks >3.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,3.5,"Night ban 22:00-05:00 for trucks >3.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("GB","United Kingdom",96,80,80,48,"DART Charge (ULEZ) + road user charging",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("CZ","Czechia",80,80,70,50,"MYTO CZ",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("SK","Slovakia",80,80,70,50,"eMyto",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t"),
                    new BanWindow(DayOfWeek.MONDAY,DayOfWeek.MONDAY,22,5,7.5,"Night ban 22:00-05:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("BG","Bulgaria",80,80,70,50,"BGTOLL",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("HR","Croatia",80,80,70,50,"HAC toll roads",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("SI","Slovenia",80,80,70,50,"DARS e-vignette",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("SE","Sweden",80,80,70,50,"Eurovignette / distance toll",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("NO","Norway",80,80,70,50,"AutoPASS / broker toll",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("DK","Denmark",80,80,70,50,"Eurovignette / distance toll",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("FI","Finland",80,80,70,50,"No toll roads",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("PT","Portugal",90,80,80,50,"Via Verde / e-Toll",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("IE","Ireland",80,80,70,50,"No toll roads",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("GR","Greece",80,80,70,50,"APPA toll roads",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("MD","Moldova",80,80,70,50,"No toll roads",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("UA","Ukraine",80,80,70,50,"No toll roads (Ukrainian toll roads minimal)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("LU","Luxembourg",80,80,70,50,"Eurovignette / distance toll",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("MT","Malta",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("CY","Cyprus",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("EE","Estonia",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("LV","Latvia",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("LT","Lithuania",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("IS","Iceland",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("LI","Liechtenstein",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("RS","Serbia",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("BA","Bosnia and Herzegovina",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("MK","North Macedonia",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("ME","Montenegro",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("AL","Albania",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("XK","Kosovo",80,80,70,50,"None (public motorways free)",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
        add("TR","Turkey",90,80,80,50,"HGS (Hizli Gecis) toll roads",true,0,22,
            List.of(new BanWindow(DayOfWeek.SUNDAY,DayOfWeek.SUNDAY,0,22,7.5,"Sunday truck ban 00:00-22:00 for trucks >7.5t")),
            "Check seasonal/holiday extensions and local road signs.");
    }

    private static void add(String code,String name,int mw,int tr,int ru,int ur,String toll,
                             boolean sunday,int ss,int se,List<BanWindow> bans,String note){
        REGISTRY.put(code,new CountryRule(code,name,mw,tr,ru,ur,toll,sunday,ss,se,bans,note));
    }

    public static CountryRule forCountry(String iso2){
        if (iso2 == null) return null;
        String c = iso2.toUpperCase();
        if (c.equals("RU")) return null;
        return REGISTRY.get(c);
    }

    public static Map<String, CountryRule> all(){ return Map.copyOf(REGISTRY); }

    public static int speedLimitKmh(String iso2, RoadClass roadClass, Truck truck){
        CountryRule rule = forCountry(iso2);
        if (rule == null) return roadClass == RoadClass.MOTORWAY ? 80 : 50;
        int countryLimit = rule.speedLimit(roadClass);
        if (truck == null) return countryLimit;
        return Math.min(countryLimit, (int) Math.floor(truck.topSpeed));
    }

    public static Evaluation evaluate(String iso2, RoadClass roadClass, DayOfWeek day, int hourOfDay, Truck truck){
        CountryRule rule = forCountry(iso2);
        if (rule == null) return null;
        int limit = speedLimitKmh(iso2, roadClass, truck);
        double weight = truck != null ? truck.weight : 40.0;
        List<BanWindow> active = new ArrayList<>();
        for (BanWindow bw : rule.recurringBans) if (bw.activeAt(day, hourOfDay, weight)) active.add(bw);
        return new Evaluation(rule, limit, active, rule.tollSystem);
    }

    public static List<String> tollSummaryForCorridor(List<String> countryCodes){
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (String code : countryCodes) {
            CountryRule r = forCountry(code);
            if (r != null && seen.add(r.countryCode)) out.add(r.countryCode + ": " + r.tollSystem);
        }
        return out;
    }

    /** Serializes the built-in registry to JSON matching app/src/main/assets/europe_truck_rules.json exactly. */
    public static String toJson(){
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"countries\": [\n");
        boolean first = true;
        for (CountryRule r : REGISTRY.values()) {
            if (!first) sb.append(",\n");
            first = false;
            sb.append("    {\n");
            sb.append("      \"countryCode\": \"").append(r.countryCode).append("\",\n");
            sb.append("      \"countryName\": \"").append(r.countryName).append("\",\n");
            sb.append("      \"motorwayKmh\": ").append(r.motorwayKmh).append(",\n");
            sb.append("      \"trunkKmh\": ").append(r.trunkKmh).append(",\n");
            sb.append("      \"ruralKmh\": ").append(r.ruralKmh).append(",\n");
            sb.append("      \"urbanKmh\": ").append(r.urbanKmh).append(",\n");
            sb.append("      \"tollSystem\": \"").append(r.tollSystem).append("\",\n");
            sb.append("      \"sundayBan\": ").append(r.sundayBan).append(",\n");
            sb.append("      \"sundayBanStartHour\": ").append(r.sundayBanStartHour).append(",\n");
            sb.append("      \"sundayBanEndHour\": ").append(r.sundayBanEndHour).append(",\n");
            sb.append("      \"recurringBans\": [\n");
            boolean bfirst = true;
            for (BanWindow bw : r.recurringBans) {
                if (!bfirst) sb.append(",\n");
                bfirst = false;
                sb.append("        {\"startDay\": \"").append(bw.startDay.name()).append("\", ");
                sb.append("\"endDay\": \"").append(bw.endDay.name()).append("\", ");
                sb.append("\"startHour\": ").append(bw.startHour).append(", ");
                sb.append("\"endHour\": ").append(bw.endHour).append(", ");
                sb.append("\"minGrossTonnes\": ").append(bw.minGrossTonnes).append(", ");
                sb.append("\"description\": \"").append(bw.description).append("\"}");
            }
            sb.append("\n      ],\n");
            sb.append("      \"advisoryNote\": \"").append(r.advisoryNote).append("\"\n");
            sb.append("    }");
        }
        sb.append("\n  ]\n}\n");
        return sb.toString();
    }

    public static void main(String[] args) { System.out.print(toJson()); }
}