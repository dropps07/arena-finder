package com.arenafinder.ai.service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.arenafinder.ai.service.BookingClient.BookedSlot;

/** Deterministic policy answers and ranking notes. Policy text comes from the real booking rules, never an LLM paraphrase. Extracted 2026-12-15 without behaviour change. */
final class PolicyReplies {

    private PolicyReplies() {
    }

    // "Same as last time": the user wants their most recent booking
    // looked up. "my usual" covers "book my usual turf".
    static final Pattern SAME_AS_LAST_TIME_PATTERN = Pattern.compile(
            "\\b(same as last time|same as before|like last time|my usual|my last booking)\\b");

    // --- Policy questions (2026-12-15) ------------------------------
    // Refund / cancellation / hold / payment questions are answered
    // DETERMINISTICALLY from the real rules (booking-service slice
    // 1 + slice 5), before Groq and before arena search: an LLM
    // paraphrase of a refund policy is how users get promised a
    // refund the server will not give. Patterns are deliberately
    // question-shaped so a booking request that merely mentions
    // payment ("book X, I'll pay now") is not hijacked.
    static final Pattern REFUND_PATTERN = Pattern.compile("\\b(refund|paisa wapas|paise wapas|refund milega)");

    static final Pattern CANCEL_POLICY_PATTERN = Pattern.compile(
            "\\b(cancellation policy|cancel policy|how (do|can) i cancel|how to cancel"
                    + "|can i cancel|cancelling|cancel my booking|cancel a booking"
                    + "|cancel the booking|cancel booking|cancel kaise|cancel karna)\\b");

    static final Pattern HOLD_PATTERN = Pattern.compile(
            "\\b(15[ -]?min|payment hold|what is (a |the )?hold"
                    + "|hold (expire|expiry|duration|time|last)|how long.*(hold|held)"
                    + "|what happens.*(hold|held|expire)|slot (is )?held|held for)\\b");

    static final Pattern PAYMENT_PATTERN = Pattern.compile(
            "\\b(how (do|can) i pay|how to pay|when (do|should) i pay|payment (work|works|method|methods|options)"
                    + "|pay for (my|the) booking|complete (the )?payment|make (the )?payment|payment kaise|pay kaise)\\b");

    static final Pattern HOW_BOOKING_WORKS_PATTERN = Pattern.compile(
            "\\b(how (does|do) booking(s)? work|how to book|how (do|can) i book|booking kaise)\\b");

    // Ranking requests: "best rated" sorts by real rating (unrated
    // last — never treated as 0-star venues, just unknown);
    // "cheapest" sorts by price. Both add an explicit note saying
    // which order the list is in.
    static final Pattern BEST_RATED_PATTERN = Pattern.compile(
            "\\b(best[ -]?rated|highest[ -]?rated|top[ -]?rated|best rating|highest rating|sabse best|best wala)\\b");

    static final Pattern CHEAPEST_PATTERN = Pattern.compile(
            "\\b(cheapest|lowest price|cheapest first|sort by price|sabse sasta|sasta wala)\\b");

    static boolean isSameAsLastTime(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        return SAME_AS_LAST_TIME_PATTERN.matcher(msg).find();
    }

    /** The policy answer for this message, or empty if it is not a policy question. Pure. */
    static Optional<String> policyReply(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        boolean refund = REFUND_PATTERN.matcher(msg).find();
        boolean cancel = CANCEL_POLICY_PATTERN.matcher(msg).find();
        boolean hold = HOLD_PATTERN.matcher(msg).find();
        boolean payment = PAYMENT_PATTERN.matcher(msg).find();
        boolean howBooking = HOW_BOOKING_WORKS_PATTERN.matcher(msg).find();
        if (!refund && !cancel && !hold && !payment && !howBooking) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        if (howBooking) {
            sb.append("Here's how booking works: pick an arena and a slot (here in chat, "
                    + "or with the \"Book a slot\" button on the arena's page) and the slot is "
                    + "held for you for 15 minutes. Pay from My Bookings within those "
                    + "15 minutes and the booking is confirmed; if the hold expires unpaid, "
                    + "the slot is released and you book it again.\n\n");
        }
        if (hold && !howBooking) {
            sb.append("When you book, the slot is held for 15 minutes (status PENDING) — "
                    + "it is not confirmed yet. Complete the payment from My Bookings "
                    + "(\"Pay now\") before the hold expires and the booking becomes "
                    + "CONFIRMED. If the 15 minutes run out unpaid, the hold is cancelled "
                    + "automatically and the slot is released for others.\n\n");
        }
        if (payment) {
            sb.append("Payment happens from My Bookings: open the held booking and tap "
                    + "\"Pay now\" — that opens the Razorpay checkout for the booking "
                    + "amount. Pay within the 15-minute hold and the booking is confirmed "
                    + "straight away. I can't take payment here in chat.\n\n");
        }
        if (cancel || refund) {
            sb.append("To cancel, go to My Bookings and use the Cancel button on the "
                    + "booking — I can't cancel it from chat. The button shows your refund "
                    + "before you confirm.\n\n"
                    + "Refund policy for a paid booking:\n"
                    + "- Cancel 12 hours or more before the slot starts: full refund.\n"
                    + "- Cancel less than 12 hours before the slot starts: 50% refund.\n"
                    + "- Once the slot has started, the booking can no longer be cancelled "
                    + "and there is no refund.\n"
                    + "Cancelling an unpaid hold just frees the slot — nothing was paid, "
                    + "so there is nothing to refund. Refunds are issued through Razorpay "
                    + "when you cancel; how long your bank takes to show it is up to them.");
        }
        return Optional.of(sb.toString().trim());
    }

    static boolean wantsBestRated(String message) {
        return BEST_RATED_PATTERN.matcher(message == null ? "" : message.toLowerCase()).find();
    }

