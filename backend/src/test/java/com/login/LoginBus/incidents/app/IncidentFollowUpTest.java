package com.login.LoginBus.incidents.app;

import com.login.LoginBus.accounts.app.AccountsPublicService;
import com.login.LoginBus.accounts.domain.User;
import com.login.LoginBus.accounts.domain.UserRole;
import com.login.LoginBus.incidents.api.dto.UpdateIncidentRequest;
import com.login.LoginBus.incidents.domain.IncidentStatus;
import com.login.LoginBus.incidents.domain.IncidentType;
import com.login.LoginBus.incidents.domain.JourneyImpact;
import com.login.LoginBus.incidents.infra.IncidentAttachmentRepository;
import com.login.LoginBus.incidents.infra.IncidentAttachmentStorage;
import com.login.LoginBus.incidents.infra.IncidentJpaEntity;
import com.login.LoginBus.incidents.infra.IncidentRepository;
import com.login.LoginBus.notifications.app.NotificationsPublicService;
import com.login.LoginBus.notifications.domain.NotificationCategory;
import com.login.LoginBus.notifications.domain.NotificationType;
import com.login.LoginBus.students.app.StudentsPublicService;
import com.login.LoginBus.students.domain.Child;
import com.login.LoginBus.transport.app.TransportPublicService;
import com.login.LoginBus.transport.domain.Bus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Who is told when an incident is resolved or its journey impact changes.
 *
 * Setup: admin 1, driver 2 (bus 12), another driver 3 (bus 99), parents
 * 101 and 102 with children on bus 12.
 */
class IncidentFollowUpTest {

    private IncidentRepository incidentRepository;
    private AccountsPublicService accountsService;
    private StudentsPublicService studentsService;
    private TransportPublicService transportService;
    private NotificationsPublicService notificationsService;
    private IncidentServiceImpl service;

    /** recipients per notification title, merged across calls */
    private final Map<String, Set<Long>> sentTo = new HashMap<>();
    private final List<Map<String, String>> sentParams = new ArrayList<>();
    private final List<String> sentMessages = new ArrayList<>();

    @BeforeEach
    void setUp() {
        incidentRepository = mock(IncidentRepository.class);
        accountsService = mock(AccountsPublicService.class);
        studentsService = mock(StudentsPublicService.class);
        transportService = mock(TransportPublicService.class);
        notificationsService = mock(NotificationsPublicService.class);

        service = new IncidentServiceImpl(
                incidentRepository,
                accountsService,
                studentsService,
                transportService,
                notificationsService,
                mock(IncidentAttachmentRepository.class),
                mock(IncidentAttachmentStorage.class)
        );

        when(accountsService.getUserById(1L)).thenReturn(user(1L, UserRole.ADMIN));
        when(accountsService.getUserById(2L)).thenReturn(user(2L, UserRole.DRIVER));
        when(accountsService.getUserById(3L)).thenReturn(user(3L, UserRole.DRIVER));
        when(accountsService.getUserById(101L)).thenReturn(user(101L, UserRole.PARENT));
        when(accountsService.getUsersByRole(UserRole.ADMIN)).thenReturn(List.of(user(1L, UserRole.ADMIN)));

        when(transportService.getAssignedBusForUser(2L)).thenReturn(bus(12L));
        when(transportService.getAssignedBusForUser(3L)).thenReturn(bus(99L));
        when(transportService.getBusById(12L)).thenReturn(bus(12L));

        Child sick = child("sick", 101L, 12L);
        Child other = child("other", 102L, 12L);
        when(studentsService.childExists("sick")).thenReturn(true);
        when(studentsService.getChildById("sick")).thenReturn(sick);
        when(studentsService.getChildrenForBus(12L)).thenReturn(List.of(sick, other));
        when(studentsService.getChildrenForBus(99L)).thenReturn(List.of());

        when(incidentRepository.save(any(IncidentJpaEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        doAnswer(invocation -> {
            List<Long> recipients = invocation.getArgument(0);
            sentTo.computeIfAbsent(invocation.getArgument(4), k -> new HashSet<>()).addAll(recipients);
            sentMessages.add(invocation.getArgument(5));
            sentParams.add(invocation.getArgument(6));
            return null;
        }).when(notificationsService).sendNotificationToUsers(
                anyList(), any(), any(NotificationType.class), any(NotificationCategory.class),
                anyString(), anyString(), anyMap());
    }

    // ── Resolving ─────────────────────────────────────────────────────

    @Test
    void resolvingChildIncidentThatDelayedTheBusTellsEveryoneWhoWasTold() {
        IncidentJpaEntity incident = sickChildIncident(JourneyImpact.DELAYED);
        incident.setAffectedBusIds(Set.of(12L));
        stubIncident(incident);

        service.resolveIncident(50L, jwtFor(2L));

        // Admin and the sick child's parent see which incident; the other bus
        // parent only learns the disruption is over. The driver who resolved
        // it is not notified.
        assertEquals(Set.of(1L, 101L, 102L), sentTo.get("Incident resolved"));
        assertTrue(sentParams.contains(Map.of("kind", "RESOLVED_DETAILED")));
        assertTrue(sentParams.contains(Map.of("kind", "RESOLVED_OPERATIONAL")));
        int operational = sentParams.indexOf(Map.of("kind", "RESOLVED_OPERATIONAL"));
        assertFalse(sentMessages.get(operational).contains("fever"));
    }

    @Test
    void resolvingChildIncidentWithNoJourneyImpactDoesNotTellOtherParents() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));

        service.resolveIncident(50L, jwtFor(2L));

        assertEquals(Set.of(1L, 101L), sentTo.get("Incident resolved"));
        verify(studentsService, never()).getChildrenForBus(anyLong());
    }

