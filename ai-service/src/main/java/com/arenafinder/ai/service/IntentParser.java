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
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.arenafinder.ai.service.BookingClient.BookedSlot;

/** Deterministic intent/date/time/arena-name parsing (English + Hinglish). Pure functions, extracted from AiRecommendationService 2026-12-15 without behaviour change. */
final class IntentParser {

    private IntentParser() {
    }

    // Budget: "under 800", "max 1k", "budget 800", "800 tak",
    // "800 ke andar", "1.5k se kam" (Hinglish, 2026-12-15).
    static final Pattern MAX_PRICE_PATTERN = Pattern.compile(
            "(?:under|below|less than|max(?:imum)?|budget|upto|up to|within)\\s*"
                    + "(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)(k)?\\b");

    static final Pattern MAX_PRICE_HINGLISH_PATTERN = Pattern.compile(
            "(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)(k)?\\s*"
                    + "(?:tak|ke andar|se kam|rupees? tak)\\b");

    // Group size: "for 10 people", "we are 8", "group of 12",
    // "10 of us", "8 players". The number must come with a
    // people-word, so "under 600" or "6-8pm" never parse as a
    // group size. 1–50 only — anything bigger is not a group.
    static final Pattern GROUP_OF_PATTERN =
            Pattern.compile("\\b(?:group|team)\\s+of\\s+(\\d+)\\b");

    static final Pattern FOR_N_PEOPLE_PATTERN =
            Pattern.compile("\\bfor\\s+(\\d+)\\s+(?:people|players|friends)\\b");

    static final Pattern WE_ARE_N_PATTERN =
            Pattern.compile("\\bwe\\s+are\\s+(\\d+)\\b");

    static final Pattern N_OF_US_PATTERN =
            Pattern.compile("\\b(\\d+)\\s+of\\s+us\\b");

    static final Pattern N_PLAYERS_PATTERN =
            Pattern.compile("\\b(\\d+)\\s+players?\\b");

    // Hinglish group size: "10 log", "hum 8 hain", "8 bande".
    static final Pattern HINGLISH_GROUP_PATTERNS = Pattern.compile(
            "\\b(?:hum|ham)\\s+(\\d+)\\b|\\b(\\d+)\\s+(?:log|bande|jan)\\b");

    /** "<n>-a-side" formats in a facilities string ("6-a-side; box cricket"). */
    static final Pattern FORMAT_PATTERN =
            Pattern.compile("(\\d+)\\s*-a-side");

    // A bare follow-up with no previous search behind it: "cheaper
    // ones?", "what about ...?", "any ... there?", "same as ...".
    // Only used when the message parses to NO intent at all and
    // there is no memory — then the reply says so plainly.
    static final Pattern BARE_FOLLOW_UP_PATTERN = Pattern.compile(
            "\\b(cheaper|what about|there\\b|same as|any more|other ones|else|again)\\b");

    static final Pattern ISO_DATE_PATTERN =
            Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");

