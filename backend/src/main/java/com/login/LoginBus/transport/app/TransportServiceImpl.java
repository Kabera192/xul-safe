package com.login.LoginBus.transport.app;

import com.login.LoginBus.accounts.app.AccountsPublicService;
import com.login.LoginBus.accounts.domain.Conductor;
import com.login.LoginBus.accounts.domain.User;
import com.login.LoginBus.accounts.domain.UserRole;
import com.login.LoginBus.accounts.infra.ConductorRepository;
import com.login.LoginBus.notifications.app.NotificationsPublicService;
import com.login.LoginBus.notifications.domain.NotificationCategory;
import com.login.LoginBus.notifications.domain.NotificationType;
import com.login.LoginBus.students.app.StudentsPublicService;
import com.login.LoginBus.students.domain.Child;
import com.login.LoginBus.students.domain.AbsenceType;
import com.login.LoginBus.students.domain.AttendanceSession;
import com.login.LoginBus.students.infra.AbsenceJpaEntity;
import com.login.LoginBus.students.infra.AbsenceRepository;
import com.login.LoginBus.students.infra.AttendanceJpaEntity;
import com.login.LoginBus.students.infra.AttendanceRepository;
import com.login.LoginBus.students.infra.ChildJpaEntity;
import com.login.LoginBus.students.infra.ChildRepository;
import com.login.LoginBus.transport.api.dto.BusAttendanceTodayDto;
import com.login.LoginBus.transport.api.dto.BusTripStatusDto;
import com.login.LoginBus.transport.domain.*;
import com.login.LoginBus.transport.infra.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Service implementation for Transport module.
 * Implements both TransportService and TransportPublicService.
 * Handles all business logic for buses, tracking, journeys, and routes.
 */
@Service
public class TransportServiceImpl implements TransportService, TransportPublicService {

    @Autowired
    private BusTrackingRepository busTrackingRepository;

    @Autowired
    private BusRepository busRepository;

    @Autowired
    private BusStopRepository busStopRepository;

    @Autowired
    private JourneyRepository journeyRepository;

    @Autowired
    private RouteRepository routeRepository;

    @Autowired
    private AttendanceRepository attendanceRepository;

    @Autowired
    private AbsenceRepository absenceRepository;

    @Autowired
    private ChildRepository childRepository;

    @Autowired
    private RouteRequestRepository routeRequestRepository;

    @Autowired(required = false)
    private ConductorRepository conductorRepository;

    // Cross-module communication via public interfaces
    @Autowired(required = false)
    private StudentsPublicService studentsService;

    @Autowired(required = false)
    private AccountsPublicService accountsService;

    @Autowired(required = false)
    private NotificationsPublicService notificationsPublicService;

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    // ========== Bus Tracking Operations ==========

    @Override
    public BusTracking getActiveBusTrackingForChild(String childId) {
        // Journeys are started per bus, not per child — startJourney() only
        // sets BusTracking.childId when a caller explicitly supplies one,
        // which the driver app's "start trip" flow never does (one journey
        // covers every child on the bus). Resolve via the child's assigned
        // bus instead, so a parent actually sees their child's bus moving.
        Optional<ChildJpaEntity> childOpt = childRepository.findById(childId);
        if (childOpt.isEmpty() || childOpt.get().getBusId() == null) {
            return null;
        }

        Optional<BusTrackingJpaEntity> entityOpt =
                busTrackingRepository.findActiveBusTrackingByBusId(childOpt.get().getBusId());
        return entityOpt.map(BusTrackingJpaEntity::toDomain).orElse(null);
    }

    @Override
    public boolean isChildAbsentForActiveTrip(String childId) {
        Optional<ChildJpaEntity> childOpt = childRepository.findById(childId);
        if (childOpt.isEmpty() || childOpt.get().getBusId() == null) return false;

        Optional<BusTrackingJpaEntity> entityOpt =
                busTrackingRepository.findActiveBusTrackingByBusId(childOpt.get().getBusId());
        if (entityOpt.isEmpty()) return false;

        boolean isMorning = entityOpt.get().getTripType() == TripType.MORNING_PICKUP;
        AttendanceSession session = isMorning ? AttendanceSession.MORNING : AttendanceSession.AFTERNOON;
        boolean driverMarkedAbsent = attendanceRepository
                .findByChildIdAndDateAndSession(childId, LocalDate.now(), session)
                .map(AttendanceJpaEntity::isAbsent)
                .orElse(false);
        if (driverMarkedAbsent) return true;

        // Driver-entered attendance isn't the only source of truth — a
        // parent-reported absence must also hide the tracking/map UI, not
        // just block notifications (see childIdsWithReportedAbsence below).
        AbsenceType absenceType = isMorning ? AbsenceType.MORNING : AbsenceType.EVENING;
        return !childIdsWithReportedAbsence(
                List.of(childId), LocalDate.now(), List.of(absenceType, AbsenceType.MULTIPLE_DAYS))
                .isEmpty();
    }

    @Override
    public boolean isChildDoneForActiveTrip(String childId) {
        // Only the afternoon route has a per-stop drop-off — morning's only
        // destination is school, completed in bulk when the journey ends,
        // so there's no earlier "done" moment for an individual child there.
        Optional<ChildJpaEntity> childOpt = childRepository.findById(childId);
        if (childOpt.isEmpty() || childOpt.get().getBusId() == null) return false;

        Optional<BusTrackingJpaEntity> entityOpt =
                busTrackingRepository.findActiveBusTrackingByBusId(childOpt.get().getBusId());
        if (entityOpt.isEmpty() || entityOpt.get().getTripType() != TripType.AFTERNOON_DROPOFF) {
            return false;
        }

        return attendanceRepository
                .findByChildIdAndDateAndSession(childId, LocalDate.now(), AttendanceSession.AFTERNOON)
                .map(AttendanceJpaEntity::isDroppedOff)
                .orElse(false);
    }

    @Override
    public BusTracking getActiveBusTrackingForRoute(Long routeId) {
        Optional<BusTrackingJpaEntity> entityOpt = busTrackingRepository.findActiveBusTrackingByRouteId(routeId);
        return entityOpt.map(BusTrackingJpaEntity::toDomain).orElse(null);
    }

    @Override
    public List<BusTripStatusDto> getTodayBusTripStatuses() {
        long startOfDay = LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli();

        // Latest record per bus among everything touched today (most-recent-first).
        Map<Long, BusTrackingJpaEntity> latestByBus = new HashMap<>();
        for (BusTrackingJpaEntity record : busTrackingRepository.findAllUpdatedSince(startOfDay)) {
            latestByBus.putIfAbsent(record.getBusId(), record);
        }

        List<BusTripStatusDto> result = new ArrayList<>();
        for (BusJpaEntity bus : busRepository.findAll()) {
            if (bus.getRouteId() == null) continue;

            BusTrackingJpaEntity latest = latestByBus.get(bus.getId());
            String status;
            if (latest == null) {
                status = "SCHEDULED";
            } else if (latest.getStatus() == BusTrackingStatus.NOT_IN_ROUTE) {
                // Touched today, but back to idle — the trip ran and ended.
                status = "COMPLETED";
            } else {
                status = "IN_PROGRESS";
            }
            result.add(new BusTripStatusDto(bus.getId(), status));
        }
        return result;
    }

    /**
     * Trips that started today. A trip left open yesterday and closed today was
     * touched today but isn't one of today's trips, so go by when it started.
     */
    private List<BusTrackingJpaEntity> tripsStartedToday() {
        long startOfDay = LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli();
        return busTrackingRepository.findAllUpdatedSince(startOfDay).stream()
                .filter(t -> t.getCreatedAt() != null && t.getCreatedAt() >= startOfDay)
                .toList();
    }