    static boolean wantsCheapest(String message) {
        return CHEAPEST_PATTERN.matcher(message == null ? "" : message.toLowerCase()).find();
    }

    /**
     * Best-rated first: rating descending, ties by review count
     * descending then price ascending. Arenas with NO rating go
     * last (unknown is not 0 stars) in price order. Pure.
     */
    static List<AiRecommendationService.ArenaSummary> rankByRating(List<AiRecommendationService.ArenaSummary> arenas) {
        List<AiRecommendationService.ArenaSummary> ranked = new ArrayList<>(arenas == null ? List.of() : arenas);
        ranked.sort(Comparator
                .comparing((AiRecommendationService.ArenaSummary a) -> a.rating() == null)
                .thenComparing(Comparator.comparing(
                        (AiRecommendationService.ArenaSummary a) -> a.rating() == null ? 0.0 : a.rating()).reversed())
                .thenComparing(Comparator.comparingInt(
                        (AiRecommendationService.ArenaSummary a) -> a.reviewCount() == null ? 0 : a.reviewCount()).reversed())
                .thenComparingDouble(AiRecommendationService.ArenaSummary::pricePerHour));
        return ranked;
    }

    /** Cheapest first, ties by name so the order is stable. Pure. */
    static List<AiRecommendationService.ArenaSummary> rankByPrice(List<AiRecommendationService.ArenaSummary> arenas) {
        List<AiRecommendationService.ArenaSummary> ranked = new ArrayList<>(arenas == null ? List.of() : arenas);
        ranked.sort(Comparator.comparingDouble(AiRecommendationService.ArenaSummary::pricePerHour)
                .thenComparing(AiRecommendationService.ArenaSummary::name,
                        Comparator.nullsLast(String::compareToIgnoreCase)));
        return ranked;
    }

    /**
     * The note naming the order the list is in — and, for
     * best-rated, admitting when some/all arenas have no rating
     * instead of implying the order means more than it does.
     * Null when no ranking was asked for or the list is empty.
     */
    static String rankingNote(String message, List<AiRecommendationService.ArenaSummary> arenas) {
        if (arenas == null || arenas.isEmpty()) {
            return null;
        }
        if (wantsBestRated(message)) {
            long rated = arenas.stream().filter(a -> a.rating() != null).count();
            if (rated == 0) {
                return "None of these arenas has a rating yet, so I can't rank them "
                        + "best-rated — they're listed cheapest first instead.";
            }
            String note = "Ranked best-rated first (★ rating, then review count)";
            if (rated < arenas.size()) {
                note += "; arenas without a rating are listed last";
            }
            return note + ".";
        }
        if (wantsCheapest(message)) {
            return "Ranked cheapest first.";
        }
        return null;
    }

    /**
     * "★ 4.71 (78 reviews)", or null when the arena has no real
     * rating. Shown exactly as stored (trailing zero trimmed) to
     * match the frontend card — one-decimal rounding made the two
     * disagree on 4.85 (Java 4.9 vs JS toFixed 4.8).
     */
    static String ratingText(AiRecommendationService.ArenaSummary arena) {
        if (arena == null || arena.rating() == null) {
            return null;
        }
        String value = String.format(Locale.ENGLISH, "%.2f", arena.rating());
        if (value.endsWith("0")) {
            value = value.substring(0, value.length() - 1);
        }
        String stars = "★ " + value;
        return arena.reviewCount() != null
                ? stars + " (" + arena.reviewCount() + " reviews)"
                : stars;
    }

    /**
     * For an empty search: what DOES exist, from the full real
     * arena list — cities with the requested sport, sports in the
     * requested city, or the cheapest real price when a budget
     * filtered everything out. Built only from {@code all}; empty
     * string when there is nothing honest to suggest. Pure.
     */
    static String emptySearchSuggestion(AiRecommendationService.SearchIntent intent, List<AiRecommendationService.ArenaSummary> all) {
        if (all == null || all.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        if (intent.sport() != null) {
            List<String> cities = all.stream()
                    .filter(a -> intent.sport().equals(a.sport()) || "BOTH".equals(a.sport()))
                    .map(AiRecommendationService.ArenaSummary::city)
                    .filter(Objects::nonNull)
                    .distinct().sorted().toList();
            if (!cities.isEmpty()) {
                parts.add(intent.sport().toLowerCase() + " arenas exist in "
                        + String.join(", ", cities));
            }
        }
        if (intent.city() != null) {
            List<String> sports = all.stream()
                    .filter(a -> intent.city().equalsIgnoreCase(a.city()))
                    .map(a -> "BOTH".equals(a.sport()) ? "football and badminton"
                            : a.sport() == null ? null : a.sport().toLowerCase())
                    .filter(Objects::nonNull)
                    .distinct().sorted().toList();
            if (!sports.isEmpty()) {
                parts.add("in " + intent.city() + " there is " + String.join(", ", sports));
            }
        }
        if (parts.isEmpty() && intent.maxPrice() != null) {
            double cheapest = all.stream()
                    .mapToDouble(AiRecommendationService.ArenaSummary::pricePerHour).min().orElse(0);
            parts.add("the cheapest arena overall is " + ReplyFormatter.money(cheapest) + "/hr");
        }
        if (parts.isEmpty()) {
            List<String> cities = all.stream()
                    .map(AiRecommendationService.ArenaSummary::city)
                    .filter(Objects::nonNull)
                    .distinct().sorted().toList();
            if (!cities.isEmpty()) {
                parts.add("arenas exist in " + String.join(", ", cities));
            }
        }
        return parts.isEmpty() ? ""
                : " Nearest alternative from what we actually have: "
                        + String.join("; ", parts) + ".";
    }
}
