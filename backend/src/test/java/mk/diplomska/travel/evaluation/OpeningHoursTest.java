package mk.diplomska.travel.evaluation;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.*;

class OpeningHoursTest {

    private static Boolean open(String spec, DayOfWeek day, String from, String to) {
        return OpeningHours.openDuring(spec, day, LocalTime.parse(from), LocalTime.parse(to));
    }

    @Test
    void simpleWeekRange() {
        assertTrue(open("Mo-Su 09:00-18:30", DayOfWeek.MONDAY, "10:00", "11:30"));
        assertFalse(open("Mo-Su 09:00-18:30", DayOfWeek.MONDAY, "18:00", "19:00"));
    }

    @Test
    void closedDayAndOverride() {
        assertFalse(open("Tu-Su 10:00-18:00; Mo off", DayOfWeek.MONDAY, "11:00", "12:00"));
        assertTrue(open("Tu-Su 10:00-18:00; Mo off", DayOfWeek.TUESDAY, "11:00", "12:00"));
        assertNull(open("Tu-Su 10:00-18:00", DayOfWeek.MONDAY, "11:00", "12:00")); // Mo не е спомнат
    }

    @Test
    void splitHoursAndNoDays() {
        assertFalse(open("Mo-Fr 09:00-12:00,14:00-17:00", DayOfWeek.WEDNESDAY, "11:30", "12:30"));
        assertTrue(open("Mo-Fr 09:00-12:00,14:00-17:00", DayOfWeek.WEDNESDAY, "14:30", "15:30"));
        assertTrue(open("08:00-20:00", DayOfWeek.SUNDAY, "09:00", "10:00"));
        assertTrue(open("24/7", DayOfWeek.SUNDAY, "03:00", "04:00"));
    }

    @Test
    void unknownFormatsGiveNull() {
        assertNull(open(null, DayOfWeek.MONDAY, "10:00", "11:00"));
        assertNull(open("Apr-Oct: Mo-Su 09:00-19:00", DayOfWeek.MONDAY, "10:00", "11:00"));
        assertNull(open("sunrise-sunset", DayOfWeek.MONDAY, "10:00", "11:00"));
    }
}
