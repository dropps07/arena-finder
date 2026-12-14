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

/** Plain-text reply formatting: no markdown, no emoji, only real arena data. Extracted 2026-12-15 without behaviour change. */
final class ReplyFormatter {

    private ReplyFormatter() {
    }

    static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH);

    static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * Plain-text guard for every reply: no markdown bold, no table
     * pipes, no emoji — chat bubbles render text literally, so a
     * markdown table arrives as raw "|" lines (screenshot bug).
     * The deterministic engine owns every reply now; this is the
     * belt-and-braces if any path ever produces markup again.
     */
    static String cleanReply(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            String cleaned = line.replace("**", "").replace("__", "").trim();
            if (cleaned.matches("[|:\\- ]+") && cleaned.contains("-")) {
                continue; // markdown table separator row
            }
            if (cleaned.startsWith("|") && cleaned.endsWith("|")) {
                cleaned = cleaned.substring(1, cleaned.length() - 1)
                        .replace("|", " - ").replaceAll("\\s+", " ").trim();
            }
            cleaned = cleaned.replaceAll(
                    "[\\uD83C-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\uFE0F]", "")
                    .replaceAll(" {2,}", " ").trim();
            out.append(cleaned).append("\n");
        }
        return out.toString().replaceAll("\n{3,}", "\n\n").trim();
    }

    /** "Got it: NXT Gen Arena, Monday 15 December 2026, 06:00-07:00. " */
    static String knownSummary(AiRecommendationService.BookingSlots s) {
        List<String> parts = new ArrayList<>();
        if (s.arena() != null) {
            parts.add(s.arena().name());
        } else if (s.sport() != null || s.city() != null) {
            parts.add((s.sport() == null ? "" : s.sport().toLowerCase() + " ")
                    + (s.city() == null ? "" : "in " + s.city()));
        }
        if (s.date() != null) {
            parts.add(formatDate(s.date()));
        }
        if (s.startTime() != null) {
            parts.add(formatSlot(s.startTime(), s.endTime()));
        } else if (s.timeWord() != null) {
            parts.add(s.timeWord());
        }
        return parts.isEmpty() ? "" : "Got it: " + String.join(", ", parts).trim() + ". ";
    }

    /** Asks only for slots not yet known. */
    static String askMissing(AiRecommendationService.BookingSlots s) {
        List<String> missing = new ArrayList<>();
        if (s.arena() == null && s.sport() == null && s.city() == null) {
            missing.add("a sport and city (for example, football in Lucknow)");
        }
        if (s.date() == null) {
            missing.add("a day (for example, tomorrow, or 15 Dec)");
        }
        if (s.startTime() == null && s.timeWord() == null) {
            missing.add("a time (for example, 6am, or 6-8pm)");
        }
        if (missing.isEmpty()) {
            return knownSummary(s) + "Reply \"book\" to confirm.";
        }
        return knownSummary(s) + "I still need " + String.join("; ", missing) + ".";
    }

    static String numberedList(List<AiRecommendationService.ArenaSummary> arenas) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arenas.size(); i++) {
            AiRecommendationService.ArenaSummary a = arenas.get(i);
            sb.append(i + 1).append(". ").append(a.name())
                    .append(" (").append(a.sport().toLowerCase()).append(", ")
                    .append(a.city()).append(") - ").append(money(a.pricePerHour()))
                    .append("/hr, open ").append(a.openTime()).append("-").append(a.closeTime());
            String rating = PolicyReplies.ratingText(a);
            if (rating != null) {
                sb.append(", ").append(rating);
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /** Local reply built only from real arenas — never invented ones. Pure function. */
    public static String formatLocalReply(AiRecommendationService.SearchIntent intent, List<AiRecommendationService.ArenaSummary> arenas) {
        return formatLocalReply(intent, arenas, null);
    }

    /**
     * Same reply, with the follow-up context line first when the
     * message inherited anything from the last search ("Same
     * search as before — football in Lucknow"), and the honest
     * group-size line when a group size was given. Both lines are
     * built only from real data.
     */
    public static String formatLocalReply(AiRecommendationService.SearchIntent intent, List<AiRecommendationService.ArenaSummary> arenas,
            String contextNote) {
        StringBuilder sb = new StringBuilder();
        if (contextNote != null) {
            sb.append(contextNote).append("\n\n");
        }
        if (arenas == null || arenas.isEmpty()) {
            sb.append("I couldn't find a matching arena right now. ");
            if (intent.sport() != null) {
                sb.append("I looked for ").append(intent.sport().toLowerCase()).append(" ");
            }
            if (intent.city() != null) {
                sb.append("in ").append(intent.city()).append(" ");
            }
            sb.append("— try a different sport or city, or check the Discover page for the full list.");
            return sb.toString();
        }
        sb.append("Here is what I found for you:\n\n");
        sb.append(numberedList(arenas));
        String groupNote = IntentParser.groupSizeNote(intent, arenas);
        if (groupNote != null) {
            sb.append("\n\n").append(groupNote);
        }
        sb.append("\n\nReply with a number to pick one, then tell me a date "
                + "and time and I can hold the slot for you.");
        return sb.toString();
    }

    static String wordExplanation(String word) {
        return switch (word) {
            case "morning" -> ", the first slot after opening";
            case "afternoon" -> ", from 12:00";
            default -> ", from 18:00";
        };
    }

    static String formatDate(LocalDate date) {
        return date.format(DATE_FMT);
    }

    /** The reply after a booking is really created. The status comes
     *  from the Booking Service's own response (CreatedBooking.status),
     *  never invented here — so the user sees the booking's actual
     *  state and can check it under My Bookings. A null status is
     *  omitted rather than printed as "null". (§13 D)
     *
     *  Since slice 1 a new booking is a PENDING hold, not a
     *  confirmation: the reply says the slot is HELD for 15 minutes
     *  and the user must pay from My Bookings to confirm it. It never
     *  says "Booked!" — claiming a booking before payment would be
     *  the AI bypassing payment. */
    static String bookingConfirmationReply(AiRecommendationService.ArenaSummary arena, AiRecommendationService.BookingIntent bi,
            AiRecommendationService.SlotCheck check, BookingClient.CreatedBooking created, double total) {
        String status = created.status() == null ? "" : ", status " + created.status();
        return "Held for you! " + arena.name() + " on " + formatDate(bi.date()) + ", "
                + formatSlot(check.start(), check.end()) + " — "
                + money(created.totalPrice() == null ? total : created.totalPrice())
                + " (booking #" + created.id() + status + "). The slot is held for "
                + "15 minutes — please complete the payment from My Bookings to confirm it. "
                + "If the hold expires before you pay, the slot is released and you'll "
                + "need to book it again.";
    }

    static String formatSlot(LocalTime start, LocalTime end) {
        return start.format(TIME_FMT) + "-" + end.format(TIME_FMT);
    }

    static String money(double value) {
        if (value == Math.floor(value)) {
            return "₹" + (long) value;
        }
        return "₹" + String.format(Locale.ENGLISH, "%.2f", value);
    }

    static double totalPrice(AiRecommendationService.ArenaSummary arena, LocalTime start, LocalTime end) {
        double hours = Duration.between(start, end).toMinutes() / 60.0;
        return Math.round(arena.pricePerHour() * hours * 100.0) / 100.0;
    }
}
