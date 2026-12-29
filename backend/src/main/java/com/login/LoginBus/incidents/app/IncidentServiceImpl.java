package com.login.LoginBus.incidents.app;

import com.login.LoginBus.accounts.app.AccountsPublicService;
import com.login.LoginBus.accounts.domain.User;
import com.login.LoginBus.accounts.domain.UserRole;
import com.login.LoginBus.incidents.api.dto.CreateIncidentRequest;
import com.login.LoginBus.incidents.api.dto.UpdateIncidentRequest;
import com.login.LoginBus.incidents.api.dto.ParentIncidentResponse;
import com.login.LoginBus.incidents.domain.Incident;
import com.login.LoginBus.incidents.domain.IncidentStatus;
import com.login.LoginBus.incidents.domain.JourneyImpact;
import com.login.LoginBus.incidents.infra.IncidentJpaEntity;
import com.login.LoginBus.incidents.infra.IncidentRepository;
import com.login.LoginBus.notifications.app.NotificationsPublicService;
import com.login.LoginBus.notifications.domain.NotificationCategory;
import com.login.LoginBus.notifications.domain.NotificationType;
import com.login.LoginBus.students.app.StudentsPublicService;
import com.login.LoginBus.students.domain.Child;
import com.login.LoginBus.transport.app.TransportPublicService;
import com.login.LoginBus.transport.domain.Bus;
import com.login.LoginBus.transport.domain.BusTracking;
import com.login.LoginBus.incidents.domain.IncidentAttachment;
import com.login.LoginBus.incidents.domain.IncidentAttachmentType;
import com.login.LoginBus.incidents.infra.IncidentAttachmentJpaEntity;
import com.login.LoginBus.incidents.infra.IncidentAttachmentRepository;
import com.login.LoginBus.incidents.infra.IncidentAttachmentStorage;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Service implementation for incident operations.
 */
@Service
public class IncidentServiceImpl implements IncidentService {

    private final IncidentRepository incidentRepository;
    private final AccountsPublicService accountsService;
    private final StudentsPublicService studentsService;
    private final TransportPublicService transportService;
    private final NotificationsPublicService notificationsService;
    private final IncidentAttachmentRepository attachmentRepository;
private final IncidentAttachmentStorage attachmentStorage;

    public IncidentServiceImpl(
            IncidentRepository incidentRepository,
            AccountsPublicService accountsService,
            StudentsPublicService studentsService,
            TransportPublicService transportService,
            NotificationsPublicService notificationsService,
            IncidentAttachmentRepository attachmentRepository,
        IncidentAttachmentStorage attachmentStorage
    ) {
        this.incidentRepository = incidentRepository;
        this.accountsService = accountsService;
        this.studentsService = studentsService;
        this.transportService = transportService;
        this.notificationsService = notificationsService;
        this.attachmentRepository = attachmentRepository;
    this.attachmentStorage = attachmentStorage;
    }

    @Override
    @Transactional
    public Incident createIncident(Jwt jwt, CreateIncidentRequest request) {
        Long userId = getAuthenticatedUserId(jwt);
        User user = requireAllowedIncidentUser(userId);

        validateCreateRequest(request);

        Set<Long> affectedBusIds = copyLongSet(request.getAffectedBusIds());
        Set<String> affectedChildIds = copyStringSet(request.getAffectedChildIds());

        validateAffectedReferences(affectedBusIds, affectedChildIds);

        if (isTransportUser(user)) {
            validateTransportUserTargets(
                    userId,
                    affectedBusIds,
                    affectedChildIds
            );
        }

        Incident incident = new Incident();
        incident.setType(request.getType());
        incident.setDescription(request.getDescription().trim());
        incident.setJourneyImpact(request.getJourneyImpact());

        // Lifecycle information is controlled by the backend.
        incident.setStatus(IncidentStatus.ACTIVE);
        incident.setCreatedBy(userId);
        incident.setCreatedAt(System.currentTimeMillis());
        incident.setResolvedBy(null);
        incident.setResolvedAt(null);

        incident.setAffectedBusIds(affectedBusIds);
        incident.setAffectedChildIds(affectedChildIds);

        /*
         * Capture the active transport sessions that existed when the
         * incident was created.
         *
         * These IDs are historical context and are not recalculated later.
         */
        Set<String> trackingIds = new HashSet<>();

        for (Long busId : affectedBusIds) {
            BusTracking tracking =
                    transportService.getActiveBusTrackingForBus(busId);

            if (tracking != null && tracking.getId() != null) {
                trackingIds.add(tracking.getId());
            }
        }

        /*
         * A transport user may report a child-specific incident without
         * declaring the whole bus as affected.
         *
         * In that case we still preserve the current tracking session of
         * their assigned bus as useful context, without turning the bus
         * itself into an affected target.
         */
        if (isTransportUser(user) && affectedBusIds.isEmpty()) {
            Bus assignedBus = transportService.getAssignedBusForUser(userId);

            if (assignedBus != null) {
                BusTracking tracking =
                        transportService.getActiveBusTrackingForBus(
                                assignedBus.getId()
                        );

                if (tracking != null && tracking.getId() != null) {
                    trackingIds.add(tracking.getId());
                }
            }
        }

        incident.setRelatedTrackingIds(trackingIds);

        IncidentJpaEntity saved =
                incidentRepository.save(
                        IncidentJpaEntity.fromDomain(incident)
                );

        Incident created = saved.toDomain();

        sendIncidentNotifications(created);

        return created;
    }

