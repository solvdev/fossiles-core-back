package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WaStoreTemplateServiceTest {

    @Test
    void elTextoDebeLlevarSusVariablesYNoEmpezarConUna() {
        assertThat(WaStoreTemplateService.problem(WaStoreTemplateService.DEFAULT_ORDER_TEXT, 3)).isNull();
        assertThat(WaStoreTemplateService.problem(WaStoreTemplateService.DEFAULT_GUIDE_TEXT, 4)).isNull();
        assertThat(WaStoreTemplateService.problem("¡Hola {{1}}! 🎉 Pedido {{2}} ({{3}}). Gracias 🙌", 3)).isNull();
        assertThat(WaStoreTemplateService.problem("Hola {{1}}, pedido {{2}}.", 3)).contains("{{3}}");
        assertThat(WaStoreTemplateService.problem("Hola {{1}} {{2}} {{3}} {{4}}.", 3)).contains("sobra");
        assertThat(WaStoreTemplateService.problem("{{1}}, tu pedido {{2}} ({{3}}).", 3)).contains("empiece");
        assertThat(WaStoreTemplateService.render("Hola {{1}}, pedido {{2}} 🎉", java.util.List.of("María", "W1"))).isEqualTo("Hola María, pedido W1 🎉");
    }

    @Test
    @SuppressWarnings("unchecked")
    void creaLaPlantillaDeUtilidadYDevuelveElEstado() throws Exception {
        WhatsAppCloudClient client = mock(WhatsAppCloudClient.class);
        WaSettingsService settings = mock(WaSettingsService.class);
        when(settings.get(anyString())).thenReturn("");
        when(settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID)).thenReturn("123");
        when(settings.get(WaSettingsService.STORE_ORDER_TEMPLATE)).thenReturn("pedido_recibido");
        when(settings.get(WaSettingsService.STORE_GUIDE_TEMPLATE)).thenReturn("pedido_en_camino");
        ObjectMapper om = new ObjectMapper();
        when(client.graphPost(eq("123/message_templates"), org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(new WhatsAppCloudClient.GraphResult(om.readTree("{\"id\":\"1\"}"), null));
        // Meta busca por «contiene»: devuelve también otra parecida, que no debe contar.
        when(client.graphGet(org.mockito.ArgumentMatchers.startsWith("123/message_templates?name=pedido_recibido")))
                .thenReturn(new WhatsAppCloudClient.GraphResult(om.readTree(
                        "{\"data\":[{\"name\":\"pedido_recibido_v2\",\"status\":\"REJECTED\"}]}"), null),
                        new WhatsAppCloudClient.GraphResult(om.readTree(
                        "{\"data\":[{\"id\":\"9\",\"name\":\"pedido_recibido\",\"status\":\"PENDING\"}]}"), null));
        when(client.graphGet(org.mockito.ArgumentMatchers.startsWith("123/message_templates?name=pedido_en_camino")))
                .thenReturn(new WhatsAppCloudClient.GraphResult(om.readTree("{\"data\":[]}"), null));

        List<Map<String, Object>> rows = new WaStoreTemplateService(client, settings).submit("ORDER");

        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(client).graphPost(eq("123/message_templates"), body.capture());
        assertThat(body.getValue()).containsEntry("name", "pedido_recibido").containsEntry("category", "UTILITY")
                .containsEntry("language", "es");
        assertThat(rows.get(0)).containsEntry("status", "PENDING");
        assertThat(rows.get(1)).containsEntry("status", "NO_EXISTE");
    }
}
