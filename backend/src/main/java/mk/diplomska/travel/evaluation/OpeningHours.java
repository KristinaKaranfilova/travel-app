package mk.diplomska.travel.evaluation;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Поедноставено читање на работното време од OpenStreetMap (ознака opening_hours),
 * само за евалуацијата: дали посетата во планот е додека местото е отворено.
 *
 * Поддржани се најчестите облици, на пр.:
 *   "24/7", "Mo-Su 09:00-18:30", "Tu-Su 10:00-18:00; Mo off", "Mo-Fr 09:00-12:00,14:00-17:00", "09:00-17:00"
 * Правила со месеци, празници (PH), „sunrise“ и слично не се толкуваат: тогаш резултатот е „непознато“ (null).
 * Како во OSM, подоцнежно правило ги препокрива претходните за деновите што ги наведува.
 */
public final class OpeningHours {

    private static final List<String> DAYS = List.of("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su");
    private static final Pattern RULE = Pattern.compile(
            "^((?:Mo|Tu|We|Th|Fr|Sa|Su)(?:\\s*[-,]\\s*(?:Mo|Tu|We|Th|Fr|Sa|Su))*)?\\s*(off|closed|(?:\\d{1,2}:\\d{2}\\s*-\\s*\\d{1,2}:\\d{2}\\+?(?:\\s*,\\s*\\d{1,2}:\\d{2}\\s*-\\s*\\d{1,2}:\\d{2}\\+?)*))$");
    private static final Pattern RANGE = Pattern.compile("(\\d{1,2}):(\\d{2})\\s*-\\s*(\\d{1,2}):(\\d{2})");

    private OpeningHours() {
    }

    /**
     * @return TRUE ако местото е отворено цело време од from до to, FALSE ако не е,
     *         null ако работното време не е наведено или не може да се протолкува.
     */
    public static Boolean openDuring(String spec, DayOfWeek day, LocalTime from, LocalTime to) {
        Map<DayOfWeek, List<LocalTime[]>> week = parse(spec);
        if (week == null) {
            return null;
        }
        List<LocalTime[]> ranges = week.get(day);
        if (ranges == null) {
            return null; // денот не е опфатен со ниедно правило
        }
        for (LocalTime[] r : ranges) {
            if (!from.isBefore(r[0]) && !to.isAfter(r[1])) {
                return true;
            }
        }
        return false;
    }

    /** null ако не може да се протолкува; празна листа за ден = затворено. */
    static Map<DayOfWeek, List<LocalTime[]>> parse(String spec) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        String s = spec.strip();
        Map<DayOfWeek, List<LocalTime[]>> week = new EnumMap<>(DayOfWeek.class);
        if (s.equals("24/7")) {
            for (DayOfWeek d : DayOfWeek.values()) {
                week.put(d, List.<LocalTime[]>of(new LocalTime[]{LocalTime.MIN, LocalTime.MAX}));
            }
            return week;
        }
        boolean any = false;
        for (String rule : s.split(";")) {
            rule = rule.strip();
            if (rule.isEmpty()) {
                continue;
            }
            Matcher m = RULE.matcher(rule);
            if (!m.matches()) {
                continue; // месеци, PH, sunrise...: прескокни го правилото
            }
            Set<DayOfWeek> days = m.group(1) == null ? EnumSet.allOf(DayOfWeek.class) : days(m.group(1));
            List<LocalTime[]> ranges = new ArrayList<>();
            if (!m.group(2).equals("off") && !m.group(2).equals("closed")) {
                Matcher r = RANGE.matcher(m.group(2));
                while (r.find()) {
                    LocalTime open = time(r.group(1), r.group(2));
                    LocalTime close = time(r.group(3), r.group(4));
                    if (!close.isAfter(open)) {
                        close = LocalTime.MAX; // преку полноќ: за дневни посети е доволно „до крајот на денот“
                    }
                    ranges.add(new LocalTime[]{open, close});
                }
            }
            for (DayOfWeek d : days) {
                week.put(d, ranges);
            }
            any = true;
        }
        return any ? week : null;
    }

    private static Set<DayOfWeek> days(String text) {
        Set<DayOfWeek> result = EnumSet.noneOf(DayOfWeek.class);
        for (String part : text.split(",")) {
            String[] ends = part.strip().split("\\s*-\\s*");
            int a = DAYS.indexOf(ends[0]);
            int b = ends.length > 1 ? DAYS.indexOf(ends[1]) : a;
            for (int i = a; ; i = (i + 1) % 7) { // на пр. "Fr-Mo" оди преку викендот
                result.add(DayOfWeek.of(i + 1));
                if (i == b) {
                    break;
                }
            }
        }
        return result;
    }

    private static LocalTime time(String h, String m) {
        int hour = Integer.parseInt(h);
        return hour >= 24 ? LocalTime.MAX : LocalTime.of(hour, Integer.parseInt(m));
    }
}
