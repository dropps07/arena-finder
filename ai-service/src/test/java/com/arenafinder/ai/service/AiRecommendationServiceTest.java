package com.arenafinder.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.arenafinder.ai.service.AiRecommendationService.ArenaSummary;
import com.arenafinder.ai.service.AiRecommendationService.BookingIntent;
import com.arenafinder.ai.service.AiRecommendationService.SearchIntent;
import com.arenafinder.ai.service.BookingClient.BookedSlot;

/**
 * Unit tests for the AI intent parsing and the local fallback reply.
 * These are pure functions — no Groq, no Arena Service, no network.
 * The old AI code lived entirely in the controller and could not be
 * tested at all; the hardcoded arenas it returned are now gone, so
 * the fallback is tested against real-shaped data passed in.
 */
@DisplayName("AiRecommendationService Unit Tests")
class AiRecommendationServiceTest {

    @Test
    @DisplayName("Football in Varanasi under 600 is parsed")
    void parseIntent_footballVaranasiPrice() {
        SearchIntent intent = AiRecommendationService.parseIntent(
                "find me a football turf in varanasi under 600");

        assertThat(intent.sport()).isEqualTo("FOOTBALL");
        assertThat(intent.city()).isEqualTo("Varanasi");
        assertThat(intent.maxPrice()).isEqualTo(600.0);
    }

    @Test
    @DisplayName("Badminton in Mumbai is parsed")
    void parseIntent_badmintonMumbai() {
        SearchIntent intent = AiRecommendationService.parseIntent(
                "any badminton court near andheri?");

        assertThat(intent.sport()).isEqualTo("BADMINTON");
        assertThat(intent.city()).isEqualTo("Mumbai");
        assertThat(intent.maxPrice()).isNull();
    }

    @Test
    @DisplayName("Football in Lucknow under 800 is parsed")
    void parseIntent_footballLucknowPrice() {
        SearchIntent intent = AiRecommendationService.parseIntent(
                "find me a football turf in lucknow under 800");

        assertThat(intent.sport()).isEqualTo("FOOTBALL");
        assertThat(intent.city()).isEqualTo("Lucknow");
        assertThat(intent.maxPrice()).isEqualTo(800.0);
    }

    @Test
    @DisplayName("Badminton in Pune is parsed")
    void parseIntent_badmintonPune() {
        SearchIntent intent = AiRecommendationService.parseIntent(
                "any badminton court in pune?");

        assertThat(intent.sport()).isEqualTo("BADMINTON");
        assertThat(intent.city()).isEqualTo("Pune");
        assertThat(intent.maxPrice()).isNull();
    }

    @Test
    @DisplayName("Bengaluru maps to Bangalore")
    void parseIntent_bengaluruMapsToBangalore() {
        SearchIntent intent = AiRecommendationService.parseIntent(
                "football turf in bengaluru under 1000");

        assertThat(intent.sport()).isEqualTo("FOOTBALL");
        assertThat(intent.city()).isEqualTo("Bangalore");
        assertThat(intent.maxPrice()).isEqualTo(1000.0);
    }

    @Test
    @DisplayName("A message with no keywords gives an empty intent")
    void parseIntent_noKeywords_empty() {
        SearchIntent intent = AiRecommendationService.parseIntent("hello, how are you?");

        assertThat(intent.sport()).isNull();
        assertThat(intent.city()).isNull();
        assertThat(intent.maxPrice()).isNull();
    }

    @Test
    @DisplayName("Fallback reply lists the real arenas it was given")
    void formatLocalReply_withArenas_listsThem() {
        List<ArenaSummary> arenas = List.of(
                new ArenaSummary(1L, "Sunrise Turf", "Varanasi", "FOOTBALL", 500.0, "06:00", "22:00", "6-a-side; floodlights"),
                new ArenaSummary(2L, "Smash Court", "Varanasi", "BADMINTON", 300.0, "07:00", "21:00", null));

        String reply = AiRecommendationService.formatLocalReply(
                new SearchIntent("FOOTBALL", "Varanasi", null, null), arenas);

        assertThat(reply).contains("1. Sunrise Turf", "2. Smash Court", "₹500/hr", "06:00");
        assertThat(reply).doesNotContain("**", "|");
    }

    @Test
    @DisplayName("Fallback reply with no arenas invents none")
    void formatLocalReply_empty_inventsNothing() {
        String reply = AiRecommendationService.formatLocalReply(
                new SearchIntent("FOOTBALL", "Varanasi", null, null), List.of());

        assertThat(reply).contains("couldn't find");
        assertThat(reply).doesNotContain("Sunrise", "Elite", "Grand");
    }

    // ------------------------------------------------------------------
    // Booking intents (§13) — anchor day is Thursday 2026-11-12, so
    // "this Saturday" is 2026-11-14 and "next Monday" is 2026-11-16.
    // ------------------------------------------------------------------

    private static final LocalDate THURSDAY = LocalDate.of(2026, 11, 12);

