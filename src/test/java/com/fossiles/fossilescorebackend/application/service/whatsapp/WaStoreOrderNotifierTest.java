package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WaStoreOrderNotifierTest {

    private WaStore store;
    private WaSettingsService settings;
    private WaStoreOrderNotifier notifier;

    @BeforeEach
    void setUp() {
        store = mock(WaStore.class);
        settings = mock(WaSettingsService.class);
        when(settings.tablesReady()).thenReturn(true);
        when(settings.get(WaSettingsService.STORE_ORDER_TEMPLATE)).thenReturn("pedido_recibido");
        when(settings.get(WaSettingsService.STORE_TEMPLATE_LANG)).thenReturn("es");
        when(store.upsertContact(anyString(), any(), any(), any(), any())).thenReturn(7L);
        notifier = new WaStoreOrderNotifier(mock(JdbcTemplate.class), store, settings, new ObjectMapper());
    }

    private static OrderRequest order() {
        OrderRequest r = new OrderRequest();
        r.setStoreOrderId("W261221-C8102C99");
        r.setCustomerName("maría josé pérez");
        r.setPhone("5555-0100");
        r.setPaymentMethod("CONTRA_ENTREGA");
        return r;
    }

    @Test
    void apagadoNoMandaNada() {
        notifier.orderReceived(order());
        verify(store, never()).enqueue(any());
    }

    @Test
    void encendidoPoneEnColaLaPlantillaConSusDatos() {
        when(settings.getBool(WaSettingsService.STORE_NOTIFY_ORDER)).thenReturn(true);
        notifier.orderReceived(order());
        ArgumentCaptor<WaStore.Draft> draft = ArgumentCaptor.forClass(WaStore.Draft.class);
        verify(store).enqueue(draft.capture());
        assertThat(draft.getValue().phone()).isEqualTo("50255550100");
        assertThat(draft.getValue().templateName()).isEqualTo("pedido_recibido");
        assertThat(draft.getValue().templateParams()).isEqualTo("[\"María\",\"W261221-C8102C99\",\"pago contra entrega\"]");
    }
}
