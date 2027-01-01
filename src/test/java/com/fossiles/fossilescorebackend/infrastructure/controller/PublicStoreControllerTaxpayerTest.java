package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.response.TaxpayerLookupResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.FelReceptorLookupService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Consulta de NIT desde la tienda: da el nombre, y nunca le cuenta a la página por qué falló. */
class PublicStoreControllerTaxpayerTest {

    private final FelReceptorLookupService lookup = mock(FelReceptorLookupService.class);
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new PublicStoreController(null, null, null, lookup, null, null, null, null, null)).build();

    @Test
    void devuelveElNombre() throws Exception {
        when(lookup.lookup("1234567K")).thenReturn(TaxpayerLookupResponse.builder().customerName("EMPRESA DE PRUEBA").build());
        mvc.perform(post("/api/public/store/taxpayer").contentType(MediaType.APPLICATION_JSON).content("{\"nit\":\"1234567K\"}"))
                .andExpect(status().isOk()).andExpect(content().json("{\"name\":\"EMPRESA DE PRUEBA\"}"));
    }

    @Test
    void siFallaNoExponeElMotivo() throws Exception {
        when(lookup.lookup("19")).thenThrow(new BusinessException("Faltan credenciales FEL"));
        mvc.perform(post("/api/public/store/taxpayer").contentType(MediaType.APPLICATION_JSON).content("{\"nit\":\"19\"}"))
                .andExpect(status().isOk()).andExpect(content().json("{\"name\":null}", true));
    }

    @Test
    void rechazaLoQueNoEsNit() throws Exception {
        mvc.perform(post("/api/public/store/taxpayer").contentType(MediaType.APPLICATION_JSON).content("{\"nit\":\"abc;1\"}"))
                .andExpect(status().isBadRequest());
    }
}
