package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * The federated search layer must never inject FTS5 syntax from user text, must parse exact
 * coordinates strictly, and must merge hits from several countries into one sane ranked list.
 */
public class SearchQueryTest {

    private static SearchQuery.Hit hit(long id, String name, String category, String country,
                                        double lat, double lon, int rank, double score) {
        return new SearchQuery.Hit(id, name, name, category, country, lat, lon, rank, score, "{}");
    }

    @Test public void parseCoordinatesHandlesCommaSpaceAndRejectsOutOfRange() {
        double[] bucharest = SearchQuery.parseCoordinates("44.4268, 26.1025");
        assertNotNull(bucharest);
        assertEquals(44.4268, bucharest[0], 1e-9);
        assertEquals(26.1025, bucharest[1], 1e-9);

        double[] spaceSeparated = SearchQuery.parseCoordinates("44.4268 26.1025");
        assertNotNull(spaceSeparated);
        assertEquals(44.4268, spaceSeparated[0], 1e-9);

        double[] signed = SearchQuery.parseCoordinates("+47.4979, +19.0402");
        assertNotNull(signed);
        assertEquals(47.4979, signed[0], 1e-9);
        assertEquals(19.0402, signed[1], 1e-9);

        double[] southern = SearchQuery.parseCoordinates("-33.86, 151.20");
        assertNotNull(southern);
        assertEquals(-33.86, southern[0], 1e-9);
        assertEquals(151.20, southern[1], 1e-9);

        assertNull("Latitude beyond 85 must be rejected", SearchQuery.parseCoordinates("91.0, 26.1"));
        assertNull("Longitude beyond 180 must be rejected", SearchQuery.parseCoordinates("44.4, 200.0"));
        assertNull("A single number is not a coordinate pair", SearchQuery.parseCoordinates("44.4268"));
        assertNull("Non-numeric text is not a coordinate", SearchQuery.parseCoordinates("Bucharest"));
    }

    @Test public void toFts5MatchStripsDangerousOperatorsAndPreservesUnicode() {
        // FTS5 syntax characters must never survive into the MATCH expression.
        assertEquals("or* not* test* 12* b*", SearchQuery.toFts5Match("\"OR\" NOT (test*):12-b"));
        // Diacritics and hyphens are handled as plain tokens; unicode61 remove_diacritics 2 matches them.
        assertEquals("str* brăilei* 12* a*", SearchQuery.toFts5Match("Str. Brăilei, 12-A"));
        // Punctuation-only input yields no query at all.
        assertEquals("", SearchQuery.toFts5Match("***,,,---"));
    }

    @Test public void mergeAndRankDeduplicatesSharedBorderCitiesAndOrdersByRankAndDistance() {
        List<SearchQuery.Hit> raw = new ArrayList<>();
        // The same city seen in two overlapping regional databases, 40 m apart.
        raw.add(hit(1, "Timișoara", "city", "RO", 45.7489, 21.2087, 100, -3.2));
        raw.add(hit(2, "Timișoara", "city", "HU", 45.7485, 21.2091, 90, -2.8));
        // A genuinely different place further away but with a higher rank.
        raw.add(hit(3, "Arad", "city", "RO", 46.1667, 21.3167, 120, -4.5));
        // Same name, different category: must NOT be deduplicated.
        raw.add(hit(4, "Arad", "truck_parking", "RO", 46.1700, 21.3200, 50, -1.0));

        List<SearchQuery.Hit> merged = SearchQuery.mergeAndRank(raw, 45.75, 21.21, 10);

        assertEquals("Deduplication must collapse the two Timișoara records", 3, merged.size());
        // Higher rank wins first: Arad (rank 120) before Timișoara (rank 100 after dedup).
        assertEquals(3, merged.get(0).id);
        assertEquals("Arad", merged.get(0).name);
        // The surviving Timișoara record is the higher-ranked one.
        assertEquals(1, merged.get(1).id);
        assertEquals("Timișoara", merged.get(1).name);
        assertEquals(100, merged.get(1).rank);
        // Lowest rank last: the Arad truck parking hit (rank 50).
        assertEquals(4, merged.get(2).id);
        assertEquals("truck_parking", merged.get(2).category);
    }

    @Test public void displayTitleAppendsCountryBadge() {
        SearchQuery.Hit withCountry = hit(1, "București", "city", "RO", 44.4268, 26.1025, 100, -3.0);
        assertEquals("București [RO]", withCountry.displayTitle());

        SearchQuery.Hit withoutCountry = hit(2, "Unknown place", "city", "", 44.4, 26.1, 100, -3.0);
        assertEquals("Unknown place", withoutCountry.displayTitle());
    }
}