    // "15 dec", "15dec" and "15th December" all parse — users type
    // the compact form in chat (screenshot 2026-12-15).
    static final Pattern DAY_MONTH_PATTERN =
            Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)?\\s*(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\b");

    static final Pattern MONTH_DAY_PATTERN =
            Pattern.compile("\\b(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\s*(\\d{1,2})(?:st|nd|rd|th)?\\b");

    static final Pattern THIS_NEXT_WEEKDAY_PATTERN = Pattern.compile(
            "\\b(this|next)\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b");

    static final Pattern WEEKDAY_PATTERN = Pattern.compile(
            "\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b");

    /** Range with a meridiem on the second time ("6-8pm") or the first ("6pm-8"). */
    static final Pattern RANGE_PM_SECOND =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\s*(?:-|–|—|to)\\s*(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b");

    static final Pattern RANGE_PM_FIRST =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\s*(?:-|–|—|to)\\s*(\\d{1,2})(?::(\\d{2}))?\\b");

    /** Bare range, no meridiem at all ("6-8") — read as pm, the usual turf-booking hour. */
    static final Pattern RANGE_BARE =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(?:-|–|—)\\s*(\\d{1,2})(?::(\\d{2}))?\\b");

    static final Pattern SINGLE_MERIDIEM =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b");

    static final Pattern SINGLE_24H =
            Pattern.compile("\\b(\\d{1,2}):(\\d{2})\\b");

    // Hinglish times: "kal subah 6 baje", "shaam 7 baje",
    // "6 se 8 baje shaam", "6 baje shaam ko".
    static final Pattern BAJE_RANGE = Pattern.compile(
            "(\\d{1,2})(?::(\\d{2}))?\\s*(?:se|-|–|—|to)\\s*(\\d{1,2})(?::(\\d{2}))?\\s*baje"
                    + "(?:\\s*(subah|shaam|sham|dopahar|raat))?\\b");

    static final Pattern BAJE_SINGLE = Pattern.compile(
            "(?:(subah|shaam|sham|dopahar|raat)\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*baje"
                    + "(?:\\s*(subah|shaam|sham|dopahar|raat))?(?:\\s+ko)?\\b");

    /** A structured reading of a free-text message. Pure function — unit-testable. */
    public static AiRecommendationService.SearchIntent parseIntent(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        String sport = null;
        // Box cricket is played on the football turf: the turf is
        // the bookable unit, so "cricket" / "box cricket" maps to
        // FOOTBALL and box cricket stays a facilities tag (§13 B).
        // It is NOT a sport of its own — the backend has no CRICKET
        // enum value, and offering one would 500 (see CHANGES.md §1.5).
        if (msg.contains("football") || msg.contains("footbal") || msg.contains("futball")
                || msg.contains("soccer") || msg.contains("turf")
                || msg.contains("cricket")) {
            sport = "FOOTBALL";
        } else if (msg.contains("badminton") || msg.contains("badmintan")
                || msg.contains("court") || msg.contains("shuttle")) {
            sport = "BADMINTON";
        }
        String city = null;
        if (msg.contains("varanasi") || msg.contains("banaras")) {
            city = "Varanasi";
        } else if (msg.contains("mumbai") || msg.contains("andheri") || msg.contains("bombay")) {
            city = "Mumbai";
        } else if (msg.contains("lucknow") || msg.contains("lucknw")
                || msg.matches(".*\\blko\\b.*")) {
            city = "Lucknow";
        } else if (msg.contains("pune") || msg.contains("poona")) {
            city = "Pune";
        } else if (msg.contains("bangalore") || msg.contains("banglore")
                || msg.contains("bengaluru") || msg.matches(".*\\bblr\\b.*")) {
            city = "Bangalore";
        }
        return new AiRecommendationService.SearchIntent(sport, city, parseMaxPrice(msg), parseGroupSize(msg));
    }

    /** "under 800", "max 1k", "800 tak", "1.5k ke andar". Null when none. */
    static Double parseMaxPrice(String msg) {
        for (Pattern pattern : List.of(MAX_PRICE_PATTERN, MAX_PRICE_HINGLISH_PATTERN)) {
            Matcher m = pattern.matcher(msg);
            if (m.find()) {
                try {
                    double value = Double.parseDouble(m.group(1));
                    if (m.group(2) != null) {
                        value *= 1000;
                    }
                    return value;
                } catch (NumberFormatException ignored) {
                    // a price we cannot parse is ignored, not fatal
                }
            }
        }
        return null;
    }

    /** "for 10 people" / "we are 8" / "group of 12" / "10 of us" / "8 players". Null when none. */
    static Integer parseGroupSize(String msg) {
        Matcher hinglish = HINGLISH_GROUP_PATTERNS.matcher(msg);
        if (hinglish.find()) {
            String n = hinglish.group(1) != null ? hinglish.group(1) : hinglish.group(2);
            int value = Integer.parseInt(n);
            if (value >= 1 && value <= 50) {
                return value;
            }
        }
        for (Pattern p : List.of(GROUP_OF_PATTERN, FOR_N_PEOPLE_PATTERN,
                WE_ARE_N_PATTERN, N_OF_US_PATTERN, N_PLAYERS_PATTERN)) {
            Matcher m = p.matcher(msg);
            if (m.find()) {
                try {
                    int n = Integer.parseInt(m.group(1));
                    if (n >= 1 && n <= 50) {
                        return n;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through to the next pattern
                }
            }
        }
        return null;
    }

    /** The distinct formats an arena lists, smallest first ("6-a-side; 11-a-side" → [6, 11]). */
    static List<Integer> parseFormats(String facilities) {
        if (facilities == null || facilities.isBlank()) {
            return List.of();
        }
        return FORMAT_PATTERN.matcher(facilities.toLowerCase()).results()
                .map(m -> Integer.parseInt(m.group(1)))
                .distinct()
                .sorted()
                .toList();
    }

    /** Smallest listed format that fits the group, or null when none does. */
    static Integer bestFormatForGroup(List<Integer> formats, int groupSize) {
        return formats.stream()
                .filter(f -> f >= groupSize)
                .min(Integer::compareTo)
                .orElse(null);
    }

    /**
     * Ranks arenas for a group: first the ones with a listed format
     * big enough (smallest sufficient format first, then cheapest),
     * then the ones with NO format info at all (cheapest first —
     * they might fit, we just do not know), last the ones whose
     * formats are all too small (cheapest first). No arena is ever
     * dropped — a too-small or unknown arena is still listed, with
     * the group-size note in the reply saying exactly why it ranks
     * where it does. Null group size keeps the input order.
     */
    static List<AiRecommendationService.ArenaSummary> rankForGroup(List<AiRecommendationService.ArenaSummary> arenas, Integer groupSize) {
        if (groupSize == null || arenas == null) {
            return arenas == null ? List.of() : arenas;
        }
        Comparator<AiRecommendationService.ArenaSummary> byPrice = Comparator.comparingDouble(AiRecommendationService.ArenaSummary::pricePerHour);
        List<AiRecommendationService.ArenaSummary> fits = new ArrayList<>();
        List<AiRecommendationService.ArenaSummary> unknown = new ArrayList<>();
        List<AiRecommendationService.ArenaSummary> tooSmall = new ArrayList<>();
        for (AiRecommendationService.ArenaSummary arena : arenas) {
            List<Integer> formats = parseFormats(arena.facilities());
            if (formats.isEmpty()) {
                unknown.add(arena);
            } else if (bestFormatForGroup(formats, groupSize) != null) {
                fits.add(arena);
            } else {
                tooSmall.add(arena);
            }
        }
        fits.sort(Comparator.comparing(
                (AiRecommendationService.ArenaSummary a) -> bestFormatForGroup(parseFormats(a.facilities()), groupSize))
                .thenComparing(byPrice));
        unknown.sort(byPrice);
        tooSmall.sort(byPrice);
        List<AiRecommendationService.ArenaSummary> ranked = new ArrayList<>(fits);
        ranked.addAll(unknown);
        ranked.addAll(tooSmall);
        return ranked;
    }

    /**
     * The honest group-size line for the reply. Names the format
     * that was picked and why; when no arena lists a format, or
     * none lists one big enough, it says exactly that instead of
     * guessing a capacity. Null when no group size was given.
     */
    static String groupSizeNote(AiRecommendationService.SearchIntent intent, List<AiRecommendationService.ArenaSummary> arenas) {
        if (intent.groupSize() == null) {
            return null;
        }
        int n = intent.groupSize();
        Integer best = null;
        String bestArena = null;
        int biggest = 0;
        String biggestArena = null;
        boolean anyFormat = false;
        for (AiRecommendationService.ArenaSummary arena : arenas) {
            List<Integer> formats = parseFormats(arena.facilities());
            if (formats.isEmpty()) {
                continue;
            }
            anyFormat = true;
            Integer fit = bestFormatForGroup(formats, n);
            if (fit != null && (best == null || fit < best)) {
                best = fit;
                bestArena = arena.name();
            }
            int max = formats.get(formats.size() - 1);
            if (max > biggest) {
                biggest = max;
                biggestArena = arena.name();
            }
        }
        if (best != null) {
            return "For " + n + " people I put the " + best + "-a-side turfs first — "
                    + bestArena + " lists " + best + "-a-side, which fits " + n + " players.";
        }
        if (!anyFormat) {
            return "None of these arenas list a format (like 6-a-side or 11-a-side), so I can't "
                    + "tell which one fits " + n + " people — I sorted by price instead.";
        }
        return "None of these list a format big enough for " + n + " people — the biggest I found "
                + "is " + biggest + "-a-side at " + biggestArena + " — so I listed them by price.";
    }

    /**
     * Parses a booking request. {@code isBooking} is true when the
     * message asks to book/reserve. A missing date or time is NOT
     * guessed — the caller asks one clarifying question instead.
     * A date in the past (e.g. "this Monday" said on a Thursday) is
     * returned as-is so the caller can flag it, not silently moved.
     */
    public static AiRecommendationService.BookingIntent parseBookingIntent(String message, LocalDate today) {
        String msg = message == null ? "" : message.toLowerCase();
        boolean isBooking = msg.contains("book") || msg.contains("reserve")
                || msg.contains("chahiye") || msg.contains("slot lena");
        AiRecommendationService.SearchIntent search = parseIntent(message);
        LocalDate date = parseDate(msg, today);
        AiRecommendationService.TimeParse time = parseTime(msg);
        // "tonight" means today evening, even with no other date words.
        if (date == null && "evening".equals(time.word()) && msg.contains("tonight")) {
            date = today;
        }
        String namedArena = isBooking ? extractArenaName(msg) : null;
        return new AiRecommendationService.BookingIntent(search, isBooking, date,
                time.start(), time.end(), time.word(), namedArena, time.invalid());
    }

    /** Relative dates, weekday names, ISO and "14 November" dates. Null when none is given. */
    static LocalDate parseDate(String msg, LocalDate today) {
        Matcher iso = ISO_DATE_PATTERN.matcher(msg);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)),
                        Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            } catch (Exception ignored) {
                return null;
            }
        }
        Matcher dm = DAY_MONTH_PATTERN.matcher(msg);
        if (dm.find()) {
            try {
                // No year given: next occurrence of that day/month.
                LocalDate date = LocalDate.of(today.getYear(), monthNumber(dm.group(2)),
                        Integer.parseInt(dm.group(1)));
                return date.isBefore(today) ? date.plusYears(1) : date;
            } catch (Exception ignored) {
                return null;
            }
        }
        Matcher md = MONTH_DAY_PATTERN.matcher(msg);
        if (md.find()) {
            try {
                LocalDate date = LocalDate.of(today.getYear(), monthNumber(md.group(1)),
                        Integer.parseInt(md.group(2)));
                return date.isBefore(today) ? date.plusYears(1) : date;
            } catch (Exception ignored) {
                return null;
            }
        }
        // Hinglish relative days. "kal" alone is ambiguous in Hindi
        // (yesterday/tomorrow); in a booking chat it means tomorrow,
        // and the summary always prints the resolved date before
        // any hold is created.
        if (msg.matches(".*\\b(parso|parson)\\b.*")) {
            return today.plusDays(2);
        }
        if (msg.matches(".*\\bkal\\b.*")) {
            return today.plusDays(1);
        }
        if (msg.matches(".*\\baaj\\b.*")) {
            return today;
        }
        // Tomorrow, however it is typed: "tmrw", "tommorw",
        // "tommorow", "2moro" and friends are date words, never
        // arena names (Ajey screenshots, 2026-12-15).
        if (msg.matches(".*\\b(day after tomorrow|day after tmrw|day after tommorw)\\b.*")) {
            return today.plusDays(2);
        }
        if (msg.matches(".*\\b(tomorrow|tommorow|tommorrow|tomorow|tommorw|tomorrw|tmrw|tmr|tom|2morrow|2moro|2mrw)\\b.*")) {
            return today.plusDays(1);
        }
        if (msg.matches(".*\\b(yesterday|yday|yest)\\b.*")) {
            return today.minusDays(1);
        }
        if (msg.matches(".*\\b(today|tody|2day)\\b.*")) {
            return today;
        }
        // Near-miss spellings of tomorrow/today (edit distance <= 2
        // on a 5+ letter token): still a date, not a venue name.
        for (String token : msg.split("[^a-z0-9]+")) {
            if (token.length() >= 6 && editDistance(token, "tomorrow") <= 2) {
                return today.plusDays(1);
            }
            if (token.length() >= 5 && editDistance(token, "today") <= 1) {
                return today;
            }
        }
        // Bare ordinal day with no month: "15th", "on the 16th" =
        // that day this month, or next month if it already passed.
        Matcher ordinal = Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)\\b").matcher(msg);
        if (ordinal.find()) {
            LocalDate date = bareDayOfMonth(Integer.parseInt(ordinal.group(1)), today);
            if (date != null) {
                return date;
            }
        }
        Matcher thisNext = THIS_NEXT_WEEKDAY_PATTERN.matcher(msg);
        if (thisNext.find()) {
            // "this <day>" = that weekday in the CURRENT week
            // (Monday–Sunday), which may be in the past — the caller
            // flags past dates instead of moving them. "next <day>"
            // is the same weekday one week later.
            int target = weekdayNumber(thisNext.group(2));
            LocalDate thisWeek = today.minusDays(today.getDayOfWeek().getValue() - 1)
                    .plusDays(target - 1);
            return "next".equals(thisNext.group(1)) ? thisWeek.plusDays(7) : thisWeek;
        }
        Matcher hindiDay = Pattern.compile(
                "\\b(somvar|somvaar|mangalvar|mangalvaar|budhvar|budhvaar|guruvar|guruvaar"
                        + "|shukravar|shukravaar|shanivar|shanivaar|ravivar|ravivaar)\\b")
                .matcher(msg);
        if (hindiDay.find()) {
            int target = switch (hindiDay.group(1)) {
                case "somvar", "somvaar" -> DayOfWeek.MONDAY.getValue();
                case "mangalvar", "mangalvaar" -> DayOfWeek.TUESDAY.getValue();
                case "budhvar", "budhvaar" -> DayOfWeek.WEDNESDAY.getValue();
                case "guruvar", "guruvaar" -> DayOfWeek.THURSDAY.getValue();
                case "shukravar", "shukravaar" -> DayOfWeek.FRIDAY.getValue();
                case "shanivar", "shanivaar" -> DayOfWeek.SATURDAY.getValue();
                default -> DayOfWeek.SUNDAY.getValue();
            };
            int ahead = (target - today.getDayOfWeek().getValue() + 7) % 7;
            return today.plusDays(ahead);
        }
        Matcher bare = WEEKDAY_PATTERN.matcher(msg);
        if (bare.find()) {
            // Bare weekday = the next occurrence on or after today
            // (today itself when today is that weekday).
            int target = weekdayNumber(bare.group(1));
            int ahead = (target - today.getDayOfWeek().getValue() + 7) % 7;
            return today.plusDays(ahead);
        }
        return null;
    }

    /**
     * A bare day-of-month ("15", "15th") resolved to this month, or
     * next month when that day already passed. Null outside 1-31 or
     * for impossible days (31 Feb rolls to the next valid month).
     */
    static LocalDate bareDayOfMonth(int day, LocalDate today) {
        if (day < 1 || day > 31) {
            return null;
        }
        for (int add = 0; add < 3; add++) {
            LocalDate month = today.plusMonths(add);
            if (day <= month.lengthOfMonth()) {
                LocalDate date = month.withDayOfMonth(day);
                if (!date.isBefore(today)) {
                    return date;
                }
            }
        }
        return null;
    }

    /**
     * True when a leftover phrase plausibly is an arena-name
     * attempt. Date/time/sport/city words are never arena names,
     * so the bot must not say it "couldn't find an arena called
     * tmrw" — it should ask for the missing slot instead.
     */
    static boolean isPlausibleArenaName(String named) {
        if (named == null || named.isBlank() || named.trim().length() < 3) {
            return false;
        }
        java.util.Set<String> notNames = java.util.Set.of(
                "tomorrow", "tommorow", "tommorrow", "tomorow", "tommorw",
                "tomorrw", "tmrw", "tmr", "tom", "2morrow", "2moro", "2mrw",
                "today", "tody", "2day", "yesterday", "yday", "tonight",
                "kal", "aaj", "parso", "parson", "morning", "afternoon",
                "evening", "night", "subah", "shaam", "dopahar", "raat",
                "football", "badminton", "turf", "court", "lucknow",
                "pune", "bangalore", "bengaluru", "mumbai", "varanasi");
        for (String token : named.toLowerCase().split("[^a-z0-9]+")) {
            if (!token.isEmpty() && !notNames.contains(token)) {
                return true;
            }
        }
        return false;
    }

    static int monthNumber(String name) {
        return switch (name) {
            case "january", "jan" -> 1;
            case "february", "feb" -> 2;
            case "march", "mar" -> 3;
            case "april", "apr" -> 4;
            case "may" -> 5;
            case "june", "jun" -> 6;
            case "july", "jul" -> 7;
            case "august", "aug" -> 8;
            case "september", "sep", "sept" -> 9;
            case "october", "oct" -> 10;
            case "november", "nov" -> 11;
            case "december", "dec" -> 12;
            default -> throw new IllegalArgumentException("Unknown month: " + name);
        };
    }

    static int weekdayNumber(String name) {
        return switch (name) {
            case "monday", "mon" -> DayOfWeek.MONDAY.getValue();
            case "tuesday", "tue", "tues" -> DayOfWeek.TUESDAY.getValue();
            case "wednesday", "wed" -> DayOfWeek.WEDNESDAY.getValue();
            case "thursday", "thu", "thur", "thurs" -> DayOfWeek.THURSDAY.getValue();
            case "friday", "fri" -> DayOfWeek.FRIDAY.getValue();
            case "saturday", "sat" -> DayOfWeek.SATURDAY.getValue();
            case "sunday", "sun" -> DayOfWeek.SUNDAY.getValue();
            default -> throw new IllegalArgumentException("Unknown weekday: " + name);
        };
    }

    /**
     * Times: "6-8pm" → 18:00–20:00, "7pm" → 19:00–20:00 (1 hour),
     * "19:00" → 19:00–20:00, "6-8" → 18:00–20:00 (bare hours are
     * read as pm — turf bookings are overwhelmingly evening — and
     * the reply always prints the 24-hour time so the user can see
     * the assumption). "morning"/"afternoon"/"evening"/"tonight"
     * give a word slot, resolved per arena (morning = first slot
     * after opening). A bare hour with no meridiem ("tomorrow 7")
     * is NOT guessed — it parses as no time, so the caller asks.
     * End ≤ start, or a 1-hour slot that would cross midnight, is
     * invalid rather than silently fixed.
     */
    static AiRecommendationService.TimeParse parseTime(String msg) {
        // An ISO date ("2026-11-15") contains "11-15", which looks
        // like a bare time range — strip dates before parsing times.
        String t = msg.replaceAll("\\d{4}-\\d{2}-\\d{2}", " ");
        Matcher bajeRange = BAJE_RANGE.matcher(t);
        if (bajeRange.find()) {
            String mer = meridiemFor(bajeRange.group(5));
            return rangeResult(bajeRange.group(1), bajeRange.group(2), mer,
                    bajeRange.group(3), bajeRange.group(4), mer);
        }
        Matcher baje = BAJE_SINGLE.matcher(t);
        if (baje.find()) {
            String word = baje.group(1) != null ? baje.group(1) : baje.group(4);
            LocalTime start = toTime(baje.group(2), baje.group(3), meridiemFor(word));
            if (start == null || !start.plusHours(1).isAfter(start)) {
                return new AiRecommendationService.TimeParse(null, null, null, true);
            }
            return new AiRecommendationService.TimeParse(start, start.plusHours(1), null, false);
        }
        Matcher range = RANGE_PM_SECOND.matcher(t);
        if (range.find()) {
            String mer1 = range.group(3) != null ? range.group(3) : range.group(6);
            return rangeResult(range.group(1), range.group(2), mer1,
                    range.group(4), range.group(5), range.group(6));
        }
        Matcher rangeFirst = RANGE_PM_FIRST.matcher(t);
        if (rangeFirst.find()) {
            return rangeResult(rangeFirst.group(1), rangeFirst.group(2), rangeFirst.group(3),
                    rangeFirst.group(4), rangeFirst.group(5), rangeFirst.group(3));
        }
        Matcher bare = RANGE_BARE.matcher(t);
        if (bare.find()) {
            // No meridiem: hours 1–11 are pm, 12–23 are 24-hour as-is.
            String mer1 = to24Hour(bare.group(1)) < 12 ? "pm" : null;
            String mer2 = to24Hour(bare.group(3)) < 12 ? "pm" : null;
            return rangeResult(bare.group(1), bare.group(2), mer1,
                    bare.group(3), bare.group(4), mer2);
        }
        Matcher single = SINGLE_MERIDIEM.matcher(t);
        if (single.find()) {
            LocalTime start = toTime(single.group(1), single.group(2), single.group(3));
            if (start == null) {
                return new AiRecommendationService.TimeParse(null, null, null, true);
            }
            LocalTime end = start.plusHours(1);
            if (end.isBefore(start)) {
                // 23:00 + 1h would cross midnight — the booking API
                // cannot represent end "00:00" after start "23:00".
                return new AiRecommendationService.TimeParse(null, null, null, true);
            }
            return new AiRecommendationService.TimeParse(start, end, null, false);
        }
        Matcher single24 = SINGLE_24H.matcher(t);
        if (single24.find()) {
            LocalTime start = toTime(single24.group(1), single24.group(2), null);
            if (start == null) {
                return new AiRecommendationService.TimeParse(null, null, null, true);
            }
            LocalTime end = start.plusHours(1);
            if (end.isBefore(start)) {
                return new AiRecommendationService.TimeParse(null, null, null, true);
            }
            return new AiRecommendationService.TimeParse(start, end, null, false);
        }
        if (msg.contains("morning") || msg.matches(".*\\bsubah\\b.*")) {
            return new AiRecommendationService.TimeParse(null, null, "morning", false);
        }
        if (msg.contains("afternoon") || msg.matches(".*\\bdopahar\\b.*")) {
            return new AiRecommendationService.TimeParse(null, null, "afternoon", false);
        }
        if (msg.contains("evening") || msg.contains("tonight") || msg.contains("night")
                || msg.matches(".*\\b(shaam|sham|raat)\\b.*")) {
            return new AiRecommendationService.TimeParse(null, null, "evening", false);
        }
        return new AiRecommendationService.TimeParse(null, null, null, false);
    }

    /** Hinglish day-part to am/pm; bare "6 baje" reads as pm (turf hour), summary shows it. */
    static String meridiemFor(String dayPart) {
        if (dayPart == null) {
            return "pm";
        }
        return "subah".equals(dayPart) ? "am" : "pm";
    }

    static AiRecommendationService.TimeParse rangeResult(String h1, String m1, String mer1,
            String h2, String m2, String mer2) {
        LocalTime start = toTime(h1, m1, mer1);
        LocalTime end = toTime(h2, m2, mer2);
        if (start == null || end == null || !end.isAfter(start)) {
            return new AiRecommendationService.TimeParse(null, null, null, true);
        }
        return new AiRecommendationService.TimeParse(start, end, null, false);
    }

    static int to24Hour(String hour) {
        try {
            return Integer.parseInt(hour);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 12-hour clock with am/pm, or 24-hour when meridiem is null. Null on an impossible value. */
    static LocalTime toTime(String hour, String minute, String meridiem) {
        int h = to24Hour(hour);
        int m = minute == null ? 0 : to24Hour(minute);
        if (h < 0 || m < 0 || m > 59) {
            return null;
        }
        if (meridiem != null) {
            if (h < 1 || h > 12) {
                return null;
            }
            h = "am".equals(meridiem) ? h % 12 : h % 12 + 12;
        } else if (h > 23) {
            return null;
        }
        return LocalTime.of(h, m);
    }

    /**
     * The arena name, if the user named one: everything left after
     * stripping the booking verb, date/time words, price, sport,
     * city and filler words. "book Athletes Turf tomorrow 7pm" →
     * "athletes"; "book me the cheapest football turf in Lucknow
     * this Saturday 6-8pm" → nothing (no name was given).
     */
    static String extractArenaName(String msg) {
        String s = msg;
        s = s.replaceAll("\\d{4}-\\d{2}-\\d{2}", " ");
        s = s.replaceAll("\\b\\d{1,2}(?:st|nd|rd|th)?\\s*(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\b", " ");
        s = s.replaceAll("\\b(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\s*\\d{1,2}(?:st|nd|rd|th)?\\b", " ");
        s = s.replaceAll("\\b(day after tomorrow|day after tmrw|tomorrow|tommorow|tommorrow|tomorow|tommorw|tomorrw|tmrw|tmr|tom|2morrow|2moro|2mrw|yesterday|yday|yest|today|tody|2day|tonight|kal|aaj|parso|parson)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?:st|nd|rd|th)\\b", " ");
        s = s.replaceAll("\\b(this|next)\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b", " ");
        s = s.replaceAll("\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?\\s*(?:-|–|—|to)\\s*\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}:\\d{2}\\b", " ");
        s = s.replaceAll("\\b(morning|afternoon|evening|night|subah|shaam|sham|dopahar|raat|baje)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:se|-|–|—|to)\\s*\\d{1,2}(?::\\d{2})?\\b", " ");
        s = s.replaceAll("(?:rs\\.?|inr|₹)?\\s*\\d+(?:\\.\\d+)?k?\\s*(?:tak|ke andar|se kam)\\b", " ");
        s = s.replaceAll("\\b(?:under|below|less than|max(?:imum)?|budget|upto|up to|within)\\s*(?:rs\\.?|inr|₹)?\\s*\\d+(?:\\.\\d+)?k?\\b", " ");
        s = s.replaceAll("\\b(book|booking|reserve|reservation|me|a|an|the|cheapest|cheaper|best|rated|nearest|closest|any|please|for|in|on|at|near|find|get|want|need|would|like|to|and|or|of|my|us|slot|slots|football|soccer|turf|turfs|badminton|court|courts|shuttle|cricket|box|ground|grounds|arena|arenas|venue|venues|sports|play|playing|per|hour|hello|hi|hey|namaste|thanks|thank|you|please|pls|show|list|what|about|is|are|where|can|i|timings|timing|hours|open|opening|closing|price|prices|cost|much|how|there|ones|one|option|hrs?|inr|rs\\.?|this|next|mujhe|hum|ham|log|bande|chahiye|kar|karo|karna|kijiye|do|kardo|haan|han|theek|thik|hai|hain|pakka|sabse|sasta|best|wala|wali|mein|par|pe|ko|se|tak|andar|kam|footbal|futball|badmintan|somvar|mangalvar|budhvar|guruvar|shukravar|shanivar|ravivar)\\b", " ");
        s = s.replaceAll("\\b(varanasi|banaras|mumbai|andheri|bombay|lucknow|lucknw|lko|pune|poona|bangalore|banglore|bengaluru|blr)\\b", " ");
        s = s.replaceAll("\\b\\d+\\b", " ");
        s = s.replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Arenas matching the hint, best first. Exact/substring matches
     * score highest; typo forms ("nxtgen" for NXT Gen, "primeply"
     * for PrimePlay) match on compacted names and per-token edit
     * distance. A clear winner returns alone; close scores return
     * together so the caller shows numbered choices — a booking is
     * never guessed between two plausible arenas.
     */
    static List<AiRecommendationService.ArenaSummary> matchArena(String hint, List<AiRecommendationService.ArenaSummary> arenas) {
        if (hint == null || hint.isBlank() || arenas == null) {
            return List.of();
        }
        String h = hint.toLowerCase().trim();
        String hCompact = compactName(h);
        record Scored(AiRecommendationService.ArenaSummary arena, int score) {
        }
        List<Scored> scored = new ArrayList<>();
        for (AiRecommendationService.ArenaSummary arena : arenas) {
            String name = arena.name().toLowerCase();
            String nameCompact = compactName(name);
            int score = 0;
            if (name.equals(h) || nameCompact.equals(hCompact)) {
                score = 100;
            } else if (name.contains(h) || h.contains(name)
                    || nameCompact.contains(hCompact) || hCompact.contains(nameCompact)) {
                score = 90;
            } else {
                // Token overlap + fuzzy token match.
                Set<String> nameTokens = new HashSet<>(List.of(name.split("\\s+")));
                int matched = 0;
                for (String token : h.split("\\s+")) {
                    if (token.length() < 3) {
                        continue;
                    }
                    boolean hit = nameTokens.stream().anyMatch(nt ->
                            nt.equals(token) || nt.contains(token)
                                    || (token.contains(nt) && nt.length() >= token.length() - 2)
                                    || editDistance(token, nt) <= (token.length() >= 8 ? 2 : 1));
                    if (hit) {
                        matched++;
                    }
                }
                if (matched > 0) {
                    score = 50 + matched * 10;
                } else if (hCompact.length() >= 4
                        && editDistance(hCompact, nameCompact) <= 2) {
                    score = 60;
                }
            }
            if (score >= 50) {
                scored.add(new Scored(arena, score));
            }
        }
        scored.sort(Comparator.comparingInt(Scored::score).reversed()
                .thenComparing(sc -> sc.arena().name(),
                        Comparator.nullsLast(String::compareToIgnoreCase)));
        if (scored.isEmpty()) {
            return List.of();
        }
        int best = scored.get(0).score();
        // Clear winner (exact name, or well ahead): alone. Equal
        // substring scores are ambiguous and must show choices.
        if (scored.size() == 1
                || (best == 100 && scored.get(1).score() < 100)
                || best - scored.get(1).score() >= 20) {
            return List.of(scored.get(0).arena());
        }
        return scored.stream()
                .filter(sc -> best - sc.score() < 20)
                .map(Scored::arena)
                .limit(5)
                .toList();
    }

    static String compactName(String name) {
        return name == null ? "" : name.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /** Levenshtein distance, capped inputs (arena names are short). */
    static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost);
            }
            prev = cur;
        }
        return prev[b.length()];
    }

    static int toMinutes(LocalTime t) {
        return t.getHour() * 60 + t.getMinute();
    }

    /** True when [start, end) sits inside opening hours and overlaps no booked interval. */
    public static boolean isSlotFree(List<BookedSlot> booked, LocalTime start, LocalTime end,
            LocalTime open, LocalTime close) {
        if (start == null || end == null || !end.isAfter(start)) {
            return false;
        }
        if (start.isBefore(open) || end.isAfter(close)) {
            return false;
        }
        for (BookedSlot b : booked) {
            LocalTime bookedStart = LocalTime.parse(b.startTime(), ReplyFormatter.TIME_FMT);
            LocalTime bookedEnd = LocalTime.parse(b.endTime(), ReplyFormatter.TIME_FMT);
            if (bookedStart.isBefore(end) && bookedEnd.isAfter(start)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves "morning"/"afternoon"/"evening" against one arena's
     * real hours (1-hour slot): morning = first slot after opening,
     * afternoon = 12:00 (or opening, if later), evening = 18:00 (or
     * opening, if later). Null when even that 1 hour does not fit
     * before closing.
     */
    public static LocalTime[] resolveWordSlot(String word, AiRecommendationService.ArenaSummary arena) {
        LocalTime open = LocalTime.parse(arena.openTime(), ReplyFormatter.TIME_FMT);
        LocalTime close = LocalTime.parse(arena.closeTime(), ReplyFormatter.TIME_FMT);
        LocalTime start = switch (word) {
            case "morning" -> open;
            case "afternoon" -> LocalTime.of(12, 0).isBefore(open) ? open : LocalTime.of(12, 0);
            default -> LocalTime.of(18, 0).isBefore(open) ? open : LocalTime.of(18, 0);
        };
        LocalTime end = start.plusHours(1);
        return end.isAfter(close) ? null : new LocalTime[]{start, end};
    }

    /**
     * Nearest free hour-aligned slot of the requested length on that
     * day, closest to the requested start. Ties prefer the later
     * slot (a user asking for the evening is better served by the
     * slot after the taken one than the one before it). Null when
     * the arena has no free slot of that length that day.
     */
    public static LocalTime findNearestFreeSlot(AiRecommendationService.ArenaSummary arena, List<BookedSlot> booked,
            LocalTime preferredStart, int durationMinutes) {
        LocalTime open = LocalTime.parse(arena.openTime(), ReplyFormatter.TIME_FMT);
        LocalTime close = LocalTime.parse(arena.closeTime(), ReplyFormatter.TIME_FMT);
        LocalTime best = null;
        long bestScore = Long.MAX_VALUE;
        // Minute arithmetic, not LocalTime.plus: 23:00 + 1h wraps
        // to 00:00, which is never after a 23:59 close — that loop
        // spun forever (found by the "turf tmrw 4 am" eval).
        for (int startMin = toMinutes(open);
                startMin + durationMinutes <= toMinutes(close);
                startMin += 60) {
            LocalTime start = LocalTime.of(startMin / 60, startMin % 60);
            LocalTime end = start.plusMinutes(durationMinutes);
            if (!isSlotFree(booked, start, end, open, close)) {
                continue;
            }
            long score = Math.abs(toMinutes(start) - toMinutes(preferredStart));
            if (score < bestScore || (score == bestScore && best != null && start.isAfter(best))) {
                best = start;
                bestScore = score;
            }
        }
        return best;
    }
}
