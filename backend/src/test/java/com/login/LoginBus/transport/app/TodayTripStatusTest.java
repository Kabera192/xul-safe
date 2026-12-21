package com.login.LoginBus.transport.app;

import com.login.LoginBus.students.infra.AttendanceRepository;
import com.login.LoginBus.students.infra.ChildRepository;
import com.login.LoginBus.transport.api.dto.BusAttendanceTodayDto;
import com.login.LoginBus.transport.domain.BusTrackingStatus;
import com.login.LoginBus.transport.domain.TripType;
import com.login.LoginBus.transport.infra.BusJpaEntity;
import com.login.LoginBus.transport.infra.BusRepository;
import com.login.LoginBus.transport.infra.BusTrackingJpaEntity;
import com.login.LoginBus.transport.infra.BusTrackingRepository;
import com.login.LoginBus.transport.infra.RouteRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The dashboard reports each bus's morning and afternoon trips separately. */
class TodayTripStatusTest {

    private static final BusTrackingStatus ACTIVE = BusTrackingStatus.PICKING_UP_CHILDREN;
    private static final BusTrackingStatus ENDED = BusTrackingStatus.NOT_IN_ROUTE;

    private BusTrackingJpaEntity trip(TripType type, BusTrackingStatus status, long createdAt) {
        BusTrackingJpaEntity t = new BusTrackingJpaEntity();
        t.setBusId(1L);
        t.setTripType(type);
        t.setStatus(status);
        ReflectionTestUtils.setField(t, "createdAt", createdAt);
        return t;
    }

    private BusTrackingJpaEntity today(TripType type, BusTrackingStatus status) {
        return trip(type, status, System.currentTimeMillis());
    }

    private String statuses(BusTrackingJpaEntity... trips) {
        BusJpaEntity bus = new BusJpaEntity();
        ReflectionTestUtils.setField(bus, "id", 1L);
        bus.setRouteId(2L);
        BusRepository buses = mock(BusRepository.class);
        when(buses.findAll()).thenReturn(List.of(bus));
        BusTrackingRepository trackings = mock(BusTrackingRepository.class);
        when(trackings.findAllUpdatedSince(any())).thenReturn(List.of(trips));

        TransportServiceImpl service = new TransportServiceImpl();
        ReflectionTestUtils.setField(service, "busRepository", buses);
        ReflectionTestUtils.setField(service, "busTrackingRepository", trackings);
        ReflectionTestUtils.setField(service, "routeRepository", mock(RouteRepository.class));
        ReflectionTestUtils.setField(service, "childRepository", mock(ChildRepository.class));
        ReflectionTestUtils.setField(service, "attendanceRepository", mock(AttendanceRepository.class));

        BusAttendanceTodayDto dto = service.getTodayBusAttendanceSummary().get(0);
        return dto.getMorningStatus() + "/" + dto.getAfternoonStatus();
    }

    @Test
    void tracksEachTripSeparately() {
        assertEquals("SCHEDULED/SCHEDULED", statuses());
        assertEquals("IN_PROGRESS/SCHEDULED", statuses(today(TripType.MORNING_PICKUP, ACTIVE)));
        assertEquals("COMPLETED/SCHEDULED", statuses(today(TripType.MORNING_PICKUP, ENDED)));
        assertEquals("COMPLETED/IN_PROGRESS",
                statuses(today(TripType.AFTERNOON_DROPOFF, ACTIVE), today(TripType.MORNING_PICKUP, ENDED)));
        assertEquals("COMPLETED/COMPLETED",
                statuses(today(TripType.AFTERNOON_DROPOFF, ENDED), today(TripType.MORNING_PICKUP, ENDED)));
    }

    @Test
    void restartedTripIsInProgress() {
        assertEquals("IN_PROGRESS/SCHEDULED",
                statuses(today(TripType.MORNING_PICKUP, ENDED), today(TripType.MORNING_PICKUP, ACTIVE)));
    }

    @Test
    void ignoresYesterdaysTripClosedToday() {
        long twoDaysAgo = System.currentTimeMillis() - 2 * 86_400_000L;
        assertEquals("SCHEDULED/SCHEDULED", statuses(trip(TripType.AFTERNOON_DROPOFF, ENDED, twoDaysAgo)));
    }
}