    /** Status of one bus's morning or afternoon trip, given the trips started today. */
    private String tripStatusToday(List<BusTrackingJpaEntity> startedToday, Long busId, TripType tripType) {
        List<BusTrackingJpaEntity> trips = startedToday.stream()
                .filter(t -> busId.equals(t.getBusId()) && t.getTripType() == tripType)
                .toList();
        if (trips.isEmpty()) return "SCHEDULED";
        boolean active = trips.stream().anyMatch(t -> t.getStatus() != BusTrackingStatus.NOT_IN_ROUTE);
        return active ? "IN_PROGRESS" : "COMPLETED";
    }

    @Override
    public List<BusAttendanceTodayDto> getTodayBusAttendanceSummary() {
        LocalDate today = LocalDate.now();

        List<BusTrackingJpaEntity> startedToday = tripsStartedToday();

        Map<String, List<AttendanceJpaEntity>> recordsByChild = attendanceRepository
                .findByDateBetween(today, today)
                .stream()
                .collect(Collectors.groupingBy(AttendanceJpaEntity::getChildId));

        Map<Long, String> tripStatusByBus = getTodayBusTripStatuses().stream()
                .collect(Collectors.toMap(BusTripStatusDto::getBusId, BusTripStatusDto::getStatus));

        List<BusAttendanceTodayDto> result = new ArrayList<>();
        for (BusJpaEntity bus : busRepository.findAll()) {
            if (bus.getRouteId() == null) continue;

            String routeName = routeRepository.findById(bus.getRouteId())
                    .map(RouteJpaEntity::getName).orElse(null);
            String tripStatus = tripStatusByBus.getOrDefault(bus.getId(), "SCHEDULED");

            Integer present = null;
            Integer absent = null;
            // Before the trip starts, no child has had a chance to board yet —
            // counting them as "absent" this early would be a false reading.
            if (!"SCHEDULED".equals(tripStatus)) {
                present = 0;
                absent = 0;
                boolean completed = "COMPLETED".equals(tripStatus);
                for (ChildJpaEntity child : childRepository.findByBusId(bus.getId())) {
                    List<AttendanceJpaEntity> childRecords = recordsByChild.getOrDefault(child.getId(), List.of());
                    boolean isPresent = childRecords.stream().anyMatch(r -> r.isBoarded() || r.isDroppedOff());
                    boolean isExplicitlyAbsent = childRecords.stream().anyMatch(AttendanceJpaEntity::isAbsent);
                    if (isPresent) {
                        present++;
                    } else if (isExplicitlyAbsent || completed) {
                        // While the trip is still in progress, a child with no
                        // record yet simply hasn't been reached — only count
                        // them absent once marked so, or once the trip itself
                        // has ended and no resolution ever came.
                        absent++;
                    }
                }
            }

            result.add(new BusAttendanceTodayDto(
                    bus.getId(),
                    bus.getPlateNumber(),
                    routeName,
                    today.toString(),
                    present,
                    absent,
                    tripStatus,
                    tripStatusToday(startedToday, bus.getId(), TripType.MORNING_PICKUP),
                    tripStatusToday(startedToday, bus.getId(), TripType.AFTERNOON_DROPOFF)
            ));
        }
        return result;
    }

    @Override
    @Transactional
    public BusTracking startJourney(Map<String, Object> journeyData) {
        // Create domain entity
        BusTracking tracking = new BusTracking();

        // Set trip type and initial status
        String tripTypeStr = journeyData.get("tripType").toString();
        tracking.setTripType(TripType.valueOf(tripTypeStr));
        tracking.setStatus(BusTrackingStatus.PICKING_UP_CHILDREN);

        // Set start time
        String currentTime = LocalDateTime.now().format(TIME_FORMATTER);
        tracking.setStartTime(currentTime);

        // Set route and child
        if (journeyData.containsKey("routeId")) {
            tracking.setRouteId(Long.valueOf(journeyData.get("routeId").toString()));
        }

        if (journeyData.containsKey("childId")) {
            tracking.setChildId(journeyData.get("childId").toString());
        }

        // Set conductor ID
        if (journeyData.containsKey("conductorId")) {
            tracking.setConductorId(Long.valueOf(journeyData.get("conductorId").toString()));
        }

        // Set bus ID
        if (journeyData.containsKey("busId")) {
            tracking.setBusId(Long.valueOf(journeyData.get("busId").toString()));
        }

        // A bus can only genuinely be on one journey at a time. If a
        // previous journey for this bus never got explicitly ended (app
        // killed/crashed mid-trip, connection dropped, etc.), its row is
        // still "active" and would otherwise outrank this new one in
        // whichever of the two has the more recent updatedAt — serving a
        // stale position to anyone tracking this bus. Close those out here.
        if (tracking.getBusId() != null) {
            List<BusTrackingJpaEntity> stale =
                    busTrackingRepository.findAllActiveBusTrackingByBusId(tracking.getBusId());
            for (BusTrackingJpaEntity old : stale) {
                old.setStatus(BusTrackingStatus.NOT_IN_ROUTE);
                busTrackingRepository.save(old);
            }
        }

        // The afternoon drop-off can't start until every child who was on this
        // bus in the morning has a resolved record (dropped off, or absent), and
        // the afternoon boarding attendance (present/absent at school) has
        // itself been taken for every child.
        if (tracking.getTripType() == TripType.AFTERNOON_DROPOFF) {
            assertMorningAttendanceComplete(tracking.getBusId());
            assertAfternoonBoardingTaken(tracking.getBusId());
        }

        // Set initial location
        if (journeyData.containsKey("latitude") && journeyData.containsKey("longitude")) {
            tracking.setCurrentLatitude(Double.valueOf(journeyData.get("latitude").toString()));
            tracking.setCurrentLongitude(Double.valueOf(journeyData.get("longitude").toString()));
        }

        // Set timestamps
        long now = System.currentTimeMillis();
        tracking.setCreatedAt(now);
        tracking.setUpdatedAt(now);

        // Convert to JPA entity and save
        BusTrackingJpaEntity entity = BusTrackingJpaEntity.fromDomain(tracking);
        BusTrackingJpaEntity saved = busTrackingRepository.save(entity);

        // Notify all parents of children on this bus — except those already
        // marked absent for this trip's session, who have nothing to track.
        if (tracking.getBusId() != null && notificationsPublicService != null) {
            try {
                AttendanceSession startSession = tracking.getTripType() == TripType.MORNING_PICKUP
                        ? AttendanceSession.MORNING : AttendanceSession.AFTERNOON;
                List<ChildJpaEntity> busChildren = childRepository.findByBusId(tracking.getBusId());
                Set<String> absentChildIds = attendanceRepository
                        .findByBusIdAndDateAndSession(tracking.getBusId(), LocalDate.now(), startSession)
                        .stream()
                        .filter(AttendanceJpaEntity::isAbsent)
                        .map(AttendanceJpaEntity::getChildId)
                        .collect(Collectors.toSet());
                // Also exclude children with a parent-reported absence — the
                // check above only sees driver-entered attendance, which a
                // parent correctly reporting an absence never touches.
                AbsenceType startAbsenceType = startSession == AttendanceSession.MORNING
                        ? AbsenceType.MORNING : AbsenceType.EVENING;
                absentChildIds.addAll(childIdsWithReportedAbsence(
                        busChildren.stream().map(ChildJpaEntity::getId).collect(Collectors.toList()),
                        LocalDate.now(), List.of(startAbsenceType, AbsenceType.MULTIPLE_DAYS)));

                List<Long> parentIds = busChildren
                        .stream()
                        .filter(c -> !absentChildIds.contains(c.getId()))
                        .map(c -> c.getParentId())
                        .filter(Objects::nonNull)
                        .distinct()
                        .collect(Collectors.toList());
                if (!parentIds.isEmpty()) {
                    Long conductorUserId = (tracking.getConductorId() != null && conductorRepository != null)
                            ? conductorRepository.findById(tracking.getConductorId())
                            .map(c -> c.getUserId()).orElse(null)
                            : null;
                    String tripLabel = "MORNING_PICKUP".equals(tripTypeStr)
                            ? "morning pickup" : "afternoon drop-off";
                    notificationsPublicService.sendNotificationToUsers(
                            parentIds,
                            conductorUserId,
                            NotificationType.INFO,
                            NotificationCategory.JOURNEY_STARTED,
                            "Bus journey has started",
                            "The " + tripLabel + " journey has started. The bus is now on the road.",
                            Map.of("tripType", tripTypeStr != null ? tripTypeStr : "")
                    );
                }
            } catch (Exception e) {
                // Don't fail the journey start if notification delivery fails
            }
        }

        return saved.toDomain();
    }

