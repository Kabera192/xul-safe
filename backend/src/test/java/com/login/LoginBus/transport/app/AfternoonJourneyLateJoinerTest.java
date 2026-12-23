package com.login.LoginBus.transport.app;

import com.login.LoginBus.accounts.infra.ConductorJpaEntity;
import com.login.LoginBus.accounts.infra.ConductorRepository;
import com.login.LoginBus.notifications.app.NotificationsPublicService;
import com.login.LoginBus.students.api.AttendanceWithChildDto;
import com.login.LoginBus.students.app.DriverAttendanceServiceImpl;
import com.login.LoginBus.students.domain.AttendanceSession;
import com.login.LoginBus.students.infra.AbsenceRepository;
import com.login.LoginBus.students.infra.AttendanceJpaEntity;
import com.login.LoginBus.students.infra.AttendanceRepository;
import com.login.LoginBus.students.infra.ChildJpaEntity;
import com.login.LoginBus.students.infra.ChildRepository;
import com.login.LoginBus.transport.domain.BusTrackingStatus;
import com.login.LoginBus.transport.domain.TripType;
import com.login.LoginBus.transport.infra.BusJpaEntity;
import com.login.LoginBus.transport.infra.BusRepository;
import com.login.LoginBus.transport.infra.BusStopRepository;
import com.login.LoginBus.transport.infra.BusTrackingJpaEntity;
import com.login.LoginBus.transport.infra.BusTrackingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A child added after the morning journey must not need morning attendance. */
class AfternoonJourneyLateJoinerTest {

    private static final Long BUS = 1L;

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
        ReflectionTestUtils.setField(service, "absenceRepository", absences);
        when(trackings.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(trackings.isMorningJourneyCompletedToday(any())).thenCallRealMethod();

        ChildJpaEntity regular = child("regular");
        ChildJpaEntity late = child("late");
        when(children.findByBusId(BUS)).thenReturn(List.of(regular, late));
    }

    private ChildJpaEntity child(String id) {
        ChildJpaEntity c = new ChildJpaEntity();
        c.setId(id);
        c.setFullName(id);
        c.setBusId(BUS);
        return c;
    }

    private AttendanceJpaEntity record(String childId, boolean boarded, boolean droppedOff) {
        AttendanceJpaEntity r = new AttendanceJpaEntity();
        r.setChildId(childId);
        r.setBoarded(boarded);
        r.setDroppedOff(droppedOff);
        return r;
    }

    private void records(AttendanceSession session, AttendanceJpaEntity... records) {
        when(attendance.findByBusIdAndDateAndSession(eq(BUS), any(), eq(session))).thenReturn(List.of(records));
    }

    private void morningCompleted(boolean completed) {
        when(trackings.existsByBusIdAndTripTypeAndEndedAtGreaterThanEqual(
                eq(BUS), eq(TripType.MORNING_PICKUP), anyLong())).thenReturn(completed);
    }

    private void startAfternoon() {
        service.startJourney(Map.of("tripType", "AFTERNOON_DROPOFF", "busId", BUS));
    }

    @Test
    void startsWhenOnlyTheLateJoinerHasNoMorningRecord() {
        morningCompleted(true);
        records(AttendanceSession.MORNING, record("regular", true, true));
        records(AttendanceSession.AFTERNOON, record("regular", true, false), record("late", true, false));

        assertDoesNotThrow(this::startAfternoon);
    }

    @Test
    void stillBlocksMissingRecordsWhenMorningWasNeverProperlyEnded() {
        morningCompleted(false);
        records(AttendanceSession.MORNING, record("regular", true, true));
        records(AttendanceSession.AFTERNOON, record("regular", true, false), record("late", true, false));

        String message = assertThrows(IllegalStateException.class, this::startAfternoon).getMessage();
        assertTrue(message.contains("this morning's attendance"), message);
    }

    @Test
    void stillBlocksAnUnresolvedMorningRecord() {
        morningCompleted(true);
        records(AttendanceSession.MORNING, record("regular", true, false));
        records(AttendanceSession.AFTERNOON, record("regular", true, false), record("late", true, false));

        assertThrows(IllegalStateException.class, this::startAfternoon);
    }

    @Test
    void lateJoinerStillNeedsAfternoonAttendance() {
        morningCompleted(true);
        records(AttendanceSession.MORNING, record("regular", true, true));
        records(AttendanceSession.AFTERNOON, record("regular", true, false));

        String message = assertThrows(IllegalStateException.class, this::startAfternoon).getMessage();
        assertTrue(message.contains("this afternoon's attendance"), message);
    }

    @Test
    void endingAJourneyRecordsWhenButAutoClosingDoesNot() {
        BusTrackingJpaEntity morning = new BusTrackingJpaEntity();
        morning.setBusId(BUS);
        morning.setTripType(TripType.MORNING_PICKUP);
        when(trackings.findById("t")).thenReturn(Optional.of(morning));
        records(AttendanceSession.MORNING, record("regular", true, false), record("late", true, false));
        service.endJourney("t");
        assertNotNull(morning.getEndedAt());

        BusTrackingJpaEntity abandoned = new BusTrackingJpaEntity();
        abandoned.setBusId(BUS);
        when(trackings.findAllActiveBusTrackingByBusId(BUS)).thenReturn(List.of(abandoned));
        service.startJourney(Map.of("tripType", "MORNING_PICKUP", "busId", BUS));
        assertEquals(BusTrackingStatus.NOT_IN_ROUTE, abandoned.getStatus());
        assertNull(abandoned.getEndedAt());
    }

    @Test
    void driverAppIsToldWhichChildrenNeedMorningAttendance() {
        morningCompleted(true);
        records(AttendanceSession.MORNING, record("regular", true, true));
        records(AttendanceSession.AFTERNOON);
        ConductorJpaEntity conductor = mock(ConductorJpaEntity.class);
        when(conductor.getId()).thenReturn(5L);
        BusJpaEntity bus = mock(BusJpaEntity.class);
        when(bus.getId()).thenReturn(BUS);
        ConductorRepository conductors = mock(ConductorRepository.class);
        when(conductors.findByUserId(9L)).thenReturn(Optional.of(conductor));
        BusRepository buses = mock(BusRepository.class);
        when(buses.findByConductorId(5L)).thenReturn(Optional.of(bus));
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("user_id", 9L).build();
        DriverAttendanceServiceImpl driver = new DriverAttendanceServiceImpl(conductors, buses, children,
                attendance, absences, mock(NotificationsPublicService.class), mock(BusStopRepository.class), trackings);

        assertEquals(Map.of("regular", true, "late", false), required(driver, jwt, "MORNING"));
        assertEquals(Map.of("regular", true, "late", true), required(driver, jwt, "AFTERNOON"));
    }

    private Map<String, Boolean> required(DriverAttendanceServiceImpl driver, Jwt jwt, String session) {
        return driver.getSessionAttendance(jwt, LocalDate.now(), session).stream()
                .collect(Collectors.toMap(AttendanceWithChildDto::getChildId, AttendanceWithChildDto::isAttendanceRequired));
    }
}