    @Test
    void resolvingAfterTheJourneyWentBackToNormalStillTellsTheBusParents() {
        // Reviewer's case: the incident delays the bus (bus parents are told),
        // its impact goes back to NONE, then it is resolved.
        IncidentJpaEntity incident = sickChildIncident(JourneyImpact.DELAYED);
        incident.setAffectedBusIds(Set.of(12L));
        stubIncident(incident);
        service.updateIncident(50L, jwtFor(2L), impact(JourneyImpact.NONE));
        sentTo.clear();
        sentParams.clear();
        sentMessages.clear();

        service.resolveIncident(50L, jwtFor(2L));

        assertEquals(Set.of(1L, 101L, 102L), sentTo.get("Incident resolved"));
        int operational = sentParams.indexOf(Map.of("kind", "RESOLVED_OPERATIONAL"));
        assertTrue(operational >= 0);
        assertFalse(sentMessages.get(operational).contains("fever"));
    }

    @Test
    void journeyWasAffectedSurvivesSavingAndLoading() {
        IncidentJpaEntity incident = sickChildIncident(JourneyImpact.DELAYED);
        incident.setJourneyImpact(JourneyImpact.NONE);
        assertTrue(incident.toDomain().isJourneyWasAffected());
        assertTrue(IncidentJpaEntity.fromDomain(incident.toDomain()).isJourneyWasAffected());

        // A newly reported incident that delays the bus is flagged from the start.
        var reported = sickChildIncident(JourneyImpact.NONE).toDomain();
        reported.setJourneyImpact(JourneyImpact.STOPPED);
        assertTrue(IncidentJpaEntity.fromDomain(reported).isJourneyWasAffected());

        assertFalse(sickChildIncident(JourneyImpact.NONE).toDomain().isJourneyWasAffected());
    }