    @Override
    @Transactional(readOnly = true)
    public Incident getIncidentById(Long incidentId, Jwt jwt) {
        Long userId = getAuthenticatedUserId(jwt);
        User user = accountsService.getUserById(userId);

        IncidentJpaEntity entity = incidentRepository.findById(incidentId)
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Incident not found with ID: " + incidentId
                        )
                );

        /*
         * The full record can hold private details about a child, so only
         * admins and the drivers/conductors it concerns may read it. Parents
         * get their own redacted view from getParentIncidents().
         */
        boolean allowed = user != null
                && (user.getRole() == UserRole.ADMIN
                        || (isTransportUser(user)
                                && isIncidentVisibleToTransportUser(entity, userId)));

        if (!allowed) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "You do not have access to this incident");
        }

        return entity.toDomain();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Incident> getAllIncidents(Jwt jwt) {
        Long userId = getAuthenticatedUserId(jwt);
        User requester = accountsService.getUserById(userId);

        // The unfiltered list has no per-parent redaction — restrict it to
        // admins so a non-admin JWT can never see incidents outside the
        // scoped views (getMyIncidents / getParentIncidents).
        if (requester == null || requester.getRole() != UserRole.ADMIN) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Admin access required");
        }

        return incidentRepository.findAllByOrderByCreatedAtDesc()
                .stream()
                .map(IncidentJpaEntity::toDomain)
                .collect(Collectors.toList());
    }

    @Override
@Transactional(readOnly = true)
public List<Incident> getMyIncidents(Jwt jwt) {
    Long userId = getAuthenticatedUserId(jwt);
    User user = requireAllowedIncidentUser(userId);

    if (!isTransportUser(user)) {
        throw new IllegalArgumentException(
                "Only DRIVER or CONDUCTOR users can retrieve transport-user incidents"
        );
    }

    Bus assignedBus =
            transportService.getAssignedBusForUser(userId);

    Long assignedBusId =
            assignedBus != null ? assignedBus.getId() : null;

    Set<String> assignedChildIds =
            assignedBusId == null
                    ? new HashSet<>()
                    : studentsService.getChildrenForBus(assignedBusId)
                            .stream()
                            .map(Child::getId)
                            .filter(Objects::nonNull)
                            .collect(Collectors.toSet());

    return incidentRepository.findAllByOrderByCreatedAtDesc()
            .stream()
            .filter(entity ->
                    isIncidentRelatedToTransportUser(
                            entity,
                            userId,
                            assignedBusId,
                            assignedChildIds
                    )
            )
            .map(IncidentJpaEntity::toDomain)
            .collect(Collectors.toList());
}

