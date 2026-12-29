package com.login.LoginBus.incidents.infra;

import com.login.LoginBus.incidents.domain.IncidentStatus;
import com.login.LoginBus.incidents.domain.IncidentType;
import com.login.LoginBus.incidents.domain.JourneyImpact;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * journey_was_affected across real saves and reloads (H2), including rows
 * stored before the column existed, where it is NULL.
 */
@SpringBootTest
@ActiveProfiles("test")
class IncidentJourneyHistoryPersistenceTest {

    @Autowired
    private IncidentRepository incidents;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @Test
    void olderDelayedIncidentKeepsItsHistoryWhenSetBackToNone() {
        Long id = incidents.save(incident(JourneyImpact.DELAYED)).getId();
        // As stored before the column was added.
        jdbc.update("UPDATE incidents SET journey_was_affected = NULL WHERE id = ?", id);

        IncidentJpaEntity loaded = incidents.findById(id).orElseThrow();
        loaded.setJourneyImpact(JourneyImpact.NONE);
        incidents.save(loaded);

        IncidentJpaEntity reloaded = incidents.findById(id).orElseThrow();
        assertEquals(JourneyImpact.NONE, reloaded.getJourneyImpact());
        assertTrue(reloaded.isJourneyWasAffected());
        // toDomain reads lazy collections, so it runs in a transaction, as in the service.
        Boolean domainFlag = transaction.execute(status ->
                incidents.findById(id).orElseThrow().toDomain().isJourneyWasAffected());
        assertEquals(Boolean.TRUE, domainFlag);
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT journey_was_affected FROM incidents WHERE id = ?", Boolean.class, id));
    }

    @Test
    void newIncidentDelayedThenNoneKeepsItsHistory() {
        Long id = incidents.save(incident(JourneyImpact.DELAYED)).getId();

        IncidentJpaEntity loaded = incidents.findById(id).orElseThrow();
        loaded.setJourneyImpact(JourneyImpact.NONE);
        incidents.save(loaded);

        assertTrue(incidents.findById(id).orElseThrow().isJourneyWasAffected());
    }

    @Test
    void incidentThatNeverAffectedTheJourneyStaysUnflagged() {
        Long id = incidents.save(incident(JourneyImpact.NONE)).getId();
        jdbc.update("UPDATE incidents SET journey_was_affected = NULL WHERE id = ?", id);

        IncidentJpaEntity loaded = incidents.findById(id).orElseThrow();
        loaded.setJourneyImpact(JourneyImpact.NONE);
        incidents.save(loaded);

        assertFalse(incidents.findById(id).orElseThrow().isJourneyWasAffected());
    }

    private IncidentJpaEntity incident(JourneyImpact impact) {
        IncidentJpaEntity entity = new IncidentJpaEntity();
        entity.setType(IncidentType.MEDICAL);
        entity.setDescription("Child has a fever");
        entity.setStatus(IncidentStatus.ACTIVE);
        entity.setJourneyImpact(impact);
        entity.setCreatedBy(2L);
        entity.setAffectedBusIds(Set.of());
        entity.setAffectedChildIds(Set.of());
        entity.setRelatedTrackingIds(Set.of());
        return entity;
    }
}
