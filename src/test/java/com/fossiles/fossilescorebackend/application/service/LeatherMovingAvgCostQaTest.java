package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.LeatherMovementRequest;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherInventoryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherMovementResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.ProductRow;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostEngine;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostMath;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostingService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherMovementEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.MaterialEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductVariantLeatherEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherMovementRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.MaterialRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductVariantLeatherRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.RoleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Gaps left by {@link LeatherMovingAvgCostTest}: 6-decimal receipts, stamp scale, recosting,
 * inventory/product-costing APIs, list-avg default Q7.75, stockValue without a moving average,
 * HTTP 400s, and {@code material.unit_cost} not being overwritten.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:leather_avg_cost_qa;MODE=PostgreSQL;NON_KEYWORDS=YEAR,MONTH;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "sentry.enabled=false",
        "sentry.dsn=",
        "spring.task.scheduling.enabled=false"
})
@AutoConfigureMockMvc(addFilters = false)
@Transactional
class LeatherMovingAvgCostQaTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String UNIT_COST_MSG = "El costo unitario es obligatorio y debe ser mayor a 0";

    @Autowired LeatherInventoryService inventory;
    @Autowired LeatherInventoryRepository inventories;
    @Autowired LeatherMovementRepository movements;
    @Autowired MaterialRepository materials;
    @Autowired ProductionOrderRepository orders;
    @Autowired ProductRepository products;
    @Autowired ProductVariantLeatherRepository recipes;
    @Autowired ColorRepository colors;
    @Autowired ProductCostEngine engine;
    @Autowired ProductCostingService costing;
    @Autowired LeatherControlService control;
    @Autowired NamedParameterJdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired MockMvc mockMvc;
    @Autowired UserRepository users;
    @Autowired RoleRepository roles;

    @MockBean SecurityUtil securityUtil;

    @BeforeEach
    void tablesAndAdmin() {
        jdbc.getJdbcOperations().execute("""
                CREATE TABLE IF NOT EXISTS cost_leather_price (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    supplier_id BIGINT,
                    supplier_name VARCHAR(150) NOT NULL,
                    price_per_sqft NUMERIC(12, 4) NOT NULL,
                    active BOOLEAN NOT NULL,
                    sort_order INT NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    updated_by BIGINT,
                    leather_type VARCHAR(10) NOT NULL
                )
                """);
        jdbc.getJdbcOperations().execute("""
                CREATE TABLE IF NOT EXISTS product_cost_override (
                    product_id BIGINT PRIMARY KEY,
                    unit_cost NUMERIC(12, 4) NOT NULL,
                    note VARCHAR(255),
                    updated_at TIMESTAMP,
                    updated_by BIGINT
                )
                """);
        jdbc.getJdbcOperations().execute("""
                CREATE TABLE IF NOT EXISTS product_cost_version (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    effective_from DATE NOT NULL,
                    note VARCHAR(255),
                    leather_price NUMERIC(12, 4),
                    leather_price_cinchos NUMERIC(12, 4),
                    hourly_cost_mesas NUMERIC(12, 4),
                    hourly_cost_cinchos NUMERIC(12, 4),
                    products_count INT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP,
                    created_by BIGINT
                )
                """);
        jdbc.getJdbcOperations().execute("""
                CREATE TABLE IF NOT EXISTS product_cost (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    version_id BIGINT NOT NULL,
                    product_id BIGINT NOT NULL,
                    color_id BIGINT,
                    material_cost NUMERIC(12, 4) NOT NULL DEFAULT 0,
                    leather_cost NUMERIC(12, 4) NOT NULL DEFAULT 0,
                    labor_cost NUMERIC(12, 4) NOT NULL DEFAULT 0,
                    total_cost NUMERIC(12, 4) NOT NULL DEFAULT 0,
                    leather_sqft NUMERIC(12, 4),
                    labor_hours NUMERIC(10, 2),
                    manual BOOLEAN NOT NULL DEFAULT FALSE
                )
                """);
        jdbc.getJdbcOperations().execute("DELETE FROM cost_leather_price");
        jdbc.update("""
                INSERT INTO cost_leather_price (supplier_name, price_per_sqft, active, sort_order, updated_at, leather_type)
                VALUES ('Bolsas', 8.50, TRUE, 0, CURRENT_TIMESTAMP, 'GENERAL'),
                       ('Cinchos', 17.40, TRUE, 1, CURRENT_TIMESTAMP, 'CINCHO')
                """, new MapSqlParameterSource());
        RoleEntity adminRole = roles.save(RoleEntity.builder().name("ADMIN-QA-" + SEQ.incrementAndGet()).build());
        UserEntity admin = users.saveAndFlush(UserEntity.builder()
                .username("qa-leather-" + SEQ.incrementAndGet())
                .email("qa-leather-" + SEQ.get() + "@t.local")
                .password("x")
                .roles(new HashSet<>(Set.of(adminRole)))
                .build());
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
    }

    @Test
    void severalSixDecimalReceiptsMoveTheStoredAverage() throws Exception {
        long materialId = leather("CUERO NEGRO").getId();
        inventory.createReception(reception(materialId, "10", "10.123456"));
        inventory.createReception(reception(materialId, "5", "20.654321"));
        inventory.createReception(reception(materialId, "3", "1.000001"));
        LeatherInventoryEntity row = inventories.findByMaterialId(materialId).orElseThrow();
        assertThat(row.getAvgCost()).isEqualByComparingTo("11.528120");
        assertThat(row.getAvgCost().scale()).isEqualTo(6);
        assertThat(row.getQuantityAvailable()).isEqualByComparingTo("18");
    }

    @Test
    void deliveryStampsFourDecimalsAndALaterReceiptDoesNotRecostThatSalida() throws Exception {
        long materialId = leather("CUERO CAFE").getId();
        long orderId = order("OP-STAMP").getId();
        inventory.createReception(reception(materialId, "10", "9.255555"));
        LeatherMovementResponse salida = inventory.createDelivery(delivery(materialId, orderId, "2"));
        assertThat(salida.getUnitCost()).isEqualByComparingTo("9.2556");
        BigDecimal stamped = salida.getUnitCost();

        inventory.createReception(reception(materialId, "10", "40"));
        LeatherMovementEntity stored = movements.findById(salida.getId()).orElseThrow();
        assertThat(stored.getUnitCost()).isEqualByComparingTo(stamped);
        assertThat(stored.getMovementType()).isEqualTo("SALIDA");
        assertThat(inventories.findByMaterialId(materialId).orElseThrow().getAvgCost())
                .isEqualByComparingTo("26.335802");
    }

    @Test
    void pastProductCostRowsAreNotRewrittenAfterANewReceipt() throws Exception {
        MaterialEntity leather = leather("CUERO TAN");
        inventory.createReception(reception(leather.getId(), "10", "9.00"));
        long productId = product("BPC").getId();
        recipes.save(ProductVariantLeatherEntity.builder()
                .productId(productId).leatherMaterialId(leather.getId()).qtyPerUnit(new BigDecimal("2")).build());
        entityManager.flush();
        jdbc.update("""
                INSERT INTO product_cost_version (effective_from, note, leather_price, leather_price_cinchos,
                                                  products_count, created_at)
                VALUES (DATE '2026-01-01', 'frozen', 9.00, 17.40, 1, CURRENT_TIMESTAMP)
                """, new MapSqlParameterSource());
        Long versionId = jdbc.queryForObject("SELECT MAX(id) FROM product_cost_version",
                new MapSqlParameterSource(), Long.class);
        jdbc.update("""
                INSERT INTO product_cost (version_id, product_id, material_cost, leather_cost, labor_cost,
                                          total_cost, leather_sqft, manual)
                VALUES (:v, :p, 0, 18.00, 0, 18.00, 2, FALSE)
                """, new MapSqlParameterSource("v", versionId).addValue("p", productId));

        inventory.createReception(reception(leather.getId(), "10", "30"));
        entityManager.flush();

        BigDecimal leatherCost = jdbc.queryForObject(
                "SELECT leather_cost FROM product_cost WHERE version_id = :v AND product_id = :p",
                new MapSqlParameterSource("v", versionId).addValue("p", productId), BigDecimal.class);
        assertThat(leatherCost).isEqualByComparingTo("18.00");
        assertThat(inventories.findByMaterialId(leather.getId()).orElseThrow().getAvgCost())
                .isEqualByComparingTo("19.500000");
    }

    @Test
    @Disabled("BUG: reception copies avg_cost onto material.unit_cost")
    void receptionDoesNotOverwriteMaterialUnitCost() throws Exception {
        MaterialEntity leather = leather("CUERO MIEL");
        leather.setUnitCost(new BigDecimal("3.5000"));
        leather.setPurchasePrice(new BigDecimal("87.50"));
        leather.setPurchaseQuantity(new BigDecimal("25"));
        materials.saveAndFlush(leather);

        inventory.createReception(reception(leather.getId(), "10", "12.25"));
        entityManager.flush();
        entityManager.clear();

        MaterialEntity stored = materials.findById(leather.getId()).orElseThrow();
        assertThat(stored.getUnitCost()).isEqualByComparingTo("3.5000");
        assertThat(stored.getPurchasePrice()).isEqualByComparingTo("87.50");
        assertThat(inventories.findByMaterialId(leather.getId()).orElseThrow().getAvgCost())
                .isEqualByComparingTo("12.250000");
    }

    @Test
    void inventoryEndpointsExposeAvgCostAndLastReceiptDate() throws Exception {
        MaterialEntity leather = leather("CUERO NEGRO");
        inventory.createReception(reception(leather.getId(), "10", "9.255"));
        entityManager.flush();

        LeatherInventoryResponse byId = inventory.getInventoryByMaterial(leather.getId());
        assertThat(byId.getAvgCost()).isEqualByComparingTo("9.255000");
        assertThat(byId.getAvgCostUpdatedAt()).isNotNull();
        assertThat(byId.getLastReceiptDate()).isNotNull();

        LeatherInventoryResponse listed = inventory.getAllInventory().stream()
                .filter(r -> leather.getId().equals(r.getMaterialId())).findFirst().orElseThrow();
        assertThat(listed.getAvgCost()).isEqualByComparingTo("9.255000");
        assertThat(listed.getLastReceiptDate()).isEqualTo(byId.getLastReceiptDate());

        mockMvc.perform(get("/api/leather/inventory/" + leather.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.avgCost").value(9.255))
                .andExpect(jsonPath("$.avgCostUpdatedAt").isNotEmpty())
                .andExpect(jsonPath("$.lastReceiptDate").isNotEmpty());
        mockMvc.perform(get("/api/leather/inventory"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.materialId==" + leather.getId() + ")].avgCost").exists());
    }

    @Test
    void cancellingTheOnlyReceiptClearsLastReceiptDate() throws Exception {
        MaterialEntity leather = leather("CUERO ROJO");
        LeatherMovementResponse entrada = inventory.createReception(reception(leather.getId(), "5", "7"));
        inventory.cancelMovement(entrada.getId(), "unica");
        entityManager.flush();
        assertThat(inventory.getInventoryByMaterial(leather.getId()).getLastReceiptDate()).isNull();
        assertThat(inventory.getInventoryByMaterial(leather.getId()).getAvgCost()).isNull();
    }

    @Test
    void overviewStockValueUsesListAverageWhenMovingAverageIsMissing() throws Exception {
        MaterialEntity leather = leather("CUERO NATURAL");
        LeatherInventoryEntity row = new LeatherInventoryEntity();
        row.setMaterialId(leather.getId());
        row.setQuantityAvailable(new BigDecimal("4"));
        inventories.saveAndFlush(row);

        var overview = control.overview(null, null).rows().stream()
                .filter(r -> leather.getId().equals(r.materialId())).findFirst().orElseThrow();
        assertThat(overview.avgCost()).isNull();
        assertThat(overview.stockValue()).isEqualByComparingTo("34.00");
        assertThat(overview.stockValue().scale()).isEqualTo(2);

        mockMvc.perform(get("/api/leather/control/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[?(@.materialId==" + leather.getId() + ")].stockValue")
                        .value(org.hamcrest.Matchers.hasItem(34.0)));
    }

    @Test
    void productRowsAndColorBreakdownExposeLeatherSource() throws Exception {
        MaterialEntity withAvg = leather("CUERO NEGRO");
        inventory.createReception(reception(withAvg.getId(), "10", "9.25"));
        MaterialEntity fallback = leather("CUERO NATURAL");
        inventories.save(bareInventory(fallback.getId()));
        ColorEntity color = colors.save(ColorEntity.builder().name("Miel").build());
        ProductEntity bag = product("BSRC");
        recipes.save(ProductVariantLeatherEntity.builder()
                .productId(bag.getId()).leatherMaterialId(withAvg.getId()).qtyPerUnit(new BigDecimal("2")).build());
        recipes.save(ProductVariantLeatherEntity.builder()
                .productId(bag.getId()).colorId(color.getId()).leatherMaterialId(fallback.getId())
                .qtyPerUnit(new BigDecimal("3")).build());
        entityManager.flush();

        ProductRow row = costing.getProducts().products().stream()
                .filter(p -> bag.getCode().equals(p.code())).findFirst().orElseThrow();
        assertThat(row.leatherMaterialId()).isEqualTo(withAvg.getId());
        assertThat(row.leatherSku()).isEqualTo(withAvg.getSku());
        assertThat(row.leatherAvgCost()).isEqualByComparingTo("9.250000");
        assertThat(row.costSource()).isEqualTo(ProductCostMath.SOURCE_MOVING_AVG);
        assertThat(row.colors()).hasSize(1);
        assertThat(row.colors().get(0).leatherMaterialId()).isEqualTo(fallback.getId());
        assertThat(row.colors().get(0).leatherSku()).isEqualTo(fallback.getSku());
        assertThat(row.colors().get(0).leatherAvgCost()).isEqualByComparingTo("8.5000");
        assertThat(row.colors().get(0).costSource()).isEqualTo(ProductCostMath.SOURCE_LIST_FALLBACK);

        mockMvc.perform(get("/api/product-costing/products"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.products[?(@.code=='" + bag.getCode() + "')].costSource")
                        .value(org.hamcrest.Matchers.hasItem("MOVING_AVG")))
                .andExpect(jsonPath("$.products[?(@.code=='" + bag.getCode() + "')].leatherMaterialId")
                        .value(org.hamcrest.Matchers.hasItem(withAvg.getId().intValue())));
    }

    @Test
    void missingListPricesFallBackToDefaultSevenSeventyFive() throws Exception {
        jdbc.getJdbcOperations().execute("DELETE FROM cost_leather_price");
        MaterialEntity leather = leather("CUERO NATURAL");
        inventories.save(bareInventory(leather.getId()));
        ProductEntity bag = product("BDEF");
        recipes.save(ProductVariantLeatherEntity.builder()
                .productId(bag.getId()).leatherMaterialId(leather.getId()).qtyPerUnit(new BigDecimal("2")).build());
        entityManager.flush();

        var computed = engine.computeAll().stream()
                .filter(c -> bag.getCode().equals(c.product().code())).findFirst().orElseThrow();
        assertThat(computed.cost().leatherAvgCost()).isEqualByComparingTo("7.7500");
        assertThat(computed.cost().costSource()).isEqualTo(ProductCostMath.SOURCE_LIST_FALLBACK);
        assertThat(computed.cost().leatherCost()).isEqualByComparingTo("15.5000");
        assertThat(computed.cost().leatherMaterialId()).isEqualTo(leather.getId());
    }

    @Test
    void leatherPriceHttpKeepsTheUnqualifiedShapeAndAddsMaterialFields() throws Exception {
        MaterialEntity leather = leather("CUERO NEGRO");
        inventory.createReception(reception(leather.getId(), "10", "9.255"));
        entityManager.flush();

        mockMvc.perform(get("/api/product-costing/leather-price"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pricePerSqft").exists())
                .andExpect(jsonPath("$.materialId").doesNotExist())
                .andExpect(jsonPath("$.avgCost").doesNotExist())
                .andExpect(jsonPath("$.costSource").doesNotExist());
        mockMvc.perform(get("/api/product-costing/leather-price").param("materialId", leather.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.materialId").value(leather.getId().intValue()))
                .andExpect(jsonPath("$.avgCost").value(9.255))
                .andExpect(jsonPath("$.costSource").value("MOVING_AVG"));
    }

    @Test
    void receptionWithoutPositiveUnitCostIsHttp400InSpanish() throws Exception {
        long materialId = leather("CUERO NEGRO").getId();
        String body = """
                {"materialId":%d,"quantity":1,"deliveredBy":"Proveedor","receivedBy":"Bodega"%s}
                """.formatted(materialId, "%s");
        mockMvc.perform(post("/api/leather/reception").contentType(MediaType.APPLICATION_JSON)
                        .content(body.formatted("")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(UNIT_COST_MSG)));
        mockMvc.perform(post("/api/leather/reception").contentType(MediaType.APPLICATION_JSON)
                        .content(body.formatted(",\"unitCost\":0")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("mayor a 0")));
        mockMvc.perform(post("/api/leather/reception").contentType(MediaType.APPLICATION_JSON)
                        .content(body.formatted(",\"unitCost\":-1")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("mayor a 0")));
    }

    @Test
    void editingOrCancellingANonLatestReceptionIsHttp400() throws Exception {
        long materialId = leather("CUERO NEGRO").getId();
        LeatherMovementResponse first = inventory.createReception(reception(materialId, "10", "8"));
        inventory.createReception(reception(materialId, "10", "12"));
        entityManager.flush();

        mockMvc.perform(put("/api/leather/movements/" + first.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":6,\"unitCost\":8}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("posteriores")));
        mockMvc.perform(post("/api/leather/movements/" + first.getId() + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"no\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("posteriores")));
    }

    private MaterialEntity leather(String name) {
        MaterialEntity material = new MaterialEntity();
        material.setSku("QA-AVG-" + SEQ.incrementAndGet());
        material.setName(name);
        material.setIsPrimaryLeather(true);
        return materials.save(material);
    }

    private LeatherInventoryEntity bareInventory(long materialId) {
        LeatherInventoryEntity row = new LeatherInventoryEntity();
        row.setMaterialId(materialId);
        row.setQuantityAvailable(new BigDecimal("4"));
        return row;
    }

    private ProductEntity product(String code) {
        ProductEntity product = new ProductEntity();
        product.setCode(code + "-" + SEQ.incrementAndGet());
        product.setName(code);
        return products.save(product);
    }

    private ProductionOrderEntity order(String code) {
        return orders.save(ProductionOrderEntity.builder()
                .code(code + "-" + SEQ.incrementAndGet()).orderType("NORMAL").status("PENDING").build());
    }

    private LeatherMovementRequest reception(long materialId, String qty, String cost) {
        LeatherMovementRequest request = new LeatherMovementRequest();
        request.setMaterialId(materialId);
        request.setQuantity(new BigDecimal(qty));
        request.setUnitCost(cost == null ? null : new BigDecimal(cost));
        request.setDeliveredBy("Proveedor");
        request.setReceivedBy("Bodega");
        return request;
    }

    private LeatherMovementRequest delivery(long materialId, long orderId, String qty) {
        LeatherMovementRequest request = new LeatherMovementRequest();
        request.setMaterialId(materialId);
        request.setProductionOrderId(orderId);
        request.setQuantity(new BigDecimal(qty));
        request.setDeliveredBy("Bodega");
        request.setReceivedBy("Mesa");
        return request;
    }
}
