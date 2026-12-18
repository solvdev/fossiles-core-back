package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.response.KardexValuedResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostingAccessGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KardexValuationServiceTest {

    private NamedParameterJdbcTemplate jdbc;
    private ProductCostingAccessGuard guard;
    private KardexValuationService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        guard = mock(ProductCostingAccessGuard.class);
        service = new KardexValuationService(jdbc, guard, new ObjectMapper());
        when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Boolean.class))).thenReturn(true);
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class))).thenReturn(List.of());
        Map<String, Object> agg = new HashMap<>();
        agg.put("cnt", 250L);
        agg.put("tin", new BigDecimal("10"));
        agg.put("tout", new BigDecimal("4"));
        agg.put("vin", new BigDecimal("100.555"));
        agg.put("vout", new BigDecimal("40"));
        agg.put("series", 2L);
        agg.put("breaks", 1L);
        agg.put("types", "[{\"type\":\"SHIPMENT\",\"direction\":\"OUT\",\"count\":7},"
                + "{\"type\":\"PRODUCTION_ENTRY\",\"direction\":\"IN\",\"count\":5}]");
        when(jdbc.queryForMap(anyString(), any(SqlParameterSource.class))).thenReturn(agg);
    }

    private static KardexValuationService.Filter filter(Long item, Long location, KardexValuationService.Scope scope) {
        return new KardexValuationService.Filter(item, location, null, "out", LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 1, 31), "  Café ", null, scope, false, 1, 100, false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void productWithCostsUsesVersionInForceAndArchive() throws BusinessException {
        KardexValuedResponse.Page page = service.products(filter(5L, 38L, KardexValuationService.Scope.ALL));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> params = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbc).query(sql.capture(), params.capture(), any(RowMapper.class));
        String q = sql.getValue();
        assertThat(q).contains("product_cost_version", "product_inventory_kardex_historico", "CORTE_INVENTARIO",
                "LIMIT :limit OFFSET :offset", "movement_date DESC");
        assertThat(params.getValue().getValue("offset")).isEqualTo(100L);
        assertThat(params.getValue().getValue("direction")).isEqualTo("OUT");
        assertThat(params.getValue().getValue("q")).isEqualTo("%cafe%");

        assertThat(page.isCostsVisible()).isTrue();
        assertThat(page.getTotalElements()).isEqualTo(250);
        assertThat(page.getTotalPages()).isEqualTo(3);
        assertThat(page.getSummary().getValueIn()).isEqualByComparingTo("100.56");
        assertThat(page.getDirectionCounts()).containsEntry("OUT", 7L).containsEntry("IN", 5L).containsEntry("ADJUST", 0L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void productWithoutPermissionHidesCosts() throws BusinessException {
        doThrow(new BusinessException("sin permiso")).when(guard).assertCanViewCostOfSales();
        KardexValuedResponse.Page page = service.products(filter(5L, null, KardexValuationService.Scope.ACTIVE));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(SqlParameterSource.class), any(RowMapper.class));
        assertThat(sql.getValue()).doesNotContain("product_cost", "product_inventory_kardex_historico");
        assertThat(page.isCostsVisible()).isFalse();
        assertThat(page.getSummary().getValueIn()).isNull();
        assertThat(page.getSummary().getClosingValue()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void materialsUseMaterialCost() throws BusinessException {
        service.materials(filter(9L, null, null));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(SqlParameterSource.class), any(RowMapper.class));
        assertThat(sql.getValue()).contains("material_inventory_kardex", "NULLIF(m.unit_cost, 0)", "NULLIF(m.cost, 0)");
    }

    @Test
    @SuppressWarnings("unchecked")
    void breaksOnlyFiltersActiveRowsThatDoNotAddUp() throws BusinessException {
        service.materials(new KardexValuationService.Filter(9L, null, null, null, null, null, null, null, null, false,
                0, 100, true));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(SqlParameterSource.class), any(RowMapper.class));
        assertThat(sql.getValue()).contains("WHERE TRUE AND (w.archive_reference IS NULL");
    }

    @Test
    void rejectsBadInput() {
        assertThatThrownBy(() -> service.materials(new KardexValuationService.Filter(1L, null, null, "SIDEWAYS", null,
                null, null, null, null, false, 0, 100, false))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.materials(new KardexValuationService.Filter(1L, null, null, null,
                LocalDate.of(2026, 2, 1), LocalDate.of(2026, 1, 1), null, null, null, false, 0, 100, false)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.materials(new KardexValuationService.Filter(1L, null, null, null, null, null,
                null, null, null, false, 0, KardexValuationService.MAX_EXPORT_SIZE + 1, false)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void searchIsAccentInsensitive() {
        assertThat(KardexValuationService.normalizeSearch(" Niño CAFÉ 50% ")).isEqualTo("nino cafe 50");
        assertThat(KardexValuationService.normalizeSearch(null)).isEmpty();
    }
}
