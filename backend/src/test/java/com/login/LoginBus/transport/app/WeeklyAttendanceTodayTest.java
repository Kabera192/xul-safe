package com.login.LoginBus.transport.app;

import com.login.LoginBus.students.domain.AbsenceType;
import com.login.LoginBus.students.domain.AttendanceSession;
import com.login.LoginBus.students.infra.AbsenceJpaEntity;
import com.login.LoginBus.students.infra.AbsenceRepository;
import com.login.LoginBus.students.infra.AttendanceJpaEntity;
import com.login.LoginBus.students.infra.AttendanceRepository;
import com.login.LoginBus.students.infra.ChildJpaEntity;
import com.login.LoginBus.students.infra.ChildRepository;
import com.login.LoginBus.transport.domain.BusTrackingStatus;
import com.login.LoginBus.transport.domain.TripType;
import com.login.LoginBus.transport.infra.BusRepository;
import com.login.LoginBus.transport.infra.BusTrackingJpaEntity;
import com.login.LoginBus.transport.infra.BusTrackingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Today's unfinished trips must show as pending, not absent. */
class WeeklyAttendanceTodayTest {

    private static final LocalDate TODAY = LocalDate.now();

    private final BusTrackingRepository trackings = mock(BusTrackingRepository.class);
    private final ChildRepository children = mock(ChildRepository.class);
    private final AttendanceRepository attendance = mock(AttendanceRepository.class);
    private final AbsenceRepository absences = mock(AbsenceRepository.class);
    private TransportServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TransportServiceImpl();
        ReflectionTestUtils.setField(service, "busTrackingRepository", trackings);
        ReflectionTestUtils.setField(service, "childRepository", children);
        ReflectionTestUtils.setField(service, "attendanceRepository", attendance);
        ReflectionTestUtils.setField(service, "busRepository", mock(BusRepository.class));
        ReflectionTestUtils.setField(service, "absenceRepository", absences);
        childOnBus(1L);
    }

    private void childOnBus(Long busId) {
        ChildJpaEntity child = new ChildJpaEntity();
        child.setId("c");
        child.setFullName("Child");
        child.setBusId(busId);
        when(children.findAll()).thenReturn(List.of(child));
    }

    private BusTrackingJpaEntity trip(TripType type, BusTrackingStatus status) {
        BusTrackingJpaEntity t = new BusTrackingJpaEntity();
        t.setBusId(1L);
        t.setTripType(type);
        t.setStatus(status);
        ReflectionTestUtils.setField(t, "createdAt", System.currentTimeMillis());
        return t;
    }

    private void trips(BusTrackingJpaEntity... trips) {
        when(trackings.findAllUpdatedSince(any())).thenReturn(List.of(trips));
    }

    private void records(AttendanceJpaEntity... records) {
        when(attendance.findByDateBetween(any(), any())).thenReturn(List.of(records));
    }

    private AttendanceJpaEntity record(AttendanceSession session, boolean boarded, boolean absent) {
        AttendanceJpaEntity r = new AttendanceJpaEntity();
        r.setChildId("c");
        r.setDate(TODAY);
        r.setSession(session);
        r.setBoarded(boarded);
        r.setAbsent(absent);
        return r;
    }

    /** A parent reported the child absent today; the lookup answers only for matching types. */
    @SuppressWarnings("unchecked")
    private void parentReported(AbsenceType type) {
        AbsenceJpaEntity absence = new AbsenceJpaEntity();
        absence.setChildId("c");
        absence.setAbsenceType(type);
        when(absences.findActiveAbsencesForChildren(any(), any(), any())).thenAnswer(inv ->
                ((List<AbsenceType>) inv.getArgument(2)).contains(type) ? List.of(absence) : List.of());
    }

    /** Marks for the first day of a "week" starting on the given date. */
    private Object marks(LocalDate day) {
        return service.getWeeklyAttendance(day.toString()).get(0).get("mon");
    }

    @Test
    void nothingIsAbsentBeforeTodaysTripsFinish() {
        assertEquals(List.of("pending", "pending"), marks(TODAY));
        trips(trip(TripType.MORNING_PICKUP, BusTrackingStatus.PICKING_UP_CHILDREN));
        assertEquals(List.of("pending", "pending"), marks(TODAY));
    }

    @Test
    void morningResultShowsWhileAfternoonIsStillToCome() {
        trips(trip(TripType.MORNING_PICKUP, BusTrackingStatus.NOT_IN_ROUTE));
        records(record(AttendanceSession.MORNING, true, false));
        assertEquals(List.of("present", "pending"), marks(TODAY));
    }

    @Test
    void childMarkedAbsentShowsImmediately() {
        records(record(AttendanceSession.MORNING, false, true));
        assertEquals(List.of("absent", "pending"), marks(TODAY));
    }

    @Test
    void missingRecordIsAbsentOnceTheTripIsCompleted() {
        trips(trip(TripType.MORNING_PICKUP, BusTrackingStatus.NOT_IN_ROUTE),
                trip(TripType.AFTERNOON_DROPOFF, BusTrackingStatus.NOT_IN_ROUTE));
        assertEquals(List.of("absent", "absent"), marks(TODAY));
    }

    @Test
    void childWithoutABusIsPendingToday() {
        childOnBus(null);
        assertEquals(List.of("pending", "pending"), marks(TODAY));
    }

    @Test
    void otherDaysAreUnchanged() {
        assertEquals(List.of("absent", "absent"), marks(TODAY.minusDays(1)));
        assertEquals(List.of("pending", "pending"), marks(TODAY.plusDays(1)));
    }

    @Test
    void parentReportedMorningAbsenceShowsBeforeTheTripFinishes() {
        trips(trip(TripType.MORNING_PICKUP, BusTrackingStatus.PICKING_UP_CHILDREN));
        parentReported(AbsenceType.MORNING);
        assertEquals(List.of("absent", "pending"), marks(TODAY));
        verify(absences, times(2)).findActiveAbsencesForChildren(eq(List.of("c")), eq(TODAY), any());
    }

    @Test
    void parentReportedAfternoonAbsenceLeavesTheMorningPending() {
        parentReported(AbsenceType.EVENING);
        assertEquals(List.of("pending", "absent"), marks(TODAY));
    }

    @Test
    void parentReportedMultiDayAbsenceCoversBothTrips() {
        parentReported(AbsenceType.MULTIPLE_DAYS);
        assertEquals(List.of("absent", "absent"), marks(TODAY));
    }

    @Test
    void childWhoBoardedAnywayIsPresent() {
        parentReported(AbsenceType.MULTIPLE_DAYS);
        records(record(AttendanceSession.MORNING, true, false));
        assertEquals(List.of("present", "absent"), marks(TODAY));
    }

    @Test
    void weeksWithoutTodaySkipTheAbsenceLookup() {
        marks(TODAY.minusDays(7));
        marks(TODAY.plusDays(1));
        verifyNoInteractions(absences);
    }
}