    /**
     * Child IDs (from the given set) with an active parent-reported absence
     * covering today, of one of the given types. Parent-reported absences
     * live in a separate table from attendance_records, so every gate below
     * must check both — a child a parent correctly reported absent isn't
     * "unresolved" just because the driver never touched them.
     */
    private Set<String> childIdsWithReportedAbsence(
            List<String> childIds, LocalDate date, List<AbsenceType> types) {
        return absenceRepository.findActiveAbsencesForChildren(childIds, date, types)
                .stream()
                .map(AbsenceJpaEntity::getChildId)
                .collect(Collectors.toSet());
    }

    private void assertMorningAttendanceComplete(Long busId) {
        if (busId == null) return;

        List<ChildJpaEntity> busChildren = childRepository.findByBusId(busId);
        if (busChildren.isEmpty()) return;

        LocalDate today = LocalDate.now();
        Map<String, AttendanceJpaEntity> morningRecords = attendanceRepository
                .findByBusIdAndDateAndSession(busId, today, AttendanceSession.MORNING)
                .stream()
                .collect(Collectors.toMap(AttendanceJpaEntity::getChildId, r -> r));
        Set<String> reportedAbsentIds = childIdsWithReportedAbsence(
                busChildren.stream().map(ChildJpaEntity::getId).collect(Collectors.toList()),
                today, List.of(AbsenceType.MORNING, AbsenceType.MULTIPLE_DAYS));
        boolean morningCompleted = busTrackingRepository.isMorningJourneyCompletedToday(busId);

        long pending = busChildren.stream().filter(child -> {
            if (reportedAbsentIds.contains(child.getId())) return false;
            AttendanceJpaEntity rec = morningRecords.get(child.getId());
            // No record after a completed morning journey: the child joined
            // this bus later, so there is no morning attendance to take.
            if (rec == null) return !morningCompleted;
            return !(rec.isDroppedOff() || rec.isAbsent());
        }).count();

        if (pending > 0) {
            String childWord = pending == 1 ? "child" : "children";
            throw new IllegalStateException(
                    "Afternoon journey can't start yet — " + pending + " " + childWord
                            + " still need this morning's attendance confirmed (dropped off or marked absent)");
        }
    }

    private void assertAfternoonBoardingTaken(Long busId) {
        if (busId == null) return;

        List<ChildJpaEntity> busChildren = childRepository.findByBusId(busId);
        if (busChildren.isEmpty()) return;

        LocalDate today = LocalDate.now();
        Map<String, AttendanceJpaEntity> afternoonRecords = attendanceRepository
                .findByBusIdAndDateAndSession(busId, today, AttendanceSession.AFTERNOON)
                .stream()
                .collect(Collectors.toMap(AttendanceJpaEntity::getChildId, r -> r));
        Set<String> reportedAbsentIds = childIdsWithReportedAbsence(
                busChildren.stream().map(ChildJpaEntity::getId).collect(Collectors.toList()),
                today, List.of(AbsenceType.EVENING, AbsenceType.MULTIPLE_DAYS));

        long pending = busChildren.stream().filter(child -> {
            if (reportedAbsentIds.contains(child.getId())) return false;
            AttendanceJpaEntity rec = afternoonRecords.get(child.getId());
            return rec == null || !(rec.isBoarded() || rec.isAbsent());
        }).count();

        if (pending > 0) {
            String childWord = pending == 1 ? "child" : "children";
            throw new IllegalStateException(
                    "Afternoon journey can't start yet — " + pending + " " + childWord
                            + " still need this afternoon's attendance taken (present or absent)");
        }
    }

    private void assertMorningBoardingComplete(Long busId) {
        List<ChildJpaEntity> busChildren = childRepository.findByBusId(busId);
        if (busChildren.isEmpty()) return;

        LocalDate today = LocalDate.now();
        Map<String, AttendanceJpaEntity> morningRecords = attendanceRepository
                .findByBusIdAndDateAndSession(busId, today, AttendanceSession.MORNING)
                .stream()
                .collect(Collectors.toMap(AttendanceJpaEntity::getChildId, r -> r));
        Set<String> reportedAbsentIds = childIdsWithReportedAbsence(
                busChildren.stream().map(ChildJpaEntity::getId).collect(Collectors.toList()),
                today, List.of(AbsenceType.MORNING, AbsenceType.MULTIPLE_DAYS));

        long pending = busChildren.stream().filter(child -> {
            if (reportedAbsentIds.contains(child.getId())) return false;
            AttendanceJpaEntity rec = morningRecords.get(child.getId());
            return rec == null || !(rec.isBoarded() || rec.isAbsent());
        }).count();

        if (pending > 0) {
            String childWord = pending == 1 ? "child" : "children";
            throw new IllegalStateException(
                    "Morning journey can't end yet — " + pending + " " + childWord
                            + " still need this morning's attendance taken (present or absent)");
        }
    }

    private void assertAfternoonDropoffComplete(Long busId) {
        List<AttendanceJpaEntity> afternoonRecords = attendanceRepository
                .findByBusIdAndDateAndSession(busId, LocalDate.now(), AttendanceSession.AFTERNOON);

        long pending = afternoonRecords.stream()
                .filter(r -> r.isBoarded() && !r.isAbsent() && !r.isDroppedOff())
                .count();

        if (pending > 0) {
            String childWord = pending == 1 ? "child" : "children";
            throw new IllegalStateException(
                    "Afternoon journey can't end yet — " + pending + " " + childWord
                            + " marked present still need to be dropped off at their stop");
        }
    }

    @Override
    @Transactional
    public BusTracking updateLocation(String trackingId, Double latitude, Double longitude) {
        Optional<BusTrackingJpaEntity> entityOpt = busTrackingRepository.findById(trackingId);

        if (entityOpt.isEmpty()) {
            throw new IllegalArgumentException("Bus tracking not found with ID: " + trackingId);
        }

        BusTrackingJpaEntity entity = entityOpt.get();
        entity.setCurrentLatitude(latitude);
        entity.setCurrentLongitude(longitude);

        BusTrackingJpaEntity saved = busTrackingRepository.save(entity);
        return saved.toDomain();
    }

    @Override
    @Transactional
    public BusTracking updateStatus(String trackingId, String status) {
        Optional<BusTrackingJpaEntity> entityOpt = busTrackingRepository.findById(trackingId);

        if (entityOpt.isEmpty()) {
            throw new IllegalArgumentException("Bus tracking not found with ID: " + trackingId);
        }

        BusTrackingJpaEntity entity = entityOpt.get();
        entity.setStatus(BusTrackingStatus.valueOf(status));

        BusTrackingJpaEntity saved = busTrackingRepository.save(entity);
        return saved.toDomain();
    }

