package com.login.LoginBus.transport.infra;

import com.login.LoginBus.transport.domain.TripType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * Repository for BusTracking JPA entities.
 * This is infrastructure layer - handles database operations only.
 */
@Repository
public interface BusTrackingRepository extends JpaRepository<BusTrackingJpaEntity, String> {

    /**
     * Find the latest bus tracking for a specific child.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.childId = :childId ORDER BY bt.updatedAt DESC LIMIT 1")
    BusTrackingJpaEntity findLatestByChildId(@Param("childId") String childId);

    /**
     * Find the latest bus tracking for a specific route.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.routeId = :routeId ORDER BY bt.updatedAt DESC LIMIT 1")
    BusTrackingJpaEntity findLatestByRouteId(@Param("routeId") Long routeId);

    /**
     * Find active bus tracking for a specific child.
     * Active means status is not NOT_IN_ROUTE.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.childId = :childId AND bt.status <> 'NOT_IN_ROUTE' ORDER BY bt.updatedAt DESC LIMIT 1")
    Optional<BusTrackingJpaEntity> findActiveBusTrackingByChildId(@Param("childId") String childId);

    /**
     * Find active bus tracking for a specific route.
     * Active means status is not NOT_IN_ROUTE.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.routeId = :routeId AND bt.status <> 'NOT_IN_ROUTE' ORDER BY bt.updatedAt DESC LIMIT 1")
    Optional<BusTrackingJpaEntity> findActiveBusTrackingByRouteId(@Param("routeId") Long routeId);

    /**
     * Find active bus tracking for a specific conductor.
     * Active means status is not NOT_IN_ROUTE.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.conductorId = :conductorId AND bt.status <> 'NOT_IN_ROUTE' ORDER BY bt.updatedAt DESC LIMIT 1")
    Optional<BusTrackingJpaEntity> findActiveBusTrackingByConductorId(@Param("conductorId") Long conductorId);

    /**
     * Find active bus tracking for a specific bus.
     * Used by features that need to know whether a bus is currently
     * involved in an active transport operation.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.busId = :busId AND bt.status <> 'NOT_IN_ROUTE' ORDER BY bt.updatedAt DESC LIMIT 1")
    Optional<BusTrackingJpaEntity> findActiveBusTrackingByBusId(@Param("busId") Long busId);

    /**
     * Every currently-active tracking row for a bus, not just the most
     * recent — a bus should only ever have one, but a journey that never
     * got explicitly ended (app killed/crashed mid-trip) leaves its row
     * stuck "active" forever otherwise, and a later journey's lookups can
     * pick up that stale one instead of the real current trip.
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.busId = :busId AND bt.status <> 'NOT_IN_ROUTE'")
    List<BusTrackingJpaEntity> findAllActiveBusTrackingByBusId(@Param("busId") Long busId);

    /**
     * Find every tracking record touched since the given timestamp (used to
     * find "today's" records), regardless of status — including ones that
     * have since ended and gone back to NOT_IN_ROUTE, which the "active"
     * queries above deliberately exclude.
     *
     * @param sinceMillis Epoch millis for the start of the window (e.g. midnight today)
     * @return All matching tracking records, most recently updated first
     */
    @Query("SELECT bt FROM BusTrackingJpaEntity bt WHERE bt.updatedAt >= :sinceMillis ORDER BY bt.updatedAt DESC")
    List<BusTrackingJpaEntity> findAllUpdatedSince(@Param("sinceMillis") Long sinceMillis);

    boolean existsByBusIdAndTripTypeAndEndedAtGreaterThanEqual(Long busId, TripType tripType, Long sinceMillis);

    /**
     * Whether this bus's morning journey was properly ended today. Ending it
     * requires every child then on the bus to be marked present or absent, so
     * afterwards a child with no morning record must have joined the bus later
     * and has no morning attendance to take.
     */
    default boolean isMorningJourneyCompletedToday(Long busId) {
        long startOfDay = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return existsByBusIdAndTripTypeAndEndedAtGreaterThanEqual(busId, TripType.MORNING_PICKUP, startOfDay);
    }
}