@Override
@Transactional(readOnly = true)
public List<ParentIncidentResponse> getParentIncidents(Jwt jwt) {
    Long parentId = getAuthenticatedUserId(jwt);

    User parent = accountsService.getUserById(parentId);

    if (parent == null) {
        throw new IllegalArgumentException(
                "Authenticated user not found"
        );
    }

    if (parent.getRole() != UserRole.PARENT) {
        throw new IllegalArgumentException(
                "Only PARENT users can retrieve parent incidents"
        );
    }

    List<Child> parentChildren =
            studentsService.getChildrenForParent(parentId);

    Set<String> parentChildIds = parentChildren.stream()
            .map(Child::getId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());

    Set<Long> parentBusIds = parentChildren.stream()
            .map(Child::getBusId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());

    return incidentRepository.findAllByOrderByCreatedAtDesc()
            .stream()
            .map(entity -> toParentIncidentResponse(
                    entity,
                    parentChildIds,
                    parentBusIds
            ))
            .filter(Objects::nonNull)
            .collect(Collectors.toList());
}

    @Override
    @Transactional
    public Incident updateIncident(
            Long incidentId,
            Jwt jwt,
            UpdateIncidentRequest request
    ) {
        Long userId = getAuthenticatedUserId(jwt);
        User user = requireAllowedIncidentUser(userId);

        IncidentJpaEntity entity = incidentRepository.findById(incidentId)
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Incident not found with ID: " + incidentId
                        )
                );
                if (isTransportUser(user)) {
                        validateTransportUserCreatedIncident(
                                userId,
                                entity
                        );
                        }

        if (entity.getStatus() == IncidentStatus.RESOLVED) {
            throw new IllegalArgumentException(
                    "Resolved incidents cannot be updated"
            );
        }

        if (request == null) {
            throw new IllegalArgumentException(
                    "Incident update request is required"
            );
        }

        if (request.getDescription() != null) {
            if (request.getDescription().trim().isEmpty()) {
                throw new IllegalArgumentException(
                        "Incident description cannot be empty"
                );
            }

            entity.setDescription(
                    request.getDescription().trim()
            );
        }

        JourneyImpact previousImpact = entity.getJourneyImpact();

        if (request.getJourneyImpact() != null) {
            entity.setJourneyImpact(
                    request.getJourneyImpact()
            );
        }

        Set<Long> finalBusIds =
                new HashSet<>(entity.getAffectedBusIds());

        Set<String> finalChildIds =
                new HashSet<>(entity.getAffectedChildIds());

        if (request.getAffectedBusIds() != null) {
            finalBusIds =
                    copyLongSet(request.getAffectedBusIds());
        }

        if (request.getAffectedChildIds() != null) {
            finalChildIds =
                    copyStringSet(request.getAffectedChildIds());
        }

        /*
         * A child-only report (e.g. a sick student) is filed without the bus.
         * If the driver later says the journey is delayed or stopped, the bus
         * is now affected too, so its parents can be told, the same as when
         * such a report is created with that impact.
         */
        if (isTransportUser(user)
                && request.getAffectedBusIds() == null
                && finalBusIds.isEmpty()
                && entity.getJourneyImpact() != JourneyImpact.NONE) {
            Bus assignedBus = transportService.getAssignedBusForUser(userId);
            if (assignedBus != null && assignedBus.getId() != null) {
                finalBusIds.add(assignedBus.getId());
            }
        }

        validateAffectedReferences(
                finalBusIds,
                finalChildIds
        );

        if (isTransportUser(user)) {
            validateTransportUserTargets(
                    userId,
                    finalBusIds,
                    finalChildIds
            );
        }

        entity.setAffectedBusIds(finalBusIds);
        entity.setAffectedChildIds(finalChildIds);

        /*
         * relatedTrackingIds are intentionally NOT changed.
         *
         * They record the transport context that existed when the incident
         * was originally reported.
         */
        Incident updated = incidentRepository.save(entity).toDomain();

        if (previousImpact != updated.getJourneyImpact()) {
            sendImpactChangedNotifications(updated, previousImpact, userId);
        }

        return updated;
    }

    @Override
    @Transactional
    public Incident resolveIncident(
            Long incidentId,
            Jwt jwt
    ) {
        Long userId = getAuthenticatedUserId(jwt);
        User user = requireAllowedIncidentUser(userId);

        IncidentJpaEntity entity = incidentRepository.findById(incidentId)
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Incident not found with ID: " + incidentId
                        )
                );
                

        if (entity.getStatus() == IncidentStatus.RESOLVED) {
            throw new IllegalArgumentException(
                    "Incident is already resolved"
            );
        }

        /*
        * Transport users may only resolve incidents they created.
        *
        * Visibility of another related incident does not grant management rights.
        */
        if (isTransportUser(user)) {
        validateTransportUserCreatedIncident(
                userId,
                entity
        );
        }

        entity.setStatus(IncidentStatus.RESOLVED);
        entity.setResolvedBy(userId);
        entity.setResolvedAt(System.currentTimeMillis());

        Incident resolved = incidentRepository.save(entity).toDomain();
        sendResolvedNotifications(resolved, userId);

        return resolved;
    }

    @Override