    @Override
    @Transactional
    public void endJourney(String trackingId) {
        Optional<BusTrackingJpaEntity> entityOpt = busTrackingRepository.findById(trackingId);

        if (entityOpt.isEmpty()) {
            throw new IllegalArgumentException("Bus tracking not found with ID: " + trackingId);
        }

        BusTrackingJpaEntity entity = entityOpt.get();
        Long busId = entity.getBusId();
        Long conductorId = entity.getConductorId();
        TripType tripType = entity.getTripType();

        // The morning journey can't be ended until every child on the bus
        // has been marked either present (boarded) or absent — ending it
        // is what bulk-completes their drop-off at school below, so a
        // child nobody touched must not be able to slip through silently.
        if (busId != null && tripType == TripType.MORNING_PICKUP) {
            assertMorningBoardingComplete(busId);
        }

        // Unlike morning (where arrival at school is a single bulk event),
        // the afternoon journey can't be ended until every child who
        // boarded at school (and isn't absent) has actually been dropped
        // off at their own stop.
        if (busId != null && tripType == TripType.AFTERNOON_DROPOFF) {
            assertAfternoonDropoffComplete(busId);
        }

        entity.setStatus(BusTrackingStatus.NOT_IN_ROUTE);
        entity.setEndedAt(System.currentTimeMillis());
        busTrackingRepository.save(entity);

        // Morning pickup only has one destination — school — so unlike the
        // afternoon route (where each stop is confirmed individually as the
        // bus reaches it), nothing marks a child "dropped off" along the
        // way; boarding is the only per-stop confirmation. Ending the
        // morning journey IS the arrival-at-school event, so bulk-complete
        // it here for everyone who boarded and wasn't marked absent.
        if (busId != null && tripType == TripType.MORNING_PICKUP) {
            long now = System.currentTimeMillis();
            for (AttendanceJpaEntity record : attendanceRepository
                    .findByBusIdAndDateAndSession(busId, LocalDate.now(), AttendanceSession.MORNING)) {
                if (record.isBoarded() && !record.isDroppedOff() && !record.isAbsent()) {
                    record.setDroppedOff(true);
                    record.setDroppedOffAt(now);
                    attendanceRepository.save(record);
                }
            }
        }

        // Notify all parents of children on this bus — except those already
        // marked absent for this trip's session, whose child was never on
        // the bus to begin with.
        if (busId != null && notificationsPublicService != null) {
            try {
                AttendanceSession endSession = tripType == TripType.MORNING_PICKUP
                        ? AttendanceSession.MORNING : AttendanceSession.AFTERNOON;
                List<ChildJpaEntity> busChildren = childRepository.findByBusId(busId);
                Set<String> absentChildIds = attendanceRepository
                        .findByBusIdAndDateAndSession(busId, LocalDate.now(), endSession)
                        .stream()
                        .filter(AttendanceJpaEntity::isAbsent)
                        .map(AttendanceJpaEntity::getChildId)
                        .collect(Collectors.toSet());
                // Also exclude children with a parent-reported absence — a
                // parent who correctly reported their child absent should
                // never see "your child arrived at school safely".
                AbsenceType endAbsenceType = endSession == AttendanceSession.MORNING
                        ? AbsenceType.MORNING : AbsenceType.EVENING;
                absentChildIds.addAll(childIdsWithReportedAbsence(
                        busChildren.stream().map(ChildJpaEntity::getId).collect(Collectors.toList()),
                        LocalDate.now(), List.of(endAbsenceType, AbsenceType.MULTIPLE_DAYS)));

                List<Long> parentIds = busChildren
                        .stream()
                        .filter(c -> !absentChildIds.contains(c.getId()))
                        .map(c -> c.getParentId())
                        .filter(Objects::nonNull)
                        .distinct()
                        .collect(Collectors.toList());
                if (!parentIds.isEmpty()) {
                    Long conductorUserId = (conductorId != null && conductorRepository != null)
                            ? conductorRepository.findById(conductorId)
                            .map(c -> c.getUserId()).orElse(null)
                            : null;
                    boolean isMorning = tripType == TripType.MORNING_PICKUP;
                    String title = isMorning ? "Arrived at school" : "Bus journey has ended";
                    String message = isMorning
                            ? "The morning journey has ended. Your child arrived at school safely."
                            : "The afternoon journey has ended. Your child is home.";
                    notificationsPublicService.sendNotificationToUsers(
                            parentIds,
                            conductorUserId,
                            NotificationType.INFO,
                            NotificationCategory.JOURNEY_ENDED,
                            title,
                            message,
                            tripType != null
                                    ? Map.of("tripType", tripType.name())
                                    : Map.of()
                    );
                }
            } catch (Exception e) {
                // Don't fail the journey end if notification delivery fails
            }
        }
    }

    // ========== Route & Stop Operations ==========

