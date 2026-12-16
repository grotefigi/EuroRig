package org.eurorig.routing;

import org.junit.Test;
import static org.junit.Assert.*;
import java.time.DayOfWeek;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/** Contract tests for the data-driven European country truck rules engine. */
public class EuropeTruckRulesTest {

    private Truck truck(double topSpeed, double weight) {
        double axle = Math.min(11.5, weight * 0.4);
        return new Truck(4, 2.55, 16.5, weight, axle, false, false, true, true, 5, topSpeed, 0, 0);
    }

    @Test public void coversAllMajorEuropeanCountriesAndExcludesRussia() {
        Map<String, EuropeTruckRules.CountryRule> all = EuropeTruckRules.all();
        assertTrue("Registry must cover at least 38 European countries, found " + all.size(), all.size() >= 38);
        String[] required = {"RO","HU","AT","DE","FR","IT","ES","PL","NL","BE","CH","GB","CZ","SK","BG","HR","SI","SE","NO","DK","FI","PT","IE","GR","MD","UA"};
        for (String code : required) assertTrue("Missing country " + code, all.containsKey(code));
        assertNull("Russia must be explicitly excluded", EuropeTruckRules.forCountry("RU"));
        assertNull("Unknown country returns null", EuropeTruckRules.forCountry("ZZ"));
    }

    @Test public void speedLimitsRespectCountryAndTruckTopSpeed() {
        assertEquals(80, EuropeTruckRules.speedLimitKmh("DE", EuropeTruckRules.RoadClass.MOTORWAY, null));
        assertEquals(90, EuropeTruckRules.speedLimitKmh("RO", EuropeTruckRules.RoadClass.MOTORWAY, null));
        assertEquals(90, EuropeTruckRules.speedLimitKmh("FR", EuropeTruckRules.RoadClass.MOTORWAY, null));
        assertEquals(50, EuropeTruckRules.speedLimitKmh("DE", EuropeTruckRules.RoadClass.URBAN, null));
        // Capping by truck top speed: DE motorway 80 capped to floor(75)=75
        Truck t = truck(75.0, 40.0);
        assertEquals(75, EuropeTruckRules.speedLimitKmh("DE", EuropeTruckRules.RoadClass.MOTORWAY, t));
    }

    @Test public void sundayAndOvernightBanWindowsEvaluateAccurately() {
        Truck heavy = truck(80.0, 40.0);
        Truck light = truck(80.0, 3.5);
        // DE Sunday 14:00 active for 40t, inactive for 3.5t
        EuropeTruckRules.Evaluation deSun = EuropeTruckRules.evaluate("DE", EuropeTruckRules.RoadClass.MOTORWAY, DayOfWeek.SUNDAY, 14, heavy);
        assertFalse("DE Sunday ban must be active for 40t at 14:00", deSun.activeBans.isEmpty());
        EuropeTruckRules.Evaluation deSunLight = EuropeTruckRules.evaluate("DE", EuropeTruckRules.RoadClass.MOTORWAY, DayOfWeek.SUNDAY, 14, light);
        assertTrue("DE Sunday ban must be inactive for 3.5t at 14:00", deSunLight.activeBans.isEmpty());
        // AT Saturday 16:00 active for 40t (weekend window Sat 15:00-Sun 22:00)
        EuropeTruckRules.Evaluation atSat = EuropeTruckRules.evaluate("AT", EuropeTruckRules.RoadClass.MOTORWAY, DayOfWeek.SATURDAY, 16, heavy);
        assertFalse("AT weekend ban must be active Saturday 16:00 for 40t", atSat.activeBans.isEmpty());
        // AT night 23:00 active for 40t (night window Mon 22:00-05:00)
        EuropeTruckRules.Evaluation atNight = EuropeTruckRules.evaluate("AT", EuropeTruckRules.RoadClass.MOTORWAY, DayOfWeek.MONDAY, 23, heavy);
        assertFalse("AT night ban must be active Monday 23:00 for 40t", atNight.activeBans.isEmpty());
        // CH night 23:00 active for 7.5t (night window Mon 22:00-05:00, min 3.5t)
        Truck chTruck = truck(80.0, 7.5);
        EuropeTruckRules.Evaluation chNight = EuropeTruckRules.evaluate("CH", EuropeTruckRules.RoadClass.MOTORWAY, DayOfWeek.MONDAY, 23, chTruck);
        assertFalse("CH night ban must be active Monday 23:00 for 7.5t", chNight.activeBans.isEmpty());
        // Wednesday 10:00 inactive for DE/AT/CH
        for (String code : new String[]{"DE","AT","CH"}) {
            EuropeTruckRules.Evaluation wed = EuropeTruckRules.evaluate(code, EuropeTruckRules.RoadClass.MOTORWAY, DayOfWeek.WEDNESDAY, 10, heavy);
            assertTrue(code + " must have no active ban Wednesday 10:00", wed.activeBans.isEmpty());
        }
    }

    @Test public void corridorTollSummaryDeduplicatesInOrder() {
        List<String> summary = EuropeTruckRules.tollSummaryForCorridor(List.of("RO","RO","HU","AT","DE"));
        assertEquals(4, summary.size());
        assertEquals("RO: Rovinieta", summary.get(0));
        assertEquals("HU: HU-GO", summary.get(1));
        assertEquals("AT: ASFINAG GO-Box", summary.get(2));
        assertEquals("DE: Toll Collect (LKW-Maut)", summary.get(3));
    }

    @Test public void assetsJsonMatchesBuiltInRegistry() throws Exception {
        String json = Files.readString(Paths.get("../app/src/main/assets/europe_truck_rules.json"));
        for (String code : EuropeTruckRules.all().keySet()) {
            assertTrue("Country " + code + " missing from asset JSON", json.contains("\"" + code + "\""));
        }
        assertFalse("RU must be absent from asset JSON", json.contains("\"RU\""));
    }
}