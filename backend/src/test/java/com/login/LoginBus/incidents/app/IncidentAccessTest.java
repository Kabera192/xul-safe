package com.login.LoginBus.incidents.app;

import com.login.LoginBus.accounts.app.AccountsPublicService;
import com.login.LoginBus.accounts.domain.User;
import com.login.LoginBus.accounts.domain.UserRole;
import com.login.LoginBus.incidents.domain.IncidentStatus;
import com.login.LoginBus.incidents.domain.IncidentType;
import com.login.LoginBus.incidents.domain.JourneyImpact;
import com.login.LoginBus.incidents.infra.IncidentAttachmentRepository;
import com.login.LoginBus.incidents.infra.IncidentAttachmentStorage;
import com.login.LoginBus.incidents.infra.IncidentJpaEntity;
import com.login.LoginBus.incidents.infra.IncidentRepository;
import com.login.LoginBus.notifications.app.NotificationsPublicService;
import com.login.LoginBus.students.app.StudentsPublicService;
import com.login.LoginBus.students.domain.Child;
import com.login.LoginBus.transport.app.TransportPublicService;
import com.login.LoginBus.transport.domain.Bus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Who may read the full record of a single incident.
 *
 * Setup: admin 1, driver 2 (bus 12), another driver 3 (bus 99), parents
 * 101 and 102 with children on bus 12.
 */
class IncidentAccessTest {

    private IncidentRepository incidentRepository;
    private AccountsPublicService accountsService;
    private StudentsPublicService studentsService;
    private TransportPublicService transportService;
    private NotificationsPublicService notificationsService;
    private IncidentServiceImpl service;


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

    }

    // ── Reading a single incident ─────────────────────────────────────

    @Test
    void adminCanReadAnyIncident() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));
        assertEquals("Child has a fever", service.getIncidentById(50L, jwtFor(1L)).getDescription());
    }

    @Test
    void driverCanReadIncidentOnTheirOwnBus() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));
        assertNotNull(service.getIncidentById(50L, jwtFor(2L)));
    }

    @Test
    void driverOfAnotherBusCannotReadIncident() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));
        assertThrows(AccessDeniedException.class, () -> service.getIncidentById(50L, jwtFor(3L)));
    }

    @Test
    void parentCannotReadFullIncidentRecord() {
        stubIncident(sickChildIncident(JourneyImpact.NONE));
        assertThrows(AccessDeniedException.class, () -> service.getIncidentById(50L, jwtFor(101L)));
    }

    // ── helpers ───────────────────────────────────────────────────────

    private void stubIncident(IncidentJpaEntity incident) {
        when(incidentRepository.findById(50L)).thenReturn(Optional.of(incident));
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
