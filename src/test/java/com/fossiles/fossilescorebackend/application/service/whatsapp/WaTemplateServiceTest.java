package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WaTemplateServiceTest {

    private final ObjectMapper om = new ObjectMapper();
    private final Map<String, String> saved = new HashMap<>();
    private WhatsAppCloudClient client;
    private WaTemplateService service;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(WhatsAppCloudClient.class);
        WaSettingsService settings = mock(WaSettingsService.class);
        when(settings.get(anyString())).thenAnswer(i -> saved.getOrDefault(i.getArgument(0), ""));
        doAnswer(i -> saved.put(i.getArgument(0), i.getArgument(1))).when(settings).setInternal(anyString(), anyString());
        saved.put(WaSettingsService.BUSINESS_ACCOUNT_ID, "123");
        when(client.graphGet(startsWith("123/message_templates?")))
                .thenReturn(new WhatsAppCloudClient.GraphResult(om.readTree("{\"data\":[]}"), null));
        when(client.graphPost(anyString(), anyMap()))
                .thenReturn(new WhatsAppCloudClient.GraphResult(om.readTree("{\"id\":\"1\"}"), null));
        service = new WaTemplateService(client, settings, om);
    }

    @Test
    @SuppressWarnings("unchecked")
    void elBorradorNoVaAMetaHastaEnviarlo() throws Exception {
        Map<String, Object> out = service.saveDraft(Map.of("name", "Pedido Confirmado", "category", "UTILITY", "language", "es",
                "text", "¡Hola {{1}}! ✅ Confirmamos tu pedido {{2}}. Gracias 🙌", "examples", List.of("María", "W1")));
        verify(client, never()).graphPost(anyString(), anyMap());
        List<Map<String, Object>> drafts = (List<Map<String, Object>>) out.get("drafts");
        assertThat(drafts).hasSize(1);
        assertThat(drafts.get(0)).containsEntry("name", "pedido_confirmado");

        Map<String, Object> after = service.submit((String) out.get("savedId"));

        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(client).graphPost(eq("123/message_templates"), body.capture());
        assertThat(body.getValue()).containsEntry("name", "pedido_confirmado").containsEntry("category", "UTILITY");
        assertThat((List<?>) after.get("drafts")).isEmpty();
    }

    @Test
    void noSeEnviaSinEjemplosNiConVariablesSalteadas() throws Exception {
        Map<String, Object> out = service.saveDraft(Map.of("name", "aviso", "text", "Hola {{1}}, tu código es {{3}} hoy."));
        assertThatThrownBy(() -> service.submit((String) out.get("savedId")))
                .isInstanceOf(BusinessException.class).hasMessageContaining("{{2}}");
        assertThat(WaTemplateService.problem("aviso", "Hola {{1}}, gracias.", "", List.of())).contains("ejemplo");
        assertThat(WaTemplateService.problem("aviso", "Hola, gracias por tu compra 🤎", "", List.of())).isNull();
        verify(client, never()).graphPost(anyString(), anyMap());
    }
}