    @Override
    public List<BusStop> getRouteStops(Long routeId) {
        List<BusStopJpaEntity> entities = busStopRepository.findByRouteIdOrderByStopOrderAsc(routeId);
        return entities.stream()
                .map(BusStopJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public List<BusStop> getAllBusStops() {
        List<BusStopJpaEntity> entities = busStopRepository.findAllByOrderByNameAsc();
        return entities.stream()
                .map(BusStopJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public BusStop getBusStopById(String busStopId) {
        Optional<BusStopJpaEntity> entityOpt = busStopRepository.findById(busStopId);
        return entityOpt.map(BusStopJpaEntity::toDomain).orElse(null);
    }

    @Override
    @Transactional
    public BusStop createBusStop(BusStop busStop) {
        if (busStop.getName() == null || busStop.getName().trim().isEmpty()) {
            throw new IllegalArgumentException("Bus stop name is required");
        }
        if (busStop.getRouteId() == null) {
            throw new IllegalArgumentException("Route ID is required when creating a bus stop");
        }
        if (!routeRepository.existsById(busStop.getRouteId())) {
            throw new IllegalArgumentException("Route not found with ID: " + busStop.getRouteId());
        }

        BusStopJpaEntity entity = new BusStopJpaEntity();
        entity.setName(busStop.getName().trim());
        entity.setRouteId(busStop.getRouteId());
        entity.setLatitude(busStop.getLatitude());
        entity.setLongitude(busStop.getLongitude());
        entity.setAddress(busStop.getAddress());
        entity.setDescription(busStop.getDescription());
        entity.setStopOrder(busStop.getStopOrder() != null ? busStop.getStopOrder() : 0);

        BusStopJpaEntity saved = busStopRepository.save(entity);
        return saved.toDomain();
    }

    @Override
    @Transactional
    public BusStop updateBusStop(String busStopId, BusStop busStop) {
        BusStopJpaEntity entity = busStopRepository.findById(busStopId)
                .orElseThrow(() -> new IllegalArgumentException("Bus stop not found with ID: " + busStopId));

        if (busStop.getName() != null && !busStop.getName().trim().isEmpty()) {
            entity.setName(busStop.getName().trim());
        }
        if (busStop.getAddress() != null) {
            entity.setAddress(busStop.getAddress());
        }
        if (busStop.getDescription() != null) {
            entity.setDescription(busStop.getDescription());
        }
        if (busStop.getLatitude() != null) {
            entity.setLatitude(busStop.getLatitude());
        }
        if (busStop.getLongitude() != null) {
            entity.setLongitude(busStop.getLongitude());
        }
        if (busStop.getStopOrder() != null) {
            entity.setStopOrder(busStop.getStopOrder());
        }
        if (busStop.getRouteId() != null) {
            if (!routeRepository.existsById(busStop.getRouteId())) {
                throw new IllegalArgumentException("Route not found with ID: " + busStop.getRouteId());
            }
            entity.setRouteId(busStop.getRouteId());
        }

        BusStopJpaEntity saved = busStopRepository.save(entity);
        return saved.toDomain();
    }

    @Override
    @Transactional
    public void deleteBusStop(String busStopId) {
        if (!busStopRepository.existsById(busStopId)) {
            throw new IllegalArgumentException("Bus stop not found with ID: " + busStopId);
        }
        clearChildReferencesToStop(busStopId);
        busStopRepository.deleteById(busStopId);
    }

    private void clearChildReferencesToStop(String stopId) {
        List<com.login.LoginBus.students.infra.ChildJpaEntity> affected =
                childRepository.findByAnyStopReference(stopId);
        for (com.login.LoginBus.students.infra.ChildJpaEntity child : affected) {
            if (stopId.equals(child.getBusStopId())) child.setBusStopId(null);
        }
        childRepository.saveAll(affected);
    }

    @Override
    public Map<String, Object> getChildRoute(String childId) {
        Map<String, Object> details = getChildRouteDetails(childId);
        if (details.get("routeId") == null) {
            return null;
        }

        Map<String, Object> routeDetails = new HashMap<>();
        routeDetails.put("routeName", details.get("routeName"));
        routeDetails.put("routeId", details.get("routeId"));
        routeDetails.put("busStop", details.getOrDefault("assignedBusStopName", "Not assigned"));

        Map<String, Object> result = new HashMap<>();
        result.put("route", routeDetails);
        return result;
    }

    @Override
    public Map<String, Object> getChildRouteDetails(String childId) {
        if (studentsService == null) {
            throw new IllegalStateException("Students service not available");
        }

        Child child = studentsService.getChildById(childId);
        if (child == null) {
            throw new IllegalArgumentException("Child not found with ID: " + childId);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("childId", child.getId());
        result.put("childName", child.getFullName());
        result.put("availableBusStops", List.of());
        result.put("assignedBusStopName", "Not assigned");
        result.put("hasPendingRouteRequest",
                !routeRequestRepository.findByChildIdAndStatus(childId, RouteRequestStatus.PENDING).isEmpty());

        if (child.getBusId() == null) {
            result.put("assignmentMessage", "No bus assigned to this child");
            return result;
        }

        BusJpaEntity busEntity = busRepository.findById(child.getBusId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Assigned bus not found with ID: " + child.getBusId()));

        result.put("busId", busEntity.getId());
        result.put("busPlateNumber", busEntity.getPlateNumber());

        Long routeId = busEntity.getRouteId();
        if (routeId == null) {
            result.put("assignmentMessage", "No route assigned to the child's bus");
            return result;
        }

        RouteJpaEntity routeEntity = routeRepository.findById(routeId)
                .orElseThrow(() -> new IllegalArgumentException("Route not found with ID: " + routeId));

        result.put("routeId", routeId);
        result.put(
                "routeName",
                routeEntity.getName() != null ? routeEntity.getName() : "Route " + routeId
        );

        List<BusStop> routeStops = busStopRepository.findByRouteIdOrderByStopOrderAsc(routeId).stream()
                .map(BusStopJpaEntity::toDomain)
                .collect(Collectors.toList());
        result.put("availableBusStops", routeStops);

        if (child.getBusStopId() != null) {
            busStopRepository.findById(child.getBusStopId()).ifPresent(stop -> {
                if (stop.getRouteId() != null && stop.getRouteId().equals(routeId)) {
                    result.put("assignedBusStopId", stop.getId());
                    result.put("assignedBusStopName", stop.getName());
                    result.put("assignedBusStopAddress", stop.getAddress());
                } else {
                    result.put(
                            "assignmentMessage",
                            "Current assigned bus stop is outside the child's assigned bus route"
                    );
                }
            });
        }

        return result;
    }

    // ========== Journey Operations ==========

    @Override
    public List<Journey> getJourneysByChildIds(List<String> childIds) {
        List<JourneyJpaEntity> entities = journeyRepository.findByChildIdInOrderByDateDescStartTimeDesc(childIds);
        return entities.stream()
                .map(JourneyJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public Map<String, Object> getJourneySummaryForParent(List<String> childIds) {
        // Get all journeys
        List<Journey> journeys = getJourneysByChildIds(childIds);

        // Count journeys for current month
        String currentMonth = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM"));
        long monthlyCount = journeys.stream()
                .filter(j -> j.getDate() != null && j.getDate().startsWith(currentMonth))
                .count();

        Map<String, Object> result = new HashMap<>();
        result.put("journeys", journeys);
        result.put("monthlyCount", monthlyCount);

        return result;
    }

    @Override
    @Transactional
    public void createSampleJourneys(List<String> childIds) {
        // Implementation for creating sample journey data for testing
        LocalDateTime now = LocalDateTime.now();
        DateTimeFormatter dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");

        for (String childId : childIds) {
            // Create 10-15 sample journeys for the current month
            int journeyCount = 10 + new Random().nextInt(6); // 10-15 journeys

            for (int i = 0; i < journeyCount; i++) {
                Journey journey = new Journey();
                journey.setChildId(childId);
                journey.setChildName("Child " + childId);
                journey.setRouteName("Route " + (i % 3 + 1));
                journey.setRouteId((long) (i % 3 + 1));

                // Alternate between PICKUP and DROPOFF
                journey.setJourneyType(i % 2 == 0 ? JourneyType.PICKUP : JourneyType.DROPOFF);
                journey.setStatus(JourneyStatus.COMPLETED);

                // Distribute across current month
                LocalDateTime journeyDate = now.minusDays(i);
                journey.setDate(journeyDate.format(dateFormatter));

                // Set times
                journey.setStartTime(journeyDate.format(TIME_FORMATTER));
                journey.setEndTime(journeyDate.plusMinutes(30).format(TIME_FORMATTER));

                journey.setStartLocation("Home");
                journey.setEndLocation("School");
                journey.setCreatedAt(System.currentTimeMillis());

                // Convert to JPA entity and save
                JourneyJpaEntity entity = JourneyJpaEntity.fromDomain(journey);
                journeyRepository.save(entity);
            }
        }
    }

    @Override
    public List<Journey> getAllJourneys() {
        List<JourneyJpaEntity> entities = journeyRepository.findAllByOrderByDateDescStartTimeDesc();
        return entities.stream()
                .map(JourneyJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public List<Journey> getJourneysByDateRange(String startDate, String endDate) {
        List<JourneyJpaEntity> entities = journeyRepository.findByDateBetweenOrderByChildIdAndDate(startDate, endDate);
        return entities.stream()
                .map(JourneyJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public List<Map<String, Object>> getWeeklyAttendance(String weekStartDate) {
        LocalDate startDate = LocalDate.parse(weekStartDate);
        LocalDate endDate = startDate.plusDays(4); // Friday

        // Fetch ALL children regardless of whether they have records this week
        List<com.login.LoginBus.students.infra.ChildJpaEntity> allChildren = childRepository.findAll();

        // Fetch all attendance records for the week and group by childId
        List<AttendanceJpaEntity> records = attendanceRepository.findByDateBetween(startDate, endDate);
        Map<String, List<AttendanceJpaEntity>> byChild = records.stream()
                .collect(Collectors.groupingBy(AttendanceJpaEntity::getChildId));

        // Pre-load buses so we can resolve plate numbers without N+1 queries
        Map<Long, BusJpaEntity> busCache = new HashMap<>();
        Map<Long, RouteJpaEntity> routeCache = new HashMap<>();

        List<Map<String, Object>> attendanceList = new ArrayList<>();
        String[] weekDays = {"mon", "tue", "wed", "thu", "fri"};
        LocalDate today = LocalDate.now();
        List<BusTrackingJpaEntity> startedToday = tripsStartedToday();

        // A parent-reported absence settles today's trip before it finishes
        // (earlier days already count a missing record as absent). Looked up
        // once for everyone, and only when this week includes today.
        Set<String> reportedAbsentMorning = Set.of();
        Set<String> reportedAbsentAfternoon = Set.of();
        if (!today.isBefore(startDate) && !today.isAfter(endDate) && !allChildren.isEmpty()) {
            List<String> childIds = allChildren.stream()
                    .map(com.login.LoginBus.students.infra.ChildJpaEntity::getId)
                    .toList();
            reportedAbsentMorning = childIdsWithReportedAbsence(
                    childIds, today, List.of(AbsenceType.MORNING, AbsenceType.MULTIPLE_DAYS));
            reportedAbsentAfternoon = childIdsWithReportedAbsence(
                    childIds, today, List.of(AbsenceType.EVENING, AbsenceType.MULTIPLE_DAYS));
        }

        for (com.login.LoginBus.students.infra.ChildJpaEntity child : allChildren) {
            List<AttendanceJpaEntity> childRecords = byChild.getOrDefault(child.getId(), List.of());

            Map<String, Object> attendance = new HashMap<>();
            attendance.put("childId", child.getId());
            attendance.put("childName", child.getFullName());

            // Resolve bus plate number and route name
            Long busId = child.getBusId();
            if (busId == null) {
                // Fall back to bus recorded in an attendance record
                busId = childRecords.stream()
                        .map(AttendanceJpaEntity::getBusId)
                        .filter(Objects::nonNull)
                        .findFirst().orElse(null);
            }
            if (busId != null) {
                final Long fBusId = busId;
                BusJpaEntity bus = busCache.computeIfAbsent(fBusId,
                        id -> busRepository.findById(id).orElse(null));
                if (bus != null) {
                    attendance.put("busPlateNumber", bus.getPlateNumber());
                    if (bus.getRouteId() != null) {
                        final Long fRouteId = bus.getRouteId();
                        RouteJpaEntity route = routeCache.computeIfAbsent(fRouteId,
                                id -> routeRepository.findById(id).orElse(null));
                        if (route != null) attendance.put("routeName", route.getName());
                    }
                }
            }

            for (int i = 0; i < 5; i++) {
                LocalDate day = startDate.plusDays(i);

                List<String> dayMarks = new ArrayList<>();
                if (day.isAfter(today)) {
                    // Day hasn't happened yet — there can be no attendance to
                    // report, so don't render it as a false "absent".
                    dayMarks.add("pending");
                    dayMarks.add("pending");
                } else {
                    // Today, a trip that hasn't finished may still get its
                    // attendance, so a missing record isn't an absence yet.
                    boolean isToday = day.equals(today);
                    boolean morningOpen = isToday && (busId == null
                            || !"COMPLETED".equals(tripStatusToday(startedToday, busId, TripType.MORNING_PICKUP)));
                    boolean afternoonOpen = isToday && (busId == null
                            || !"COMPLETED".equals(tripStatusToday(startedToday, busId, TripType.AFTERNOON_DROPOFF)));

                    dayMarks.add(attendanceMark(childRecords, day, AttendanceSession.MORNING, morningOpen,
                            isToday && reportedAbsentMorning.contains(child.getId())));
                    dayMarks.add(attendanceMark(childRecords, day, AttendanceSession.AFTERNOON, afternoonOpen,
                            isToday && reportedAbsentAfternoon.contains(child.getId())));
                }
                attendance.put(weekDays[i], dayMarks);
            }

            attendanceList.add(attendance);
        }

        // Sort by child name for a consistent display order
        attendanceList.sort(Comparator.comparing(m -> m.getOrDefault("childName", "").toString()));

        return attendanceList;
    }

    /**
     * "present", "absent" or "pending" for one child's trip on one day.
     * {@code reportedAbsent}: a parent reported the child absent for this trip.
     */
    private String attendanceMark(List<AttendanceJpaEntity> childRecords, LocalDate day,
                                  AttendanceSession session, boolean tripStillOpen,
                                  boolean reportedAbsent) {
        List<AttendanceJpaEntity> records = childRecords.stream()
                .filter(r -> r.getDate().equals(day) && r.getSession() == session)
                .toList();
        // Either half of a session confirms the child was on the bus for it
        // (boarding and drop-off are two checkpoints of the same trip, not
        // independent requirements).
        if (records.stream().anyMatch(r -> r.isBoarded() || r.isDroppedOff())) return "present";
        if (records.stream().anyMatch(AttendanceJpaEntity::isAbsent)) return "absent";
        if (reportedAbsent) return "absent";
        return tripStillOpen ? "pending" : "absent";
    }

    // ========== Bus Operations ==========

    @Override
    public Bus getBusById(Long busId) {
        Optional<BusJpaEntity> entityOpt = busRepository.findById(busId);
        return entityOpt.map(BusJpaEntity::toDomain).orElse(null);
    }

    @Override
    public Bus getBusByPlateNumber(String plateNumber) {
        BusJpaEntity entity = busRepository.findByPlateNumber(plateNumber);
        return entity != null ? entity.toDomain() : null;
    }

    @Override
    public List<Bus> getAllBuses() {
        List<BusJpaEntity> entities = busRepository.findAll();
        return entities.stream()
                .map(BusJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public Bus createBus(Bus bus) {
        if (bus.getPlateNumber() == null || bus.getPlateNumber().trim().isEmpty()) {
            throw new IllegalArgumentException("Plate number is required");
        }
        if (busRepository.findByPlateNumber(bus.getPlateNumber()) != null) {
            throw new IllegalArgumentException("Bus with this plate number already exists");
        }
        if (bus.getConductorId() != null) {
            if (accountsService != null && accountsService.getConductorById(bus.getConductorId()) == null) {
                throw new IllegalArgumentException("Conductor not found with ID: " + bus.getConductorId());
            }
            if (busRepository.findByConductorId(bus.getConductorId()).isPresent()) {
                throw new IllegalArgumentException(
                        "This driver/conductor is already assigned to another bus");
            }
        }

        BusJpaEntity entity = BusJpaEntity.fromDomain(bus);
        try {
            // saveAndFlush (not save) so the INSERT - and the unique
            // constraint check - runs here, inside the try/catch, instead
            // of being deferred to commit after this method has returned.
            BusJpaEntity saved = busRepository.saveAndFlush(entity);
            return saved.toDomain();
        } catch (DataIntegrityViolationException e) {
            throw translateConductorConflict(e);
        }
    }

    @Override
    @Transactional
    public Bus updateBus(Long busId, Map<String, Object> updates) {
        BusJpaEntity existing = busRepository.findById(busId)
                .orElseThrow(() -> new IllegalArgumentException("Bus not found with ID: " + busId));

        if (updates.containsKey("plateNumber")) {
            String plateNumber = (String) updates.get("plateNumber");
            if (plateNumber != null && !plateNumber.trim().isEmpty()) {
                BusJpaEntity byPlate = busRepository.findByPlateNumber(plateNumber);
                if (byPlate != null && !byPlate.getId().equals(busId)) {
                    throw new IllegalArgumentException("Bus with this plate number already exists");
                }
                existing.setPlateNumber(plateNumber);
            }
        }
        if (updates.containsKey("model")) {
            existing.setModel((String) updates.get("model"));
        }
        if (updates.containsKey("capacity")) {
            Object capacity = updates.get("capacity");
            existing.setCapacity(capacity == null ? null : ((Number) capacity).intValue());
        }
        if (updates.containsKey("status")) {
            Object status = updates.get("status");
            existing.setStatus(status == null ? null : BusStatus.valueOf(status.toString()));
        }
        if (updates.containsKey("conductorId")) {
            Object raw = updates.get("conductorId");
            Long conductorId = raw == null ? null : Long.valueOf(raw.toString());

            if (conductorId != null) {
                if (accountsService != null && accountsService.getConductorById(conductorId) == null) {
                    throw new IllegalArgumentException("Conductor not found with ID: " + conductorId);
                }
                busRepository.findByConductorId(conductorId).ifPresent(other -> {
                    if (!other.getId().equals(busId)) {
                        throw new IllegalArgumentException(
                                "This driver/conductor is already assigned to another bus");
                    }
                });
            }

            // null here means the admin explicitly chose "Unassigned" — clear it
            // rather than silently keeping whatever was there before.
            existing.setConductorId(conductorId);
        }
        if (updates.containsKey("routeId")) {
            Object raw = updates.get("routeId");
            Long routeId = raw == null ? null : Long.valueOf(raw.toString());
            if (routeId != null && !routeRepository.existsById(routeId)) {
                throw new IllegalArgumentException("Route not found with ID: " + routeId);
            }
            existing.setRouteId(routeId);
        }
        if (updates.containsKey("photoUrl")) {
            existing.setPhotoUrl((String) updates.get("photoUrl"));
        }

        BusJpaEntity saved;
        try {
            // saveAndFlush, not save - see createBus for why.
            saved = busRepository.saveAndFlush(existing);
        } catch (DataIntegrityViolationException e) {
            throw translateConductorConflict(e);
        }
        return saved.toDomain();
    }

    /**
     * Turns the DB-level unique constraint violation on buses.conductor_id
     * into the same friendly message the app-level check above already
     * throws - that check only rejects an assignment saved before this
     * request started, so two concurrent requests can both pass it and
     * both reach save(); the constraint is what actually stops the second
     * one, and this keeps its error looking the same to the caller.
     */
    private IllegalArgumentException translateConductorConflict(DataIntegrityViolationException e) {
        String message = String.valueOf(e.getMostSpecificCause());
        if (message.toLowerCase().contains("conductor_id")) {
            return new IllegalArgumentException(
                    "This driver/conductor is already assigned to another bus");
        }
        return new IllegalArgumentException("Could not save bus: " + e.getMostSpecificCause().getMessage());
    }

    @Override
    @Transactional
    public void deleteBus(Long busId) {
        if (!busRepository.existsById(busId)) {
            throw new IllegalArgumentException("Bus not found with ID: " + busId);
        }
        busRepository.deleteById(busId);
    }

    // ========== Route Operations ==========

    @Override
    public List<Route> getAllRoutes() {
        List<RouteJpaEntity> entities = routeRepository.findAll();
        return entities.stream()
                .map(RouteJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public Route getRouteById(Long routeId) {
        Optional<RouteJpaEntity> entityOpt = routeRepository.findById(routeId);
        return entityOpt.map(RouteJpaEntity::toDomain).orElse(null);
    }

    @Override
    @Transactional(readOnly = true)
    public List<User> getParentsForRoute(Long routeId) {
        if (accountsService == null) {
            return List.of();
        }

        List<Long> busIds = busRepository.findByRouteId(routeId).stream()
                .map(BusJpaEntity::getId)
                .toList();

        if (busIds.isEmpty()) {
            return List.of();
        }

        Set<Long> parentIds = busIds.stream()
                .flatMap(busId -> childRepository.findByBusId(busId).stream())
                .map(ChildJpaEntity::getParentId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        return parentIds.stream()
                .map(accountsService::getUserById)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(User::getFullName, Comparator.nullsLast(String::compareToIgnoreCase)))
                .toList();
    }

    @Override
    @Transactional
    public Route createRoute(Route route) {
        if (route.getName() == null || route.getName().trim().isEmpty()) {
            throw new IllegalArgumentException("Route name is required");
        }

        RouteJpaEntity entity = RouteJpaEntity.fromDomain(route);
        RouteJpaEntity saved = routeRepository.save(entity);
        return saved.toDomain();
    }

    @Override
    @Transactional
    public Route updateRoute(Long routeId, Route route) {
        Optional<RouteJpaEntity> existingOpt = routeRepository.findById(routeId);
        if (existingOpt.isEmpty()) {
            throw new IllegalArgumentException("Route not found with ID: " + routeId);
        }

        RouteJpaEntity existing = existingOpt.get();

        if (route.getName() != null && !route.getName().trim().isEmpty()) {
            existing.setName(route.getName());
        }
        if (route.getDescription() != null) {
            existing.setDescription(route.getDescription());
        }
        if (route.getStartLocation() != null) {
            existing.setStartLocation(route.getStartLocation());
        }
        if (route.getEndLocation() != null) {
            existing.setEndLocation(route.getEndLocation());
        }

        RouteJpaEntity saved = routeRepository.save(existing);
        return saved.toDomain();
    }

    @Override
    @Transactional
    public void deleteRoute(Long routeId) {
        if (!routeRepository.existsById(routeId)) {
            throw new IllegalArgumentException("Route not found with ID: " + routeId);
        }
        routeRepository.deleteById(routeId);
    }

    // ========== Parent-Facing Bus Operations ==========

    @Override
    public Map<String, Object> getAssignedBusDetailsForParent(Long parentId) {
        Map<String, Object> result = new HashMap<>();

        if (studentsService == null) return result;

        // 1. Get all children for this parent
        List<Child> children = studentsService.getChildrenForParent(parentId);

        // 2. Find the first child that has a bus assigned
        Long busId = children.stream()
                .map(Child::getBusId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);

        if (busId == null) return result;

        // 3. Load the bus
        Optional<BusJpaEntity> busOpt = busRepository.findById(busId);
        if (busOpt.isEmpty()) return result;

        Bus bus = busOpt.get().toDomain();
        result.put("bus", bus);

        // 4. Load the conductor from the bus
        if (bus.getConductorId() != null && accountsService != null) {
            Conductor conductor = accountsService.getConductorById(bus.getConductorId());
            if (conductor != null) {
                result.put("conductor", conductor);
            }
        }

        return result;
    }

    // ========== Parent Bus Stop Assignment Operations ==========

    @Override
    @Transactional
    public void selectBusStop(String childId, String busStopId) {
        if (studentsService == null) {
            throw new IllegalStateException("Students service not available");
        }

        Child child = studentsService.getChildById(childId);
        if (child == null) {
            throw new IllegalArgumentException("Child not found with ID: " + childId);
        }

        BusStopJpaEntity stop = busStopRepository.findById(busStopId)
                .orElseThrow(() -> new IllegalArgumentException("Bus stop not found with ID: " + busStopId));
        if (stop.getRouteId() == null) {
            throw new IllegalArgumentException("Selected bus stop is not assigned to any route");
        }

        if (child.getBusId() == null) {
            // A parent browsing routes for the first time has no bus yet —
            // pick the one bus that serves this stop's route automatically,
            // the same way an approved route request does.
            List<BusJpaEntity> routeBuses = busRepository.findByRouteId(stop.getRouteId());
            if (routeBuses.isEmpty()) {
                throw new IllegalArgumentException("No bus currently serves this stop's route");
            }
            if (routeBuses.size() > 1) {
                throw new IllegalArgumentException(
                        "More than one bus serves this route — ask the admin to assign a bus first"
                );
            }
            studentsService.assignBus(childId, routeBuses.get(0).getId());
        } else {
            BusJpaEntity busEntity = busRepository.findById(child.getBusId())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Assigned bus not found with ID: " + child.getBusId()));
            if (busEntity.getRouteId() == null) {
                throw new IllegalArgumentException("Cannot assign bus stop: no route is assigned to the child's bus");
            }
            if (!busEntity.getRouteId().equals(stop.getRouteId())) {
                throw new IllegalArgumentException(
                        "Selected bus stop does not belong to the route assigned to the child's bus"
                );
            }
        }

        studentsService.assignBusStop(childId, busStopId);
    }

    @Override
    @Transactional
    public RouteRequest approveRouteRequest(Long requestId, Long routeId) {
        if (studentsService == null) {
            throw new IllegalStateException("Students service not available");
        }

        RouteRequestJpaEntity requestEntity = routeRequestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Route request not found with ID: " + requestId));

        if (requestEntity.getStatus() != RouteRequestStatus.PENDING) {
            throw new IllegalArgumentException("Only PENDING requests can be approved");
        }

        if (!routeRepository.existsById(routeId)) {
            throw new IllegalArgumentException("Route not found with ID: " + routeId);
        }

        Child child = studentsService.getChildById(requestEntity.getChildId());
        if (child == null) {
            throw new IllegalArgumentException("Child not found with ID: " + requestEntity.getChildId());
        }
        if (child.getBusId() != null) {
            BusJpaEntity busEntity = busRepository.findById(child.getBusId())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Assigned bus not found with ID: " + child.getBusId()));
            if (busEntity.getRouteId() != null && !busEntity.getRouteId().equals(routeId)) {
                throw new IllegalArgumentException(
                        "Approved route must match the route assigned to the child's bus"
                );
            }
        }

        // Create a new bus stop from the request location
        BusStopJpaEntity newStop = new BusStopJpaEntity();
        newStop.setLatitude(requestEntity.getLatitude());
        newStop.setLongitude(requestEntity.getLongitude());
        newStop.setAddress(requestEntity.getAddress() != null ? requestEntity.getAddress() : "");
        newStop.setDescription(requestEntity.getDescription() != null ? requestEntity.getDescription() : "");
        newStop.setName(requestEntity.getAddress() != null && !requestEntity.getAddress().isEmpty()
                ? requestEntity.getAddress()
                : "Stop (" + requestEntity.getLatitude() + ", " + requestEntity.getLongitude() + ")");
        newStop.setRouteId(routeId);
        newStop.setStopOrder(0);

        BusStopJpaEntity savedStop = busStopRepository.save(newStop);

        // If the child has no bus yet, and exactly one bus already serves
        // this route, assign it now — otherwise the child stays stopless-on-
        // paper: route/stop details stay hidden until a bus is picked, even
        // though the request was just approved. Ambiguous (0 or 2+ buses on
        // the route) is left for the admin to resolve via the normal child
        // edit flow, rather than guessing.
        if (child.getBusId() == null) {
            List<BusJpaEntity> routeBuses = busRepository.findByRouteId(routeId);
            if (routeBuses.size() == 1) {
                studentsService.assignBus(requestEntity.getChildId(), routeBuses.get(0).getId());
            }
        }

        // Link the child to the new stop
        studentsService.assignBusStop(requestEntity.getChildId(), savedStop.getId());

        // Mark the request as approved
        requestEntity.setStatus(RouteRequestStatus.APPROVED);
        RouteRequestJpaEntity saved = routeRequestRepository.save(requestEntity);

        RouteJpaEntity routeEntity = routeRepository.findById(routeId).orElse(null);
        notifyParentRouteRequestDecided(saved, child, true,
                routeEntity != null && routeEntity.getName() != null ? routeEntity.getName() : "Route " + routeId,
                savedStop.getName());

        return saved.toDomain();
    }

    @Override
    @Transactional
    public RouteRequest createRouteRequest(RouteRequest request) {
        RouteRequestJpaEntity entity = RouteRequestJpaEntity.fromDomain(request);
        RouteRequestJpaEntity saved = routeRequestRepository.save(entity);

        notifyAdminsRouteRequestSubmitted(saved);

        return saved.toDomain();
    }

    @Override
    @Transactional
    public RouteRequest rejectRouteRequest(Long requestId) {
        RouteRequestJpaEntity requestEntity = routeRequestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Route request not found with ID: " + requestId));

        if (requestEntity.getStatus() != RouteRequestStatus.PENDING) {
            throw new IllegalArgumentException("Only PENDING requests can be rejected");
        }

        requestEntity.setStatus(RouteRequestStatus.REJECTED);
        RouteRequestJpaEntity saved = routeRequestRepository.save(requestEntity);

        Child child = studentsService != null ? studentsService.getChildById(saved.getChildId()) : null;
        notifyParentRouteRequestDecided(saved, child, false, null, null);

        return saved.toDomain();
    }

    private void notifyAdminsRouteRequestSubmitted(RouteRequestJpaEntity request) {
        try {
            if (notificationsPublicService == null || accountsService == null) return;
            List<Long> adminIds = adminUserIds();
            if (adminIds.isEmpty()) return;

            String childName = resolveChildName(request.getChildId());

            notificationsPublicService.sendNotificationToUsers(
                    adminIds,
                    request.getParentId(),
                    NotificationType.INFO,
                    NotificationCategory.ROUTE_REQUEST_SUBMITTED,
                    "New bus stop request",
                    childName + "'s parent requested a new bus stop — pending your approval.",
                    Map.of("childName", childName)
            );
        } catch (Exception e) {
            // Don't fail the request submission if notification delivery fails
        }
    }

    private void notifyParentRouteRequestDecided(
            RouteRequestJpaEntity request, Child child, boolean approved, String routeName, String stopName) {
        try {
            if (notificationsPublicService == null || request.getParentId() == null) return;

            String childName = child != null ? child.getFullName() : resolveChildName(request.getChildId());

            if (approved) {
                notificationsPublicService.sendNotification(
                        request.getParentId(),
                        null,
                        NotificationType.INFO,
                        NotificationCategory.ROUTE_REQUEST_APPROVED,
                        "Bus stop request approved",
                        "Your requested bus stop for " + childName + " was approved.",
                        Map.of(
                                "childName", childName,
                                "routeName", routeName != null ? routeName : "",
                                "stopName", stopName != null ? stopName : ""
                        )
                );
            } else {
                notificationsPublicService.sendNotification(
                        request.getParentId(),
                        null,
                        NotificationType.INFO,
                        NotificationCategory.ROUTE_REQUEST_REJECTED,
                        "Bus stop request declined",
                        "Your requested bus stop for " + childName + " was declined.",
                        Map.of("childName", childName)
                );
            }
        } catch (Exception e) {
            // Don't fail the approval/rejection flow if notification delivery fails
        }
    }

    private String resolveChildName(String childId) {
        if (studentsService == null) return "A child";
        Child child = studentsService.getChildById(childId);
        return child != null ? child.getFullName() : "A child";
    }

    private List<Long> adminUserIds() {
        return accountsService.getUsersByRole(UserRole.ADMIN)
                .stream()
                .map(User::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    // ========== TransportPublicService Implementation ==========

    @Override
    public BusTracking getActiveBusTracking(String childId) {
        return getActiveBusTrackingForChild(childId);
    }

    @Override
    public BusTracking getActiveBusTrackingForBus(Long busId) {
        Optional<BusTrackingJpaEntity> entityOpt =
                busTrackingRepository.findActiveBusTrackingByBusId(busId);

        return entityOpt.map(BusTrackingJpaEntity::toDomain).orElse(null);
    }

    @Override
    public Bus getAssignedBusForUser(Long userId) {
        if (userId == null || conductorRepository == null) {
            return null;
        }

        Optional<com.login.LoginBus.accounts.infra.ConductorJpaEntity> conductorOpt =
                conductorRepository.findByUserId(userId);

        if (conductorOpt.isEmpty()) {
            return null;
        }

        return busRepository.findByConductorId(conductorOpt.get().getId())
                .map(BusJpaEntity::toDomain)
                .orElse(null);
    }

    @Override
    public Journey getJourneyById(Long journeyId) {
        Optional<JourneyJpaEntity> entityOpt = journeyRepository.findById(journeyId);
        return entityOpt.map(JourneyJpaEntity::toDomain).orElse(null);
    }
}