    @Test
    void adminResolvingTellsTheDriverWhoReportedIt() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));

        service.resolveIncident(50L, jwtFor(1L));

        assertEquals(Set.of(2L, 101L), sentTo.get("Incident resolved"));
    }

    @Test
    void failedNotificationKeepsTheIncidentActive() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));
        doThrow(new RuntimeException("push down")).when(notificationsService).sendNotificationToUsers(
                anyList(), any(), any(NotificationType.class), any(NotificationCategory.class),
                anyString(), anyString(), anyMap());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.resolveIncident(50L, jwtFor(2L)));
        assertTrue(error.getMessage().startsWith("Incident was not resolved"));
    }

    // ── Changing the journey impact ───────────────────────────────────

    @Test
    void sickChildNowStoppingTheBusAddsTheBusAndTellsAllItsParents() {
        IncidentJpaEntity incident = sickChildIncident(JourneyImpact.NONE);
        stubIncident(incident);

        var updated = service.updateIncident(50L, jwtFor(2L), impact(JourneyImpact.STOPPED));

        assertEquals(Set.of(12L), updated.getAffectedBusIds());
        assertEquals(Set.of(1L, 101L, 102L), sentTo.get("Incident update"));
        assertEquals(List.of(Map.of("kind", "IMPACT_CHANGED", "journeyImpact", "STOPPED")), sentParams);
        assertFalse(sentMessages.get(0).contains("fever"));
    }

    @Test
    void journeyBackToNormalTellsTheParentsWhoHeardItWasDelayed() {
        IncidentJpaEntity incident = sickChildIncident(JourneyImpact.DELAYED);
        incident.setAffectedBusIds(Set.of(12L));
        stubIncident(incident);

        service.updateIncident(50L, jwtFor(2L), impact(JourneyImpact.NONE));

        assertEquals(Set.of(1L, 101L, 102L), sentTo.get("Incident update"));
        assertEquals("NONE", sentParams.get(0).get("journeyImpact"));
    }

    @Test
    void editingOnlyTheDescriptionSendsNothing() {
        stubIncident(sickChildIncident(JourneyImpact.DELAYED));

        UpdateIncidentRequest request = new UpdateIncidentRequest();
        request.setDescription("Child has a high fever");
        service.updateIncident(50L, jwtFor(2L), request);

        verifyNoInteractions(notificationsService);
    }

    @Test
    void savingTheSameImpactAgainSendsNothing() {
        stubIncident(sickChildIncident(JourneyImpact.DELAYED));

        service.updateIncident(50L, jwtFor(2L), impact(JourneyImpact.DELAYED));

        verifyNoInteractions(notificationsService);
    }

    // ── helpers ───────────────────────────────────────────────────────

    private void stubIncident(IncidentJpaEntity incident) {
        when(incidentRepository.findById(50L)).thenReturn(Optional.of(incident));
    }

    private UpdateIncidentRequest impact(JourneyImpact impact) {
        UpdateIncidentRequest request = new UpdateIncidentRequest();
        request.setJourneyImpact(impact);
        return request;
    }

    /** Reported by driver 2 about one child on bus 12, without the bus itself. */
    private IncidentJpaEntity sickChildIncident(JourneyImpact impact) {
        IncidentJpaEntity entity = new IncidentJpaEntity();
        entity.setId(50L);
        entity.setType(IncidentType.MEDICAL);
        entity.setDescription("Child has a fever");
        entity.setStatus(IncidentStatus.ACTIVE);
        entity.setJourneyImpact(impact);
        entity.setCreatedBy(2L);
        entity.setCreatedAt(System.currentTimeMillis());
        entity.setAffectedBusIds(Set.of());
        entity.setAffectedChildIds(Set.of("sick"));
        entity.setRelatedTrackingIds(Set.of());
        return entity;
    }

    private Bus bus(Long id) {
        Bus bus = new Bus();
        bus.setId(id);
        return bus;
    }

    private Child child(String id, Long parentId, Long busId) {
        Child child = new Child();
        child.setId(id);
        child.setParentId(parentId);
        child.setBusId(busId);
        return child;
    }

    private User user(Long id, UserRole role) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        return user;
    }

    private Jwt jwtFor(Long userId) {
        Instant now = Instant.now();
        return new Jwt(
                "test-token",
                now,
                now.plusSeconds(3600),
                Map.of("alg", "none"),
                Map.of("sub", userId.toString(), "user_id", userId)
        );
    }
}