@Transactional
public IncidentAttachment addAttachment(
        Long incidentId,
        Jwt jwt,
        MultipartFile file,
        IncidentAttachmentType type
) {
    Long userId = getAuthenticatedUserId(jwt);
    User user = requireAllowedIncidentUser(userId);

    IncidentJpaEntity incident = incidentRepository.findById(incidentId)
            .orElseThrow(() ->
                    new IllegalArgumentException(
                            "Incident not found with ID: " + incidentId
                    )
            );

    /*
     * Transport users may only attach evidence to incidents they created.
     * Admins may manage any incident.
     */
    if (isTransportUser(user)) {
        validateTransportUserCreatedIncident(
                userId,
                incident
        );
    }

    if (incident.getStatus() == IncidentStatus.RESOLVED) {
        throw new IllegalArgumentException(
                "Attachments cannot be added to a resolved incident"
        );
    }

    String storagePath =
            attachmentStorage.store(file, type);

    IncidentAttachment attachment =
            new IncidentAttachment(
                    null,
                    incidentId,
                    type,
                    storagePath,
                    System.currentTimeMillis()
            );

    try {
        IncidentAttachmentJpaEntity saved =
                attachmentRepository.save(
                        IncidentAttachmentJpaEntity.fromDomain(
                                attachment
                        )
                );

        return saved.toDomain();

    } catch (RuntimeException e) {
        /*
         * The file has already been written at this point.
         * If database persistence fails, remove it so we do not leave
         * orphaned files on disk.
         */
        try {
            attachmentStorage.delete(storagePath);
        } catch (RuntimeException cleanupException) {
            e.addSuppressed(cleanupException);
        }

        throw e;
    }
}

@Override
@Transactional(readOnly = true)
public List<IncidentAttachment> getAttachments(
        Long incidentId,
        Jwt jwt
) {
    IncidentJpaEntity incident = incidentRepository.findById(incidentId)
            .orElseThrow(() ->
                    new IllegalArgumentException(
                            "Incident not found with ID: " + incidentId
                    )
            );

    validateAttachmentAccess(jwt, incident);

    return attachmentRepository
            .findAllByIncidentIdOrderByCreatedAtAsc(incidentId)
            .stream()
            .map(IncidentAttachmentJpaEntity::toDomain)
            .collect(Collectors.toList());
}

@Override
@Transactional(readOnly = true)
public IncidentAttachment getAttachment(
        Long incidentId,
        Long attachmentId,
        Jwt jwt
) {
    IncidentJpaEntity incident = incidentRepository.findById(incidentId)
            .orElseThrow(() ->
                    new IllegalArgumentException(
                            "Incident not found with ID: " + incidentId
                    )
            );

    validateAttachmentAccess(jwt, incident);

    return attachmentRepository
            .findByIdAndIncidentId(
                    attachmentId,
                    incidentId
            )
            .map(IncidentAttachmentJpaEntity::toDomain)
            .orElseThrow(() ->
                    new IllegalArgumentException(
                            "Attachment not found for incident"
                    )
            );
}

    private ParentIncidentResponse toParentIncidentResponse(
        IncidentJpaEntity entity,
        Set<String> parentChildIds,
        Set<Long> parentBusIds
) {
    Incident incident = entity.toDomain();

    Set<String> incidentChildIds =
            incident.getAffectedChildIds() != null
                    ? incident.getAffectedChildIds()
                    : Set.of();

    Set<Long> incidentBusIds =
            incident.getAffectedBusIds() != null
                    ? incident.getAffectedBusIds()
                    : Set.of();

    // Which explicitly affected children belong to this parent?
    Set<String> directlyAffectedParentChildIds =
            incidentChildIds.stream()
                    .filter(parentChildIds::contains)
                    .collect(Collectors.toSet());

    boolean parentHasDirectlyAffectedChild =
            !directlyAffectedParentChildIds.isEmpty();

    boolean affectsParentBus =
            incidentBusIds.stream()
                    .anyMatch(parentBusIds::contains);

    /*
     * CASE 1:
     * One or more of this parent's children are explicitly affected.
     *
     * Parent receives the real description, but only their own affected
     * child IDs are exposed.
     */
    if (parentHasDirectlyAffectedChild) {
        return new ParentIncidentResponse(
                incident.getId(),
                incident.getType(),
                incident.getDescription(),
                incident.getStatus(),
                incident.getJourneyImpact(),
                incident.getCreatedAt(),
                incident.getResolvedAt(),
                directlyAffectedParentChildIds
        );
    }

    /*
     * CASE 2:
     * General bus-level incident.
     *
     * No children were individually targeted, so parents whose children
     * use the affected bus may see the actual incident description.
     */
    if (incidentChildIds.isEmpty() && affectsParentBus) {
        return new ParentIncidentResponse(
                incident.getId(),
                incident.getType(),
                incident.getDescription(),
                incident.getStatus(),
                incident.getJourneyImpact(),
                incident.getCreatedAt(),
                incident.getResolvedAt(),
                Set.of()
        );
    }

    /*
     * CASE 3:
     * Specific children are involved, but none belong to this parent.
     *
     * If the incident is disrupting this parent's child's bus journey,
     * the parent receives only a sanitized operational version.
     */
    if (!incidentChildIds.isEmpty()
            && affectsParentBus
            && incident.getJourneyImpact() != JourneyImpact.NONE) {

        return new ParentIncidentResponse(
                incident.getId(),
                incident.getType(),
                sanitizedOperationalDescription(incident),
                incident.getStatus(),
                incident.getJourneyImpact(),
                incident.getCreatedAt(),
                incident.getResolvedAt(),
                Set.of()
        );
    }

    /*
     * CASE 4:
     * The incident is not relevant to this parent.
     */
    return null;
}

