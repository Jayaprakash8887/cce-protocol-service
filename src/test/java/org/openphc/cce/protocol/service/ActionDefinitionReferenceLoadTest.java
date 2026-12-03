package org.openphc.cce.protocol.service;

import ca.uhn.fhir.context.FhirContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openphc.cce.common.entity.ActionDefinition;
import org.openphc.cce.common.entity.ProtocolDefinition;
import org.openphc.cce.common.enums.ActionDefinitionStatus;
import org.openphc.cce.common.enums.ProtocolDefinitionStatus;
import org.openphc.cce.common.fhir.PlanDefinitionParser;
import org.openphc.cce.common.repository.ActionDefinitionRepository;
import org.openphc.cce.protocol.domain.repository.ProtocolDefinitionRepository;
import org.openphc.cce.protocol.domain.repository.TriggerIndexRepository;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * Loading a protocol whose fire-event actions point, through {@code definitionCanonical}, at action
 * definitions: through the real parser and the real canonical lookup, with only the repositories mocked.
 *
 * <p>The fixture's three fire-event actions all point at
 * {@code http://openphc.org/ActivityDefinition/anc-urgent-escalation|1.0.0}.
 */
@ExtendWith(MockitoExtension.class)
class ActionDefinitionReferenceLoadTest {

    private static final String AD_URL = "http://openphc.org/ActivityDefinition/anc-urgent-escalation";

    @Mock
    private ProtocolDefinitionRepository protocolDefinitionRepository;

    @Mock
    private TriggerIndexRepository triggerIndexRepository;

    @Mock
    private ActionDefinitionRepository actionDefinitionRepository;

    private ProtocolDefinitionService service;
    private String protocolJson;

    @BeforeEach
    void setUp() throws IOException {
        service = new ProtocolDefinitionService(
                protocolDefinitionRepository,
                triggerIndexRepository,
                new PlanDefinitionParser(FhirContext.forR4()),
                new ActionDefinitionService(actionDefinitionRepository),
                JsonMapper.builder().build());

        try (InputStream is = getClass().getResourceAsStream("/fhir/plan-definition-anc-visit-1-referral-only.json")) {
            assertNotNull(is, "Test fixture not found");
            protocolJson = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void loadProtocol_everyActionDefinitionLoaded_isLoaded() {
        when(actionDefinitionRepository.findByCanonicalUrlAndVersion(AD_URL, "1.0.0"))
                .thenReturn(Optional.of(actionDefinition(ActionDefinitionStatus.ACTIVE)));
        stubSave();

        ProtocolDefinition saved = service.loadProtocol(protocolJson);

        assertEquals(ProtocolDefinitionStatus.ACTIVE, saved.getStatus());
        verify(triggerIndexRepository).saveAll(anyList());
    }

    @Test
    void loadProtocol_actionDefinitionNotLoaded_isRefusedNamingIt() {
        // The action would never fire: the runtime finds no definition and skips it with a log line.
        when(actionDefinitionRepository.findByCanonicalUrlAndVersion(AD_URL, "1.0.0"))
                .thenReturn(Optional.empty());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.loadProtocol(protocolJson));

        assertTrue(ex.getMessage().contains("does not exist"), ex.getMessage());
        assertTrue(ex.getMessage().contains(AD_URL + "|1.0.0"), ex.getMessage());
        assertTrue(ex.getMessage().contains("action '"), ex.getMessage());
        verify(protocolDefinitionRepository, never()).save(any());
        verify(triggerIndexRepository, never()).saveAll(anyList());
    }

    @Test
    void loadProtocol_otherVersionOfTheActionDefinitionLoaded_isRefused() {
        // The runtime resolves by exact url|version, so a different loaded version does not help.
        String json = protocolJson.replace(AD_URL + "|1.0.0", AD_URL + "|2.0.0");
        // Version 1.0.0 of the same url is loaded, so a check that matched by url alone would accept.
        lenient().when(actionDefinitionRepository.findByCanonicalUrlAndVersion(AD_URL, "1.0.0"))
                .thenReturn(Optional.of(actionDefinition(ActionDefinitionStatus.ACTIVE)));
        lenient().when(actionDefinitionRepository.findByCanonicalUrl(AD_URL))
                .thenReturn(List.of(actionDefinition(ActionDefinitionStatus.ACTIVE)));
        when(actionDefinitionRepository.findByCanonicalUrlAndVersion(AD_URL, "2.0.0"))
                .thenReturn(Optional.empty());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.loadProtocol(json));

        assertTrue(ex.getMessage().contains(AD_URL + "|2.0.0"), ex.getMessage());
        verify(protocolDefinitionRepository, never()).save(any());
    }

    @Test
    void loadProtocol_canonicalWithoutAVersion_isRefused() {
        // The runtime only resolves 'url|version'; a bare url can never resolve.
        String json = protocolJson.replace(AD_URL + "|1.0.0", AD_URL);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.loadProtocol(json));

        assertTrue(ex.getMessage().contains(AD_URL), ex.getMessage());
        assertTrue(ex.getMessage().contains("'url|version'"), ex.getMessage());
        verify(protocolDefinitionRepository, never()).save(any());
        verifyNoInteractions(actionDefinitionRepository);
    }

    @Test
    void loadProtocol_retiredActionDefinition_isStillLoaded() {
        // A retired definition still resolves at run time, so the action would still fire.
        when(actionDefinitionRepository.findByCanonicalUrlAndVersion(AD_URL, "1.0.0"))
                .thenReturn(Optional.of(actionDefinition(ActionDefinitionStatus.RETIRED)));
        stubSave();

        assertDoesNotThrow(() -> service.loadProtocol(protocolJson));
        verify(protocolDefinitionRepository).save(any());
    }

    @Test
    void loadProtocol_intelligenceActionMissingItsSeverity_isRefusedForThatFirst() {
        // The authoring error is reported before the reference is looked up.
        String json = protocolJson.replaceFirst(
                "\"url\":\\s*\"http://openphc.org/fhir/StructureDefinition/intelligence-severity\"",
                "\"url\": \"http://openphc.org/fhir/StructureDefinition/not-severity\"");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.loadProtocol(json));

        assertTrue(ex.getMessage().contains("intelligence-severity"), ex.getMessage());
        verifyNoInteractions(actionDefinitionRepository);
    }

    private void stubSave() {
        when(protocolDefinitionRepository.findByUrlAndVersion(any(), any())).thenReturn(Optional.empty());
        when(protocolDefinitionRepository.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private static ActionDefinition actionDefinition(ActionDefinitionStatus status) {
        return ActionDefinition.builder()
                .canonicalUrl(AD_URL)
                .version("1.0.0")
                .status(status)
                .build();
    }
}