    @Test
    @DisplayName("Book cheapest football turf in Lucknow this Saturday 6-8pm")
    void parseBookingIntent_cheapestSaturdayRange() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "book me the cheapest football turf in Lucknow this Saturday 6-8pm", THURSDAY);

        assertThat(intent.isBooking()).isTrue();
        assertThat(intent.search().sport()).isEqualTo("FOOTBALL");
        assertThat(intent.search().city()).isEqualTo("Lucknow");
        assertThat(intent.date()).isEqualTo(LocalDate.of(2026, 11, 14));
        assertThat(intent.startTime()).isEqualTo(LocalTime.of(18, 0));
        assertThat(intent.endTime()).isEqualTo(LocalTime.of(20, 0));
        assertThat(intent.namedArena()).isNull();
        assertThat(intent.invalidTime()).isFalse();
    }

    @Test
    @DisplayName("Book a named arena tomorrow at 7pm")
    void parseBookingIntent_namedArenaTomorrow7pm() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "book Athletes Turf tomorrow 7pm", THURSDAY);

        assertThat(intent.isBooking()).isTrue();
        assertThat(intent.date()).isEqualTo(LocalDate.of(2026, 11, 13));
        assertThat(intent.startTime()).isEqualTo(LocalTime.of(19, 0));
        assertThat(intent.endTime()).isEqualTo(LocalTime.of(20, 0));
        assertThat(intent.namedArena()).contains("athletes");
    }

    @Test
    @DisplayName("Book a badminton court in Pune tomorrow morning")
    void parseBookingIntent_badmintonPuneTomorrowMorning() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "book a badminton court in Pune tomorrow morning", THURSDAY);

        assertThat(intent.isBooking()).isTrue();
        assertThat(intent.search().sport()).isEqualTo("BADMINTON");
        assertThat(intent.search().city()).isEqualTo("Pune");
        assertThat(intent.date()).isEqualTo(LocalDate.of(2026, 11, 13));
        assertThat(intent.timeWord()).isEqualTo("morning");
        assertThat(intent.startTime()).isNull();
    }

    @Test
    @DisplayName("Relative weekdays: this Saturday, next Monday, bare Monday/Saturday")
    void parseBookingIntent_relativeWeekdays() {
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf this Saturday 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 14));
        // "next Monday" from Thu 12 Nov is Mon 16 Nov (this Monday + 7).
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf next Monday 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 16));
        // Bare weekday = next occurrence on or after today.
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf Monday 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 16));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf Saturday 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 14));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf today 7pm", THURSDAY).date()).isEqualTo(THURSDAY);
    }

    @Test
    @DisplayName("'This Monday' said on a Thursday is the past Monday, not moved forward")
    void parseBookingIntent_thisMondayOnThursday_isPast() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "book a turf this Monday 7pm", THURSDAY);

        assertThat(intent.date()).isEqualTo(LocalDate.of(2026, 11, 9));
        assertThat(intent.date().isBefore(THURSDAY)).isTrue();
    }

    @Test
    @DisplayName("Yesterday and explicit dates parse (ISO and '14 November')")
    void parseBookingIntent_yesterdayAndExplicitDates() {
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf yesterday 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 11));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf on 14 November 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 14));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book a turf on 2026-11-15 7pm", THURSDAY).date())
                .isEqualTo(LocalDate.of(2026, 11, 15));
    }

    @Test
    @DisplayName("Single times: 7:30pm, 19:00, and a bare 6-8 range read as pm")
    void parseBookingIntent_singleTimes() {
        BookingIntent halfPast = AiRecommendationService.parseBookingIntent(
                "book a turf tomorrow 7:30pm", THURSDAY);
        assertThat(halfPast.startTime()).isEqualTo(LocalTime.of(19, 30));
        assertThat(halfPast.endTime()).isEqualTo(LocalTime.of(20, 30));

        BookingIntent twentyFour = AiRecommendationService.parseBookingIntent(
                "book a turf tomorrow 19:00", THURSDAY);
        assertThat(twentyFour.startTime()).isEqualTo(LocalTime.of(19, 0));
        assertThat(twentyFour.endTime()).isEqualTo(LocalTime.of(20, 0));

        BookingIntent bare = AiRecommendationService.parseBookingIntent(
                "book a turf tomorrow 6-8", THURSDAY);
        assertThat(bare.startTime()).isEqualTo(LocalTime.of(18, 0));
        assertThat(bare.endTime()).isEqualTo(LocalTime.of(20, 0));
    }

    @Test
    @DisplayName("End before start is invalid, not silently fixed")
    void parseBookingIntent_endBeforeStart_invalid() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "book a football turf in Lucknow tomorrow 8-6pm", THURSDAY);

        assertThat(intent.invalidTime()).isTrue();
    }

    @Test
    @DisplayName("'Book a turf' with nothing else is missing day and time ('turf' already implies football)")
    void parseBookingIntent_bareBook_missingEverything() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent("book a turf", THURSDAY);

        assertThat(intent.isBooking()).isTrue();
        assertThat(intent.date()).isNull();
        assertThat(intent.startTime()).isNull();
        assertThat(intent.timeWord()).isNull();
        // "turf" maps to FOOTBALL in parseIntent, so sport is already known:
        // only day and time are missing (was 3 — the test wrongly assumed
        // sport was missing too).
        assertThat(intent.search().sport()).isEqualTo("FOOTBALL");
        assertThat(AiRecommendationService.missingPieces(intent)).hasSize(2);
    }

    @Test
    @DisplayName("A search message is not a booking intent")
    void parseBookingIntent_searchOnly_notBooking() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "find a football turf in Lucknow", THURSDAY);

        assertThat(intent.isBooking()).isFalse();
    }

    @Test
    @DisplayName("Arena-name matching finds the named arena only")
    void matchArena_byName() {
        List<ArenaSummary> arenas = List.of(
                new ArenaSummary(1L, "Athletes Turf", "Lucknow", "FOOTBALL", 500.0, "06:00", "22:00", null),
                new ArenaSummary(2L, "Glory Turf", "Lucknow", "FOOTBALL", 700.0, "06:00", "22:00", null));

        assertThat(AiRecommendationService.matchArena("athletes", arenas))
                .extracting(ArenaSummary::name).containsExactly("Athletes Turf");
        assertThat(AiRecommendationService.matchArena("glory", arenas))
                .extracting(ArenaSummary::name).containsExactly("Glory Turf");
        assertThat(AiRecommendationService.matchArena("no such place", arenas)).isEmpty();
    }

    @Test
    @DisplayName("Slot free when empty, taken on overlap, free when adjacent, false outside hours")
    void isSlotFree_overlapAndHours() {
        LocalTime open = LocalTime.of(6, 0);
        LocalTime close = LocalTime.of(22, 0);

        assertThat(AiRecommendationService.isSlotFree(List.of(),
                LocalTime.of(18, 0), LocalTime.of(20, 0), open, close)).isTrue();
        // 18:00–20:00 overlaps a 17:00–19:00 booking.
        assertThat(AiRecommendationService.isSlotFree(
                List.of(new BookedSlot("17:00", "19:00")),
                LocalTime.of(18, 0), LocalTime.of(20, 0), open, close)).isFalse();
        // Adjacent is fine: 20:00–22:00 starts exactly when 18:00–20:00 ends.
        assertThat(AiRecommendationService.isSlotFree(
                List.of(new BookedSlot("18:00", "20:00")),
                LocalTime.of(20, 0), LocalTime.of(22, 0), open, close)).isTrue();
        // 21:00–23:00 runs past the 22:00 close.
        assertThat(AiRecommendationService.isSlotFree(List.of(),
                LocalTime.of(21, 0), LocalTime.of(23, 0), open, close)).isFalse();
    }

    @Test
    @DisplayName("Nearest free slot: the taken 18:00 slot's neighbour is 20:00, not 16:00")
    void findNearestFreeSlot_takenEveningSlot() {
        ArenaSummary arena = new ArenaSummary(1L, "Sunrise Turf", "Lucknow",
                "FOOTBALL", 500.0, "06:00", "22:00", "6-a-side; floodlights");
        List<BookedSlot> booked = List.of(new BookedSlot("18:00", "20:00"));

        // 16:00–18:00 and 20:00–22:00 are equally near 18:00; ties prefer the later slot.
        assertThat(AiRecommendationService.findNearestFreeSlot(
                arena, booked, LocalTime.of(18, 0), 120))
                .isEqualTo(LocalTime.of(20, 0));
        // Nothing booked: the requested slot itself is nearest.
        assertThat(AiRecommendationService.findNearestFreeSlot(
                arena, List.of(), LocalTime.of(18, 0), 120))
                .isEqualTo(LocalTime.of(18, 0));
        // Fully booked day: no free 2-hour slot.
        List<BookedSlot> full = List.of(
                new BookedSlot("06:00", "12:00"), new BookedSlot("12:00", "18:00"),
                new BookedSlot("18:00", "22:00"));
        assertThat(AiRecommendationService.findNearestFreeSlot(
                arena, full, LocalTime.of(18, 0), 120)).isNull();
    }

    @Test
    @DisplayName("Word slots resolve against the arena's real hours")
    void resolveWordSlot_againstOpeningHours() {
        ArenaSummary early = new ArenaSummary(1L, "Sunrise Turf", "Lucknow",
                "FOOTBALL", 500.0, "06:00", "22:00", null);
        assertThat(AiRecommendationService.resolveWordSlot("morning", early))
                .containsExactly(LocalTime.of(6, 0), LocalTime.of(7, 0));
        assertThat(AiRecommendationService.resolveWordSlot("afternoon", early))
                .containsExactly(LocalTime.of(12, 0), LocalTime.of(13, 0));
        assertThat(AiRecommendationService.resolveWordSlot("evening", early))
                .containsExactly(LocalTime.of(18, 0), LocalTime.of(19, 0));

        ArenaSummary late = new ArenaSummary(2L, "Late Turf", "Lucknow",
                "FOOTBALL", 500.0, "10:00", "22:00", null);
        // Morning is the first slot after opening, not 06:00.
        assertThat(AiRecommendationService.resolveWordSlot("morning", late))
                .containsExactly(LocalTime.of(10, 0), LocalTime.of(11, 0));
    }

    // ------------------------------------------------------------------
    // §13 B — cricket mapping, group size, session memory,
    // "same as last time".
    // ------------------------------------------------------------------

    private static AiRecommendationService.ChatMemory memory(
            AiRecommendationService.SearchIntent intent, List<ArenaSummary> arenas) {
        return new AiRecommendationService.ChatMemory(intent, arenas, java.time.Instant.now());
    }

    private static ArenaSummary turf(Long id, String name, double price, String facilities) {
        return new ArenaSummary(id, name, "Lucknow", "FOOTBALL",
                price, "06:00", "22:00", facilities);
    }

    @Test
    @DisplayName("Box cricket and cricket map to FOOTBALL — the turf is the bookable unit")
    void parseIntent_cricketMapsToFootball() {
        assertThat(AiRecommendationService.parseIntent("box cricket in Lucknow").sport())
                .isEqualTo("FOOTBALL");
        SearchIntent intent = AiRecommendationService.parseIntent(
                "cricket turf in Pune under 800");
        assertThat(intent.sport()).isEqualTo("FOOTBALL");
        assertThat(intent.city()).isEqualTo("Pune");
        assertThat(intent.maxPrice()).isEqualTo(800.0);
        // Badminton is untouched by the cricket rule.
        assertThat(AiRecommendationService.parseIntent("badminton court in Lucknow").sport())
                .isEqualTo("BADMINTON");
    }

    @Test
    @DisplayName("'Book box cricket tomorrow 7pm' is a FOOTBALL booking, not a named arena")
    void parseBookingIntent_boxCricket_isFootballBooking() {
        BookingIntent intent = AiRecommendationService.parseBookingIntent(
                "book box cricket in Lucknow tomorrow 7pm", THURSDAY);

        assertThat(intent.isBooking()).isTrue();
        assertThat(intent.search().sport()).isEqualTo("FOOTBALL");
        assertThat(intent.search().city()).isEqualTo("Lucknow");
        assertThat(intent.namedArena()).isNull();
    }

    @Test
    @DisplayName("Group size parses: for 10 people, we are 8, group of 12, 10 of us, 8 players")
    void parseIntent_groupSize() {
        assertThat(AiRecommendationService.parseIntent(
                "football turf for 10 people in Lucknow").groupSize()).isEqualTo(10);
        assertThat(AiRecommendationService.parseIntent(
                "we are 8 looking for a turf in Pune").groupSize()).isEqualTo(8);
        assertThat(AiRecommendationService.parseIntent(
                "group of 12 needs a football turf").groupSize()).isEqualTo(12);
        assertThat(AiRecommendationService.parseIntent(
                "10 of us want to play football").groupSize()).isEqualTo(10);
        assertThat(AiRecommendationService.parseIntent(
                "turf for 8 players in Lucknow").groupSize()).isEqualTo(8);
    }

    @Test
    @DisplayName("Prices and times never parse as a group size")
    void parseIntent_noGroupSize_forPricesAndTimes() {
        assertThat(AiRecommendationService.parseIntent(
                "football turf in Lucknow under 600").groupSize()).isNull();
        assertThat(AiRecommendationService.parseIntent(
                "book a turf tomorrow 6-8pm").groupSize()).isNull();
        assertThat(AiRecommendationService.parseIntent(
                "find a football turf in Lucknow").groupSize()).isNull();
    }

    @Test
    @DisplayName("Formats parse out of facilities; null or format-free facilities give none")
    void parseFormats_fromFacilities() {
        assertThat(AiRecommendationService.parseFormats(
                "5-a-side; 6-a-side; 8-a-side; box cricket; floodlights"))
                .containsExactly(5, 6, 8);
        assertThat(AiRecommendationService.parseFormats(null)).isEmpty();
        assertThat(AiRecommendationService.parseFormats("floodlights; parking")).isEmpty();
    }

    @Test
    @DisplayName("Best format is the smallest that fits the group, or null when none does")
    void bestFormatForGroup_smallestSufficient() {
        assertThat(AiRecommendationService.bestFormatForGroup(List.of(6, 8, 11), 10))
                .isEqualTo(11);
        assertThat(AiRecommendationService.bestFormatForGroup(List.of(6, 8, 11), 6))
                .isEqualTo(6);
        assertThat(AiRecommendationService.bestFormatForGroup(List.of(6, 8, 11), 12)).isNull();
    }

    @Test
    @DisplayName("Group ranking: fitting formats first, unknown formats next, too-small last")
    void rankForGroup_fitsUnknownTooSmall() {
        List<ArenaSummary> arenas = List.of(
                turf(1L, "Small Turf", 400.0, "6-a-side; floodlights"),
                turf(2L, "Big Turf", 900.0, "11-a-side; floodlights"),
                turf(3L, "Mystery Turf", 500.0, null),
                turf(4L, "Mid Turf", 600.0, "8-a-side; floodlights"));

        List<ArenaSummary> ranked =
                AiRecommendationService.rankForGroup(arenas, 10);

        // Only Big Turf fits 10; Mystery (unknown format) comes
        // next; the 6- and 8-a-side turfs are last, cheapest first.
        assertThat(ranked).extracting(ArenaSummary::name)
                .containsExactly("Big Turf", "Mystery Turf", "Small Turf", "Mid Turf");
    }

    @Test
    @DisplayName("Group note names the picked format; unknown or too-small formats say so")
    void groupSizeNote_namesFormatOrAdmitsUnknown() {
        SearchIntent intent = new SearchIntent("FOOTBALL", "Lucknow", null, 10);
        String fits = AiRecommendationService.groupSizeNote(intent, List.of(
                turf(1L, "Big Turf", 900.0, "11-a-side; floodlights"),
                turf(2L, "Small Turf", 400.0, "6-a-side")));
        assertThat(fits).contains("11-a-side", "10 people");

        String unknown = AiRecommendationService.groupSizeNote(intent, List.of(
                turf(1L, "Mystery Turf", 500.0, null)));
        assertThat(unknown).contains("can't tell which one fits 10 people");

        String tooSmall = AiRecommendationService.groupSizeNote(intent, List.of(
                turf(1L, "Small Turf", 400.0, "6-a-side; 7-a-side")));
        assertThat(tooSmall).contains("biggest I found is 7-a-side");

        assertThat(AiRecommendationService.groupSizeNote(
                new SearchIntent("FOOTBALL", "Lucknow", null, null),
                List.of(turf(1L, "Big Turf", 900.0, "11-a-side")))).isNull();
    }

    @Test
    @DisplayName("Local reply for a group names the picked format")
    void formatLocalReply_withGroupSize_namesFormat() {
        String reply = AiRecommendationService.formatLocalReply(
                new SearchIntent("FOOTBALL", "Lucknow", null, 10),
                List.of(turf(1L, "Big Turf", 900.0, "11-a-side; floodlights")));

        assertThat(reply).contains("Big Turf", "11-a-side", "10 people");
    }

    @Test
    @DisplayName("'Cheaper ones?' tightens the price to just under the cheapest shown before")
    void resolveFollowUp_cheaper_usesLastList() {
        AiRecommendationService.ChatMemory mem = memory(
                new SearchIntent("FOOTBALL", "Lucknow", null, null),
                List.of(turf(1L, "Cheap Turf", 500.0, null),
                        turf(2L, "Pricey Turf", 700.0, null)));

        AiRecommendationService.ResolvedIntent resolved =
                AiRecommendationService.resolveFollowUp("cheaper ones?",
                        AiRecommendationService.parseIntent("cheaper ones?"), mem);

        assertThat(resolved.noContextReply()).isNull();
        assertThat(resolved.intent().sport()).isEqualTo("FOOTBALL");
        assertThat(resolved.intent().city()).isEqualTo("Lucknow");
        assertThat(resolved.intent().maxPrice()).isEqualTo(499.0);
        assertThat(resolved.contextNote()).contains("₹500");
    }

    @Test
    @DisplayName("'What about Pune?' keeps the remembered sport; 'any badminton there?' keeps the city")
    void resolveFollowUp_inheritsMissingParts() {
        AiRecommendationService.ChatMemory mem = memory(
                new SearchIntent("FOOTBALL", "Lucknow", null, null),
                List.of(turf(1L, "Cheap Turf", 500.0, null)));

        AiRecommendationService.ResolvedIntent pune =
                AiRecommendationService.resolveFollowUp("what about Pune?",
                        AiRecommendationService.parseIntent("what about Pune?"), mem);
        assertThat(pune.intent().sport()).isEqualTo("FOOTBALL");
        assertThat(pune.intent().city()).isEqualTo("Pune");
        assertThat(pune.contextNote()).contains("Same search as before");

        AiRecommendationService.ResolvedIntent badminton =
                AiRecommendationService.resolveFollowUp("any badminton there?",
                        AiRecommendationService.parseIntent("any badminton there?"), mem);
        assertThat(badminton.intent().sport()).isEqualTo("BADMINTON");
        assertThat(badminton.intent().city()).isEqualTo("Lucknow");
    }

    @Test
    @DisplayName("A fresh complete message with memory is not labelled a follow-up")
    void resolveFollowUp_freshCompleteMessage_noNote() {
        AiRecommendationService.ChatMemory mem = memory(
                new SearchIntent("FOOTBALL", "Lucknow", null, null),
                List.of(turf(1L, "Cheap Turf", 500.0, null)));

        AiRecommendationService.ResolvedIntent resolved =
                AiRecommendationService.resolveFollowUp(
                        "find a football turf in Lucknow under 600",
                        AiRecommendationService.parseIntent(
                                "find a football turf in Lucknow under 600"), mem);

        assertThat(resolved.noContextReply()).isNull();
        assertThat(resolved.contextNote()).isNull();
        assertThat(resolved.intent().maxPrice()).isEqualTo(600.0);
    }

    @Test
    @DisplayName("Bare follow-up with no memory says so plainly, never guesses")
    void resolveFollowUp_bareFollowUp_noMemory_saysSo() {
        AiRecommendationService.ResolvedIntent resolved =
                AiRecommendationService.resolveFollowUp("cheaper ones?",
                        AiRecommendationService.parseIntent("cheaper ones?"), null);

        assertThat(resolved.noContextReply()).contains("don't have a previous search");

        // A message that parses to a real intent is a fresh search
        // even with no memory — "what about Pune?" searches Pune.
        AiRecommendationService.ResolvedIntent pune =
                AiRecommendationService.resolveFollowUp("what about Pune?",
                        AiRecommendationService.parseIntent("what about Pune?"), null);
        assertThat(pune.noContextReply()).isNull();
        assertThat(pune.intent().city()).isEqualTo("Pune");
    }

    @Test
    @DisplayName("'Cheaper ones?' with memory but no previous list says so plainly")
    void resolveFollowUp_cheaper_noPreviousList_saysSo() {
        AiRecommendationService.ChatMemory mem = memory(
                new SearchIntent("FOOTBALL", "Lucknow", null, null), List.of());

        AiRecommendationService.ResolvedIntent resolved =
                AiRecommendationService.resolveFollowUp("cheaper ones?",
                        AiRecommendationService.parseIntent("cheaper ones?"), mem);

        assertThat(resolved.noContextReply()).contains("don't have a previous list");
    }

    @Test
    @DisplayName("'Same as last time' triggers on the usual phrasings, and nothing else")
    void isSameAsLastTime_triggers() {
        assertThat(AiRecommendationService.isSameAsLastTime("same as last time")).isTrue();
        assertThat(AiRecommendationService.isSameAsLastTime("book the same as last time")).isTrue();
        assertThat(AiRecommendationService.isSameAsLastTime("book my usual turf")).isTrue();
        assertThat(AiRecommendationService.isSameAsLastTime("find a football turf in Lucknow"))
                .isFalse();
        assertThat(AiRecommendationService.isSameAsLastTime("cheaper ones?")).isFalse();
    }

    @Test
    @DisplayName("Most recent booking is the latest date, ties broken by highest id")
    void mostRecentBooking_latestDateThenId() {
        List<BookingClient.PastBooking> bookings = List.of(
                new BookingClient.PastBooking(1L, 10L, 7L, "2026-11-08",
                        "18:00", "20:00", "CONFIRMED", 1000.0),
                new BookingClient.PastBooking(2L, 11L, 7L, "2026-11-10",
                        "18:00", "20:00", "CONFIRMED", 1400.0),
                new BookingClient.PastBooking(3L, 12L, 7L, "2026-11-10",
                        "20:00", "22:00", "CANCELLED", 1400.0));

        assertThat(AiRecommendationService.mostRecentBooking(bookings))
                .isPresent()
                .hasValueSatisfying(b -> assertThat(b.id()).isEqualTo(3L));
        assertThat(AiRecommendationService.mostRecentBooking(List.of())).isEmpty();
        assertThat(AiRecommendationService.mostRecentBooking(null)).isEmpty();
    }

    @Test
    @DisplayName("A booking inherits sport/city/date/time from session slots")
    void mergeBookingWithMemory_fillsSportCityOnly() {
        BookingIntent booking = AiRecommendationService.parseBookingIntent(
                "book the cheapest turf tomorrow 7pm", THURSDAY);
        AiRecommendationService.ChatMemory mem = memory(
                new SearchIntent("FOOTBALL", "Lucknow", null, null),
                List.of(turf(1L, "Cheap Turf", 500.0, null)));

        BookingIntent merged =
                AiRecommendationService.mergeBookingWithMemory(booking, mem);

        assertThat(merged.search().sport()).isEqualTo("FOOTBALL");
        assertThat(merged.search().city()).isEqualTo("Lucknow");
        assertThat(merged.date()).isEqualTo(LocalDate.of(2026, 11, 13));
        assertThat(merged.startTime()).isEqualTo(LocalTime.of(19, 0));
        assertThat(merged.namedArena()).isNull();

        // No memory: the booking is returned unchanged.
        assertThat(AiRecommendationService.mergeBookingWithMemory(booking, null))
                .isSameAs(booking);
    }

    @Test
    @DisplayName("Booking confirmation says the slot is HELD for payment, never 'booked'")
    void bookingConfirmationReply_holdNotBooked() {
        AiRecommendationService.ArenaSummary arena = turf(1L, "Forza Football", 450.0, null);
        BookingIntent booking = AiRecommendationService.parseBookingIntent(
                "book forza football tomorrow 7pm", THURSDAY);
        AiRecommendationService.SlotCheck check = new AiRecommendationService.SlotCheck(
                arena, LocalTime.of(19, 0), LocalTime.of(20, 0), true, false, false, null, null);
        // Since slice 1 a new booking is a PENDING hold: status
        // PENDING, paymentStatus UNPAID, hold until 15 minutes out.
        BookingClient.CreatedBooking created = new BookingClient.CreatedBooking(
                42L, 1L, 7L, "2026-11-13",
                "19:00", "20:00", "PENDING", 450.0, "UNPAID", null);

        String reply = AiRecommendationService.bookingConfirmationReply(
                arena, booking, check, created, 450.0);

        assertThat(reply).contains("Held for you! Forza Football");
        assertThat(reply).contains("booking #42");
        assertThat(reply).contains("status PENDING");
        assertThat(reply).contains("₹450");
        assertThat(reply).contains("held for 15 minutes");
        assertThat(reply).contains("My Bookings");
        assertThat(reply).doesNotContain("Booked!");
    }

    @Test
    @DisplayName("Booking confirmation with a null status prints no status, never 'null'")
    void bookingConfirmationReply_nullStatus_omitted() {
        AiRecommendationService.ArenaSummary arena = turf(1L, "Forza Football", 450.0, null);
        BookingIntent booking = AiRecommendationService.parseBookingIntent(
                "book forza football tomorrow 7pm", THURSDAY);
        AiRecommendationService.SlotCheck check = new AiRecommendationService.SlotCheck(
                arena, LocalTime.of(19, 0), LocalTime.of(20, 0), true, false, false, null, null);
        BookingClient.CreatedBooking created = new BookingClient.CreatedBooking(
                42L, 1L, 7L, "2026-11-13",
                "19:00", "20:00", null, 450.0, "UNPAID", null);

        String reply = AiRecommendationService.bookingConfirmationReply(
                arena, booking, check, created, 450.0);

        assertThat(reply).contains("booking #42");
        assertThat(reply).contains("Held for you!");
        assertThat(reply).doesNotContain("null");
        assertThat(reply).doesNotContain("status");
    }

    // ------------------------------------------------------------------
    // Policy answers, rating, ranking, empty-search alternatives
    // (2026-12-15). Policy replies are deterministic — the exact
    // server rules, never an LLM paraphrase.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Refund policy question gets the exact 12h rule")
    void policyReply_refund_exactRules() {
        String reply = AiRecommendationService.policyReply(
                "What is your refund policy?").orElseThrow();

        assertThat(reply).contains("12 hours or more", "full refund");
        assertThat(reply).contains("less than 12 hours", "50% refund");
        assertThat(reply).contains("can no longer be cancelled", "no refund");
        assertThat(reply).contains("My Bookings");
    }

    @Test
    @DisplayName("How to cancel + hold + payment questions get real instructions")
    void policyReply_cancelHoldPayment() {
        assertThat(AiRecommendationService.policyReply("How do I cancel my booking?")
                .orElseThrow()).contains("My Bookings", "Cancel button", "50% refund");
        assertThat(AiRecommendationService.policyReply("How long is the slot held for?")
                .orElseThrow()).contains("15 minutes", "PENDING", "released");
        assertThat(AiRecommendationService.policyReply("How do I pay for my booking?")
                .orElseThrow()).contains("My Bookings", "Pay now", "Razorpay", "15-minute");
        assertThat(AiRecommendationService.policyReply("How does booking work?")
                .orElseThrow()).contains("held for you for 15 minutes", "confirmed");
    }

    @Test
    @DisplayName("Search and booking messages are not hijacked by policy patterns")
    void policyReply_nonPolicy_empty() {
        assertThat(AiRecommendationService.policyReply(
                "find me a football turf in Lucknow under 600")).isEmpty();
        assertThat(AiRecommendationService.policyReply(
                "book me the cheapest football turf in Lucknow this Saturday 6-8pm")).isEmpty();
        assertThat(AiRecommendationService.policyReply("hello, how are you?")).isEmpty();
    }

    @Test
    @DisplayName("Local reply shows the real rating, and nothing for unrated arenas")
    void formatLocalReply_showsRatingOnlyWhenPresent() {
        List<ArenaSummary> arenas = List.of(
                new ArenaSummary(1L, "Forza Football", "Pune", "FOOTBALL", 450.0,
                        "06:00", "22:30", null, 4.85, 67),
                new ArenaSummary(2L, "Plain Turf", "Pune", "FOOTBALL", 500.0,
                        "06:00", "22:00", null));

        String reply = AiRecommendationService.formatLocalReply(
                new SearchIntent("FOOTBALL", "Pune", null, null), arenas);

        assertThat(reply).contains("★ 4.85 (67 reviews)");
        // Exactly one star line — the unrated arena gets none, never ★ 0.
        assertThat(reply.split("★", -1)).hasSize(2);
        assertThat(reply).doesNotContain("★ 0");
    }

    @Test
    @DisplayName("Best-rated ranking: rating desc, review-count tiebreak, unrated last")
    void rankByRating_order() {
        List<ArenaSummary> arenas = List.of(
                new ArenaSummary(1L, "Unrated Cheap", "Pune", "FOOTBALL", 300.0,
                        "06:00", "22:00", null),
                new ArenaSummary(2L, "Good Few Reviews", "Pune", "FOOTBALL", 900.0,
                        "06:00", "22:00", null, 4.7, 10),
                new ArenaSummary(3L, "Good Many Reviews", "Pune", "FOOTBALL", 800.0,
                        "06:00", "22:00", null, 4.7, 200),
                new ArenaSummary(4L, "Best", "Pune", "FOOTBALL", 1000.0,
                        "06:00", "22:00", null, 4.9, 5),
                new ArenaSummary(5L, "Unrated Pricey", "Pune", "FOOTBALL", 700.0,
                        "06:00", "22:00", null));

        assertThat(AiRecommendationService.rankByRating(arenas))
                .extracting(ArenaSummary::id)
                .containsExactly(4L, 3L, 2L, 1L, 5L);
        assertThat(AiRecommendationService.wantsBestRated(
                "show me the best rated turf in Pune")).isTrue();
        assertThat(AiRecommendationService.rankingNote(
                "best rated turf in Pune", arenas))
                .contains("best-rated first", "without a rating are listed last");
        assertThat(AiRecommendationService.rankingNote(
                "cheapest turf in Pune", arenas)).contains("cheapest first");
        // Nobody rated: the note admits it instead of faking a ranking.
        assertThat(AiRecommendationService.rankingNote("best rated?",
                List.of(arenas.get(0)))).contains("None of these arenas has a rating");
    }

    @Test
    @DisplayName("Empty search suggests only cities/sports that really exist")
    void emptySearchSuggestion_realAlternatives() {
        List<ArenaSummary> all = List.of(
                new ArenaSummary(1L, "City Badminton Hall", "Varanasi", "BADMINTON",
                        300.0, "07:00", "21:00", null),
                new ArenaSummary(2L, "Sports Arena Mumbai", "Mumbai", "BOTH",
                        800.0, "05:00", "23:00", null),
                new ArenaSummary(3L, "Glory Turf", "Lucknow", "FOOTBALL",
                        900.0, "06:00", "23:59", null));

        // Badminton in Lucknow: none there — Varanasi + Mumbai (BOTH) have it.
        String bySport = AiRecommendationService.emptySearchSuggestion(
                new SearchIntent("BADMINTON", "Lucknow", null, null), all);
        assertThat(bySport).contains("badminton arenas exist in Mumbai, Varanasi");
        assertThat(bySport).contains("in Lucknow there is football");

        // Budget filtered everything out: cheapest real price named.
        String byPrice = AiRecommendationService.emptySearchSuggestion(
                new SearchIntent(null, null, 100.0, null), all);
        assertThat(byPrice).contains("cheapest arena overall is ₹300/hr");

        assertThat(AiRecommendationService.emptySearchSuggestion(
                new SearchIntent("BADMINTON", "Lucknow", null, null), List.of())).isEmpty();
    }

    // ------------------------------------------------------------------
    // Session slot memory (2026-12-15 screenshot regression).
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Compact dates parse: 15dec, 15th Dec, Dec15; past day/month rolls to next year")
    void parseDate_compactAndRollover() {
        LocalDate dec14 = LocalDate.of(2026, 12, 14);
        assertThat(AiRecommendationService.parseBookingIntent(
                "book for 6 am morning 15 dec", dec14).date())
                .isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(AiRecommendationService.parseBookingIntent(
                "6 am and 15dec", dec14).date()).isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book on 15th December 6am", dec14).date())
                .isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book Dec15 6am", dec14).date()).isEqualTo(LocalDate.of(2026, 12, 15));
        // No year given and already passed this year: next occurrence.
        assertThat(AiRecommendationService.parseBookingIntent(
                "book on 2 Jan 6am", LocalDate.of(2026, 12, 15)).date())
                .isEqualTo(LocalDate.of(2027, 1, 2));
        assertThat(AiRecommendationService.parseBookingIntent(
                "book for 6 am morning 15 dec", dec14).startTime())
                .isEqualTo(LocalTime.of(6, 0));
    }

    @Test
    @DisplayName("Confirmation synonyms and numbered choices parse; lookalikes do not confirm")
    void confirmationAndChoiceParsing() {
        for (String yes : List.of("Book", "book it", "confirm", "yes", "ok", "go ahead")) {
            assertThat(AiRecommendationService.isConfirmation(yes)).isTrue();
        }
        assertThat(AiRecommendationService.isConfirmation("book a badminton court")).isFalse();
        assertThat(AiRecommendationService.isConfirmation("yes but cheaper")).isFalse();
        assertThat(AiRecommendationService.parseChoice("2")).isEqualTo(2);
        assertThat(AiRecommendationService.parseChoice("option 3.")).isEqualTo(3);
        assertThat(AiRecommendationService.parseChoice("book 2 slots")).isNull();
    }

    @Test
    @DisplayName("Replies are plain text: markdown tables and bold are stripped")
    void cleanReply_stripsMarkdown() {
        String cleaned = AiRecommendationService.cleanReply(
                "**NXT Gen**\n| Arena | Rate |\n|---|---|\n| **PrimePlay** | ₹800/hr |");
        assertThat(cleaned).doesNotContain("**", "|", "---");
        assertThat(cleaned).contains("NXT Gen", "PrimePlay - ₹800/hr");
    }

    @Test
    @DisplayName("Screenshot sequence: slots remembered, summary, Book creates the hold")
    void multiTurn_screenshotSequence_createsHold() {
        BookingClient bookingClient = org.mockito.Mockito.mock(BookingClient.class);
        org.mockito.Mockito.when(bookingClient.getBookedSlots(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(reactor.core.publisher.Mono.just(List.of()));
        org.mockito.Mockito.when(bookingClient.createBooking(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(reactor.core.publisher.Mono.just(
                        new BookingClient.CreatedBooking(99L, 11L, 7L, "2026-12-15",
                                "06:00", "07:00", "PENDING", 700.0, "UNPAID", null)));
        ArenaSummary nxt = new ArenaSummary(11L, "NXT Gen Arena", "Lucknow", "FOOTBALL",
                700.0, "05:00", "23:59", "5-a-side", 4.5, 65);
        AiRecommendationService service = new AiRecommendationService(
                org.springframework.web.reactive.function.client.WebClient.builder(),
                "", "openai/gpt-oss-20b", "http://localhost:8082", bookingClient) {
            @Override
            public reactor.core.publisher.Mono<List<ArenaSummary>> findArenas(
                    SearchIntent intent) {
                return reactor.core.publisher.Mono.just(List.of(nxt));
            }
        };
        service.setNowSupplier(() -> java.time.LocalDateTime.of(2026, 12, 15, 0, 57));

        String r1 = service.answer("book for 6 am morning 15 dec", 7L, "sess-1")
                .block().text();
        assertThat(r1).contains("15 December 2026", "06:00-07:00");
        assertThat(r1).contains("sport and city");

        String r2 = service.answer("lucknow, football nxt gen", 7L, "sess-1")
                .block().text();
        // Date/time from turn 1 are remembered, not re-asked.
        assertThat(r2).contains("Ready to book: NXT Gen Arena",
                "15 December 2026", "06:00-07:00", "₹700");
        assertThat(r2).doesNotContain("Drop a date", "**", "|");

        String r3 = service.answer("6 am and 15dec", 7L, "sess-1").block().text();
        assertThat(r3).contains("Ready to book: NXT Gen Arena");
        assertThat(r3).doesNotContain("**", "|");

        String r4 = service.answer("Book", 7L, "sess-1").block().text();
        assertThat(r4).contains("Held for you!", "booking #99", "15 minutes",
                "My Bookings");
        org.mockito.Mockito.verify(bookingClient).createBooking(
                11L, LocalDate.of(2026, 12, 15),
                LocalTime.of(6, 0), LocalTime.of(7, 0), 7L);
    }

    @Test
    @DisplayName("Ambiguous list: numbered pick is remembered, then confirm books it")
    void multiTurn_numberedChoice() {
        BookingClient bookingClient = org.mockito.Mockito.mock(BookingClient.class);
        org.mockito.Mockito.when(bookingClient.getBookedSlots(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(reactor.core.publisher.Mono.just(List.of()));
        org.mockito.Mockito.when(bookingClient.createBooking(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(reactor.core.publisher.Mono.just(
                        new BookingClient.CreatedBooking(100L, 12L, 7L, "2026-12-16",
                                "18:00", "20:00", "PENDING", 1600.0, "UNPAID", null)));
        ArenaSummary a = new ArenaSummary(11L, "NXT Gen Arena", "Lucknow", "FOOTBALL",
                700.0, "05:00", "23:59", null, 4.5, 65);
        ArenaSummary b = new ArenaSummary(12L, "PrimePlay", "Lucknow", "FOOTBALL",
                800.0, "06:00", "23:00", null, 5.0, 58);
        AiRecommendationService service = new AiRecommendationService(
                org.springframework.web.reactive.function.client.WebClient.builder(),
                "", "openai/gpt-oss-20b", "http://localhost:8082", bookingClient) {
            @Override
            public reactor.core.publisher.Mono<List<ArenaSummary>> findArenas(
                    SearchIntent intent) {
                return reactor.core.publisher.Mono.just(List.of(a, b));
            }
        };
        service.setNowSupplier(() -> java.time.LocalDateTime.of(2026, 12, 15, 10, 0));

        String r1 = service.answer("football in Lucknow tomorrow 6-8pm", 7L, "sess-2")
                .block().text();
        assertThat(r1).contains("1. NXT Gen Arena", "2. PrimePlay");
        String r2 = service.answer("2", 7L, "sess-2").block().text();
        assertThat(r2).contains("Ready to book: PrimePlay", "18:00-20:00");
        String r3 = service.answer("yes", 7L, "sess-2").block().text();
        assertThat(r3).contains("Held for you!", "booking #100");
    }

    @Test
    @DisplayName("Past date is rejected and other slots are kept")
    void multiTurn_pastDateRejected() {
        BookingClient bookingClient = org.mockito.Mockito.mock(BookingClient.class);
        AiRecommendationService service = new AiRecommendationService(
                org.springframework.web.reactive.function.client.WebClient.builder(),
                "", "openai/gpt-oss-20b", "http://localhost:8082", bookingClient);
        service.setNowSupplier(() -> java.time.LocalDateTime.of(2026, 12, 15, 10, 0));
        String reply = service.answer("book football in Lucknow yesterday 7pm", 7L, "s3")
                .block().text();
        assertThat(reply).contains("already passed");
        org.mockito.Mockito.verifyNoInteractions(bookingClient);
    }

}