private String sanitizedOperationalDescription(
        Incident incident
) {
    // Deliberately type-agnostic: this reaches parents whose child isn't
    // involved in the incident, only affected by its knock-on delay. Naming
    // the incident type here (e.g. "a medical incident" or "a student
    // behavior incident") would leak specifics about another family's child
    // to bystander parents who have no need to know them.
    return switch (incident.getJourneyImpact()) {
        case STOPPED ->
                "The bus journey has been stopped due to an active incident.";

        case DELAYED ->
                "The bus journey is delayed due to an active incident.";

        case NONE ->
                "An incident has been reported.";
    };
}

    private void validateCreateRequest(
            CreateIncidentRequest request
    ) {
        if (request == null) {
            throw new IllegalArgumentException(
                    "Incident request is required"
            );
        }

        if (request.getType() == null) {
            throw new IllegalArgumentException(
                    "Incident type is required"
            );
        }

        if (request.getDescription() == null
                || request.getDescription().trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "Incident description is required"
            );
        }

        if (request.getJourneyImpact() == null) {
            throw new IllegalArgumentException(
                    "Journey impact is required"
            );
        }
    }

    private void validateAffectedReferences(
            Set<Long> busIds,
            Set<String> childIds
    ) {
        validateBusReferences(busIds);
        validateChildReferences(childIds);
    }

    private void validateBusReferences(
            Set<Long> busIds
    ) {
        for (Long busId : busIds) {
            if (busId == null
                    || transportService.getBusById(busId) == null) {
                throw new IllegalArgumentException(
                        "Bus not found with ID: " + busId
                );
            }
        }
    }

    private void validateChildReferences(
            Set<String> childIds
    ) {
        for (String childId : childIds) {
            if (childId == null
                    || childId.isBlank()
                    || !studentsService.childExists(childId)) {
                throw new IllegalArgumentException(
                        "Child not found with ID: " + childId
                );
            }
        }
    }

    /**
     * Driver/conductor restrictions:
     *
     * - Any explicitly affected bus must be their assigned bus.
     * - Any explicitly affected child must belong to their assigned bus.
     * - They must actually have an assigned bus.
     *
     * We do NOT automatically mark their bus as affected. This allows
     * child-specific incidents to remain child-specific.
     */
    private void validateTransportUserTargets(
            Long userId,
            Set<Long> busIds,
            Set<String> childIds
    ) {
        Bus assignedBus =
                transportService.getAssignedBusForUser(userId);

        if (assignedBus == null) {
            throw new IllegalArgumentException(
                    "No bus is assigned to the authenticated transport user"
            );
        }

        Long assignedBusId = assignedBus.getId();

        for (Long busId : busIds) {
            if (!assignedBusId.equals(busId)) {
                throw new IllegalArgumentException(
                        "Transport users can only manage incidents for their assigned bus"
                );
            }
        }

        for (String childId : childIds) {
            Child child = studentsService.getChildById(childId);

            if (child == null
                    || child.getBusId() == null
                    || !assignedBusId.equals(child.getBusId())) {
                throw new IllegalArgumentException(
                        "Transport users can only manage incidents involving children assigned to their bus"
                );
            }
        }
    }

    private boolean isIncidentRelatedToTransportUser(
        IncidentJpaEntity incident,
        Long userId,
        Long assignedBusId,
        Set<String> assignedChildIds
) {
    if (Objects.equals(
            incident.getCreatedBy(),
            userId
    )) {
        return true;
    }

    if (assignedBusId != null
            && incident.getAffectedBusIds() != null
            && incident.getAffectedBusIds().contains(assignedBusId)) {
        return true;
    }

    if (incident.getAffectedChildIds() != null
            && !incident.getAffectedChildIds().isEmpty()
            && !assignedChildIds.isEmpty()) {

        return incident.getAffectedChildIds()
                .stream()
                .anyMatch(assignedChildIds::contains);
    }

    return false;
}



/**
 * Same relationship rules as getMyIncidents(): the user reported it, or it
 * concerns their assigned bus or one of that bus's children.
 */
private boolean isIncidentVisibleToTransportUser(
        IncidentJpaEntity incident,
        Long userId
) {
    Bus assignedBus = transportService.getAssignedBusForUser(userId);
    Long assignedBusId = assignedBus != null ? assignedBus.getId() : null;

    Set<String> assignedChildIds =
            assignedBusId == null
                    ? new HashSet<>()
                    : studentsService.getChildrenForBus(assignedBusId)
                            .stream()
                            .map(Child::getId)
                            .filter(Objects::nonNull)
                            .collect(Collectors.toSet());

    return isIncidentRelatedToTransportUser(
            incident,
            userId,
            assignedBusId,
            assignedChildIds
    );
}

private void validateTransportUserCreatedIncident(
        Long userId,
        IncidentJpaEntity incident
) {
    if (!Objects.equals(
            incident.getCreatedBy(),
            userId
    )) {
        throw new IllegalArgumentException(
                "Transport users can only modify or resolve incidents they created"
        );
    }
}

    private User requireAllowedIncidentUser(
            Long userId
    ) {
        User user = accountsService.getUserById(userId);

        if (user == null) {
            throw new IllegalArgumentException(
                    "Authenticated user not found"
            );
        }

        if (user.getRole() != UserRole.ADMIN
                && user.getRole() != UserRole.DRIVER
                && user.getRole() != UserRole.CONDUCTOR) {
            throw new IllegalArgumentException(
                    "Only ADMIN, DRIVER, or CONDUCTOR users can manage incidents"
            );
        }

        return user;
    }

    private boolean isTransportUser(User user) {
        return user.getRole() == UserRole.DRIVER
                || user.getRole() == UserRole.CONDUCTOR;
    }

    private Long getAuthenticatedUserId(
            Jwt jwt
    ) {
        if (jwt == null) {
            throw new IllegalArgumentException(
                    "Authentication is required"
            );
        }

        Object userIdClaim = jwt.getClaim("user_id");

        if (userIdClaim == null) {
            throw new IllegalArgumentException(
                    "Authenticated user ID is missing"
            );
        }

        try {
            return Long.valueOf(
                    userIdClaim.toString()
            );
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid authenticated user ID"
            );
        }
    }

    private void validateAttachmentAccess(
        Jwt jwt,
        IncidentJpaEntity entity
) {
    Long userId = getAuthenticatedUserId(jwt);

    User user = accountsService.getUserById(userId);

    if (user == null) {
        throw new IllegalArgumentException(
                "Authenticated user not found"
        );
    }

    /*
     * Admins have full incident visibility.
     */
    if (user.getRole() == UserRole.ADMIN) {
        return;
    }

    /*
     * Transport users may see evidence when the incident is related to
     * them under the same relationship rules used by getMyIncidents().
     */
    if (isTransportUser(user)) {
        if (isIncidentVisibleToTransportUser(entity, userId)) {
            return;
        }

        throw new IllegalArgumentException(
                "You do not have access to this incident attachment"
        );
    }

    /*
     * Parents receive attachments only when:
     *
     * 1. One of their own children is explicitly affected, or
     * 2. This is a general bus-level incident affecting their child's bus.
     *
     * A parent who only receives the sanitized operational incident does
     * NOT receive its evidence.
     */
    if (user.getRole() == UserRole.PARENT) {
        List<Child> parentChildren =
                studentsService.getChildrenForParent(userId);

        Set<String> parentChildIds =
                parentChildren.stream()
                        .map(Child::getId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());

        Set<Long> parentBusIds =
                parentChildren.stream()
                        .map(Child::getBusId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());

        Set<String> incidentChildIds =
                entity.getAffectedChildIds() != null
                        ? entity.getAffectedChildIds()
                        : Set.of();

        Set<Long> incidentBusIds =
                entity.getAffectedBusIds() != null
                        ? entity.getAffectedBusIds()
                        : Set.of();

        boolean directlyAffected =
                incidentChildIds.stream()
                        .anyMatch(parentChildIds::contains);

        boolean generalBusIncident =
                incidentChildIds.isEmpty()
                        && incidentBusIds.stream()
                                .anyMatch(parentBusIds::contains);

        if (directlyAffected || generalBusIncident) {
            return;
        }

        throw new IllegalArgumentException(
                "You do not have access to this incident attachment"
        );
    }

    throw new IllegalArgumentException(
            "You do not have access to this incident attachment"
    );
}

    /**
     * Notification targeting:
     *
     * - Admins always receive the notification.
     * - Parents of explicitly affected children receive it.
     * - Parents from affected buses are included when the incident is
     *   actually disrupting the journey.
     *
     * This prevents a child-only NONE-impact incident, such as two children
     * fighting while the bus continues normally, from being announced to
     * every parent on that bus.
     */
    private void sendIncidentNotifications(
            Incident incident
    ) {
        notifyOrFail("Incident was not reported", () -> {
            IncidentAudience audience = audienceFor(
                    incident,
                    incident.getJourneyImpact() != JourneyImpact.NONE
            );

            if (!audience.detailed().isEmpty()) {
                notificationsService.sendNotificationToUsers(
                        List.copyOf(audience.detailed()),
                        incident.getCreatedBy(),
                        notificationTypeFor(incident),
                        NotificationCategory.INCIDENT_REPORTED,
                        "Incident reported",
                        incident.getDescription(),
                        // "kind" distinguishes this (detailed, free-text description —
                        // not translatable, shown as-is) from the operational variant
                        // below. The description itself stays in whatever language the
                        // reporter wrote it in.
                        Map.of("kind", "DETAILED")
                );
            }

            /*
             * If specific children are involved but the incident also delays
             * or stops the bus, the remaining bus parents still need to know
             * about the transport disruption.
             *
             * They do NOT receive the child-specific description.
             */
            if (!audience.operational().isEmpty()) {
                notificationsService.sendNotificationToUsers(
                        List.copyOf(audience.operational()),
                        incident.getCreatedBy(),
                        notificationTypeFor(incident),
                        NotificationCategory.INCIDENT_REPORTED,
                        "Journey affected by incident",
                        sanitizedOperationalDescription(incident),
                        // "kind"=OPERATIONAL + the journey impact is enough for the
                        // client to fully regenerate this (fixed, non-free-text)
                        // message in the viewer's own language.
                        Map.of(
                                "kind", "OPERATIONAL",
                                "journeyImpact", incident.getJourneyImpact().name()
                        )
                );
            }
        });
    }

    /**
     * Everyone who was told about the incident hears that it is over:
     * detailed recipients see which incident, bus parents who only got the
     * operational notice get a matching neutral message. The reporter is
     * told too when someone else (an admin) resolved it.
     *
     * Bus parents are included if the journey was ever affected, not just
     * now: an incident set back to NONE before being resolved was still
     * announced to them.
     */
    private void sendResolvedNotifications(
            Incident incident,
            Long resolvedBy
    ) {
        notifyOrFail("Incident was not resolved", () -> {
            IncidentAudience audience = audienceFor(
                    incident,
                    incident.isJourneyWasAffected()
            );

            Set<Long> detailed = new HashSet<>(audience.detailed());
            if (incident.getCreatedBy() != null) {
                detailed.add(incident.getCreatedBy());
            }
            detailed.remove(resolvedBy);

            if (!detailed.isEmpty()) {
                notificationsService.sendNotificationToUsers(
                        List.copyOf(detailed),
                        resolvedBy,
                        NotificationType.INFO,
                        NotificationCategory.INCIDENT_REPORTED,
                        "Incident resolved",
                        incident.getDescription(),
                        Map.of("kind", "RESOLVED_DETAILED")
                );
            }

            Set<Long> operational = new HashSet<>(audience.operational());
            operational.removeAll(detailed);
            operational.remove(resolvedBy);

            if (!operational.isEmpty()) {
                notificationsService.sendNotificationToUsers(
                        List.copyOf(operational),
                        resolvedBy,
                        NotificationType.INFO,
                        NotificationCategory.INCIDENT_REPORTED,
                        "Incident resolved",
                        "The incident affecting the bus journey has been resolved.",
                        Map.of("kind", "RESOLVED_OPERATIONAL")
                );
            }
        });
    }

    /**
     * A change in journey impact (e.g. delayed -> stopped, or back to
     * normal) is sent as a fixed, type-agnostic message, so it is safe for
     * every recipient, including bus parents with no child involved. Those
     * parents are only included when the journey was or now is affected.
     */
    private void sendImpactChangedNotifications(
            Incident incident,
            JourneyImpact previousImpact,
            Long changedBy
    ) {
        notifyOrFail("Incident was not updated", () -> {
            // Bus parents with no child involved only hear about it when the
            // journey was, or now is, affected.
            IncidentAudience audience = audienceFor(
                    incident,
                    previousImpact != JourneyImpact.NONE
                            || incident.getJourneyImpact() != JourneyImpact.NONE
            );

            Set<Long> recipients = new HashSet<>(audience.detailed());
            recipients.addAll(audience.operational());
            if (incident.getCreatedBy() != null) {
                recipients.add(incident.getCreatedBy());
            }
            recipients.remove(changedBy);

            if (recipients.isEmpty()) {
                return;
            }

            String message = switch (incident.getJourneyImpact()) {
                case STOPPED ->
                        "Update: the bus journey has been stopped due to an active incident.";
                case DELAYED ->
                        "Update: the bus journey is delayed due to an active incident.";
                case NONE ->
                        "Update: the incident is no longer affecting the bus journey.";
            };

            notificationsService.sendNotificationToUsers(
                    List.copyOf(recipients),
                    changedBy,
                    notificationTypeFor(incident),
                    NotificationCategory.INCIDENT_REPORTED,
                    "Incident update",
                    message,
                    Map.of(
                            "kind", "IMPACT_CHANGED",
                            "journeyImpact", incident.getJourneyImpact().name()
                    )
            );
        });
    }

    /**
     * detailed: admins, parents of involved children, and, for a bus-only
     * incident, every parent on the affected buses.
     * operational: when specific children are involved, the other parents on
     * the affected buses, who may only learn that the journey is affected.
     * Left empty unless includeOperational, so the bus is not even looked up
     * for a child-only incident that nobody else needs to hear about.
     * The two sets never overlap.
     */
    private record IncidentAudience(Set<Long> detailed, Set<Long> operational) {
    }

    private IncidentAudience audienceFor(
            Incident incident,
            boolean includeOperational
    ) {
        Set<Long> adminIds = accountsService
                .getUsersByRole(UserRole.ADMIN)
                .stream()
                .map(User::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        Set<Long> detailed = new HashSet<>(adminIds);
        for (String childId : incident.getAffectedChildIds()) {
            Child child = studentsService.getChildById(childId);
            if (child != null && child.getParentId() != null) {
                detailed.add(child.getParentId());
            }
        }

        boolean childSpecific = !incident.getAffectedChildIds().isEmpty();
        if (childSpecific && !includeOperational) {
            return new IncidentAudience(detailed, Set.of());
        }

        Set<Long> busParents = new HashSet<>();
        for (Long busId : incident.getAffectedBusIds()) {
            for (Child child : studentsService.getChildrenForBus(busId)) {
                if (child.getParentId() != null) {
                    busParents.add(child.getParentId());
                }
            }
        }

        Set<Long> operational = new HashSet<>();
        if (!childSpecific) {
            detailed.addAll(busParents);
        } else {
            operational.addAll(busParents);
            operational.removeAll(detailed);
        }

        return new IncidentAudience(detailed, operational);
    }

    /**
     * Thrown as IllegalArgumentException (not IllegalStateException) so it
     * maps to HTTP 400 in IncidentExceptionHandler — the admin frontend's
     * error interceptor only surfaces the real server-provided message for
     * 400s; 500s are shown generically. The surrounding transaction rolls
     * back, so the change and its notifications succeed or fail together.
     */
    private void notifyOrFail(String failurePrefix, Runnable send) {
        try {
            send.run();
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    failurePrefix + ": failed to notify recipients ("
                            + e.getMessage() + ")",
                    e
            );
        }
    }

    private NotificationType notificationTypeFor(
            Incident incident
    ) {
        return switch (incident.getJourneyImpact()) {
            case NONE ->
                    NotificationType.INFO;

            case DELAYED ->
                    NotificationType.WARNING;

            case STOPPED ->
                    NotificationType.URGENT;
        };
    }

    private Set<Long> copyLongSet(
            Set<Long> values
    ) {
        return values == null
                ? new HashSet<>()
                : new HashSet<>(values);
    }

    private Set<String> copyStringSet(
            Set<String> values
    ) {
        return values == null
                ? new HashSet<>()
                : new HashSet<>(values);
    }
}