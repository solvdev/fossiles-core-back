package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.KioskCashSessionOpenRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskSaleVoidRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosDepositSlipUpdateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosPromotionEstimateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosExtraRequestCreateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosHeldCartRequest;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosExtraRequestResponse;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosSaleRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPromotionRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPromotionTierRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosSaleRestoreRequest;
import com.fossiles.fossilescorebackend.application.dto.response.KioskBankDepositReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCashSessionResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosContextResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosReportsResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosSaleResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioscoMovementEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioscoMovementType;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioscoStockEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskDailySalesHistEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskPromotionEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskPromotionTierEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskSaleItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskSiteEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductCategoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductInventoryLocation;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioscoMovementRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioscoStockRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskDailySalesHistRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskPromotionRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskSiteRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LocationRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductInventoryLocationRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductCategoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.RoleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.config.FelEmissionProperties;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class KioskPosServiceTest {

    @Autowired
    private KioskPosService kioskPosService;

    @Autowired
    private KioskPosExtraRequestService extraRequestService;

    @Autowired
    private KioskPosHeldCartService heldCartService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private LocationRepository locationRepository;

    @Autowired
    private ProductCategoryRepository productCategoryRepository;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private ColorRepository colorRepository;

    @Autowired
    private ProductInventoryLocationRepository inventoryRepository;

    @Autowired
    private KioscoStockRepository kioscoStockRepository;

    @Autowired
    private KioskPromotionRepository promotionRepository;

    @Autowired
    private KioskSaleRepository saleRepository;

    @Autowired
    private KioscoMovementRepository kioscoMovementRepository;

    @Autowired
    private TaxInvoiceService taxInvoiceService;

    @Autowired
    private KioskSaleInvoiceMapper saleInvoiceMapper;

    @Autowired
    private FelFactXmlBuilder felFactXmlBuilder;

    @Autowired
    private FelEmissionProperties felEmissionProperties;

    @Autowired
    private KioskSiteRepository kioskSiteRepository;

    @Autowired
    private KioskDailySalesHistRepository kioskDailySalesHistRepository;

    @MockBean
    private SecurityUtil securityUtil;

    private UserEntity encargada;
    private UserEntity admin;
    private LocationEntity kioskA;
    private LocationEntity kioskB;
    private ProductEntity wallet;
    private ProductCategoryEntity billeterasCategory;
    private ColorEntity negro;

    @BeforeEach
    void setUp() throws BusinessException {
        RoleEntity encargadaRole = roleRepository.save(RoleEntity.builder().name("ENCARGADA").build());
        RoleEntity adminRole = roleRepository.save(RoleEntity.builder().name("ADMIN").build());

        encargada = userRepository.save(UserEntity.builder()
                .username("encargada.pos")
                .email("encargada@fossiles.test")
                .password("x")
                .status("ACTIVE")
                .roles(new HashSet<>(Set.of(encargadaRole)))
                .build());

        admin = userRepository.save(UserEntity.builder()
                .username("admin.pos")
                .email("admin@fossiles.test")
                .password("x")
                .status("ACTIVE")
                .roles(new HashSet<>(Set.of(adminRole)))
                .build());

        kioskA = locationRepository.save(LocationEntity.builder()
                .code("KIOSK_A")
                .name("Kiosko A")
                .categoria("KIOSKO")
                .encargadoId(encargada.getId())
                .build());

        kioskB = locationRepository.save(LocationEntity.builder()
                .code("KIOSK_B")
                .name("Kiosko B")
                .categoria("KIOSKO")
                .encargadoId(admin.getId())
                .build());

        wallet = productRepository.save(ProductEntity.builder()
                .code("BILL-001")
                .name("Billetera Clasica")
                .salePrice(new BigDecimal("250.00"))
                .build());

        billeterasCategory = productCategoryRepository.save(ProductCategoryEntity.builder()
                .code("BILL")
                .name("Billeteras")
                .build());
        wallet.setCategoryId(billeterasCategory.getId());
        wallet = productRepository.save(wallet);

        negro = colorRepository.save(ColorEntity.builder().name("NEGRO").build());

        inventoryRepository.save(ProductInventoryLocation.builder()
                .productId(wallet.getId())
                .locationId(kioskA.getId())
                .colorId(negro.getId())
                .quantity(new BigDecimal("5"))
                .build());

        inventoryRepository.save(ProductInventoryLocation.builder()
                .productId(wallet.getId())
                .locationId(kioskB.getId())
                .colorId(negro.getId())
                .quantity(new BigDecimal("3"))
                .build());

        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskA.getId())
                .productId(wallet.getId())
                .colorId(negro.getId())
                .currentStock(5)
                .build());

        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskB.getId())
                .productId(wallet.getId())
                .colorId(negro.getId())
                .currentStock(3)
                .build());

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        kioskPosService.openCashSession(KioskCashSessionOpenRequest.builder()
                .kioskLocationId(kioskA.getId())
                .build());
    }

    @Test
    void createSale_reducesInventory() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .items(List.of(item(wallet.getId(), negro.getId(), new BigDecimal("2"))))
                .build());

        assertThat(sale.getSaleNumber()).startsWith("POS-");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("500.00");

        KioscoStockEntity kiosco = kioscoStockRepository
                .findByLocationIdAndProductIdAndColorId(kioskA.getId(), wallet.getId(), negro.getId())
                .orElseThrow();
        assertThat(kiosco.getCurrentStock()).isEqualTo(3);

        // POS no debe tocar inventario legacy
        ProductInventoryLocation legacy = inventoryRepository
                .findByProductIdAndLocationIdAndColorId(wallet.getId(), kioskA.getId(), negro.getId())
                .orElseThrow();
        assertThat(legacy.getQuantity()).isEqualByComparingTo("5");
    }

    @Test
    void createSale_keepsSoldBrandOnSaleLineAndDetail() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskA.getId())
                .productId(wallet.getId())
                .colorId(negro.getId())
                .hardwareCondition("LEVIS")
                .currentStock(4)
                .build());

        KioskPosSaleRequest.ItemRequest levis = item(wallet.getId(), negro.getId(), new BigDecimal("1"));
        levis.setHardwareCondition("LEVIS");

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .items(List.of(levis, item(wallet.getId(), negro.getId(), new BigDecimal("1"))))
                .build());

        KioskPosSaleResponse.Item branded = sale.getItems().get(0);
        assertThat(branded.getHardwareCondition()).isEqualTo("LEVIS");
        assertThat(branded.getHardwareLabel()).isEqualTo("LEVIS");

        KioskPosSaleResponse.Item defaultLine = sale.getItems().get(1);
        assertThat(defaultLine.getHardwareCondition()).isEqualTo("NUEVO");
    }

    @Test
    void createSale_discountsEachBrandWhenSameProductAndColorAreSoldInTwoBrands() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        for (String brand : List.of("LEVIS", "NAUTICA")) {
            kioscoStockRepository.save(KioscoStockEntity.builder()
                    .locationId(kioskA.getId())
                    .productId(wallet.getId())
                    .colorId(negro.getId())
                    .hardwareCondition(brand)
                    .currentStock(4)
                    .build());
        }

        KioskPosSaleRequest.ItemRequest levis = item(wallet.getId(), negro.getId(), new BigDecimal("1"));
        levis.setHardwareCondition("LEVIS");
        KioskPosSaleRequest.ItemRequest nautica = item(wallet.getId(), negro.getId(), new BigDecimal("1"));
        nautica.setHardwareCondition("NAUTICA");

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .items(List.of(levis, nautica))
                .build());

        // Las dos marcas deben descontar su propia unidad (antes la segunda se descartaba).
        assertThat(stockOf("LEVIS")).isEqualTo(3);
        assertThat(stockOf("NAUTICA")).isEqualTo(3);

        kioskPosService.voidSale(
                sale.getId(), kioskA.getId(), KioskSaleVoidRequest.builder().reason("error de venta").build());

        assertThat(stockOf("LEVIS")).isEqualTo(4);
        assertThat(stockOf("NAUTICA")).isEqualTo(4);
        assertThat(stockOf("NUEVO")).isEqualTo(5);
    }

    @Test
    void createSale_entrecuerosWithoutInvoice_registersStockExitInsteadOfSale() throws Exception {
        enableEntrecuerosKiosk();
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .requestInvoice(false)
                .shippingSheetNumber("1842")
                .items(List.of(item(wallet.getId(), negro.getId(), new BigDecimal("2"))))
                .build());

        assertThat(sale.getFelStatus()).isEqualTo("SKIPPED");
        assertThat(currentStock(wallet.getId())).isEqualTo(3);
        List<KioscoMovementEntity> movements = movementsOfSale(sale.getId());
        assertThat(movements).hasSize(1);
        KioscoMovementEntity exit = movements.get(0);
        // Sin factura no es venta: el kardex lo cuenta como salida (Sal.) y el motivo trae el número de venta.
        assertThat(exit.getMovementType()).isEqualTo(KioscoMovementType.SALIDA);
        assertThat(exit.getReason()).isEqualTo("Venta sin factura " + sale.getSaleNumber());
        assertThat(exit.getStockBefore() - exit.getStockAfter()).isEqualTo(2);
        assertThat(KioscoInventoryService.isSalidaVentaSinFactura(exit)).isTrue();

        // La anulación devuelve las unidades al mismo stock aunque no exista un movimiento VENTA.
        kioskPosService.voidSale(
                sale.getId(), kioskA.getId(), KioskSaleVoidRequest.builder().reason("error de venta").build());

        assertThat(currentStock(wallet.getId())).isEqualTo(5);
        assertThat(movementsOfSale(sale.getId()))
                .extracting(KioscoMovementEntity::getMovementType)
                .containsExactlyInAnyOrder(KioscoMovementType.SALIDA, KioscoMovementType.ANULACION);
    }

    @Test
    void createSale_entrecuerosWithInvoice_keepsSaleMovement() throws Exception {
        enableEntrecuerosKiosk();
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .requestInvoice(true)
                .shippingSheetNumber("1843")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        List<KioscoMovementEntity> movements = movementsOfSale(sale.getId());
        assertThat(movements).hasSize(1);
        assertThat(movements.get(0).getMovementType()).isEqualTo(KioscoMovementType.VENTA);
        assertThat(KioscoInventoryService.isSalidaVentaSinFactura(movements.get(0))).isFalse();
    }

    private List<KioscoMovementEntity> movementsOfSale(Long saleId) {
        return kioscoMovementRepository.findAll().stream()
                .filter(m -> saleId.equals(m.getReferenceId()))
                .toList();
    }

    private int stockOf(String hardware) {
        return kioscoStockRepository
                .findByLocationIdAndProductIdAndColorIdAndHardwareCondition(
                        kioskA.getId(), wallet.getId(), negro.getId(), hardware)
                .orElseThrow()
                .getCurrentStock();
    }

    @Test
    void voidSale_returnsUnitsToTheBrandStockTheyWereSoldFrom() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskA.getId())
                .productId(wallet.getId())
                .colorId(negro.getId())
                .hardwareCondition("LEVIS")
                .currentStock(4)
                .build());

        // Dos líneas de la misma marca: se descuentan juntas y deben regresar juntas.
        KioskPosSaleRequest.ItemRequest first = item(wallet.getId(), negro.getId(), new BigDecimal("1"));
        first.setHardwareCondition("LEVIS");
        KioskPosSaleRequest.ItemRequest second = item(wallet.getId(), negro.getId(), new BigDecimal("1"));
        second.setHardwareCondition("LEVIS");
        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .items(List.of(first, second))
                .build());

        kioskPosService.voidSale(
                sale.getId(), kioskA.getId(), KioskSaleVoidRequest.builder().reason("error de venta").build());

        KioscoStockEntity levis = kioscoStockRepository
                .findByLocationIdAndProductIdAndColorIdAndHardwareCondition(
                        kioskA.getId(), wallet.getId(), negro.getId(), "LEVIS")
                .orElseThrow();
        KioscoStockEntity nuevo = kioscoStockRepository
                .findByLocationIdAndProductIdAndColorIdAndHardwareCondition(
                        kioskA.getId(), wallet.getId(), negro.getId(), "NUEVO")
                .orElseThrow();
        assertThat(levis.getCurrentStock()).isEqualTo(4);
        // La fila genérica NUEVO no debe recibir unidades fantasma de la anulación.
        assertThat(nuevo.getCurrentStock()).isEqualTo(5);
    }

    @Test
    void createSale_rejectsInsufficientStock() {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("2000.00"))
                .items(List.of(item(wallet.getId(), negro.getId(), new BigDecimal("10"))))
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Stock insuficiente");
    }

    @Test
    void createSale_succeedsWhenLegacyZeroButKioscoHasStock() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        ProductInventoryLocation legacy = inventoryRepository
                .findByProductIdAndLocationIdAndColorId(wallet.getId(), kioskA.getId(), negro.getId())
                .orElseThrow();
        legacy.setQuantity(BigDecimal.ZERO);
        inventoryRepository.save(legacy);

        KioscoStockEntity kiosco = kioscoStockRepository
                .findByLocationIdAndProductIdAndColorId(kioskA.getId(), wallet.getId(), negro.getId())
                .orElseThrow();
        kiosco.setCurrentStock(1);
        kioscoStockRepository.save(kiosco);

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("250.00"))
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSaleNumber()).startsWith("POS-");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("250.00");

        ProductInventoryLocation legacyAfter = inventoryRepository
                .findByProductIdAndLocationIdAndColorId(wallet.getId(), kioskA.getId(), negro.getId())
                .orElseThrow();
        assertThat(legacyAfter.getQuantity()).isEqualByComparingTo(BigDecimal.ZERO);

        KioscoStockEntity kioscoAfter = kioscoStockRepository
                .findByLocationIdAndProductIdAndColorId(kioskA.getId(), wallet.getId(), negro.getId())
                .orElseThrow();
        assertThat(kioscoAfter.getCurrentStock()).isEqualTo(0);
    }

    @Test
    void createSale_requiresCardDataForTarjeta() {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("número de autorización");
    }

    @Test
    void createSale_rejectsInvalidCardLast4() {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("12")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("últimos 4 dígitos");
    }

    @Test
    void createSale_doesNotInvoiceWithoutRequestOrNit() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("9876")
                .cardBrand("VISA")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getCardAuthNumber()).isEqualTo("123456");
        assertThat(sale.getCardLast4()).isEqualTo("9876");
        assertThat(sale.getInvoice()).isNull();
    }

    @Test
    void createSale_assignsLocationInternalNumberOnlyWhenInvoiced() throws Exception {
        kioskA.setInternalSeriesCode("A1");
        locationRepository.save(kioskA);
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse firstSale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("250.00"))
                .customerTaxId("CF")
                .email("cliente@example.com")
                .requestInvoice(true)
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());
        KioskPosSaleResponse secondSale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("250.00"))
                .customerTaxId("CF")
                .email("cliente2@example.com")
                .requestInvoice(true)
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(firstSale.getInvoice()).isNull();
        assertThat(secondSale.getInvoice()).isNull();

        taxInvoiceService.issueFromKioskSaleId(firstSale.getId());
        taxInvoiceService.issueFromKioskSaleId(secondSale.getId());

        KioskPosSaleResponse firstInvoiced = kioskPosService.getSaleById(firstSale.getId(), kioskA.getId());
        KioskPosSaleResponse secondInvoiced = kioskPosService.getSaleById(secondSale.getId(), kioskA.getId());

        assertThat(firstInvoiced.getInvoice()).isNotNull();
        assertThat(firstInvoiced.getInvoice().getInternalNumber()).isEqualTo("A1-1");
        assertThat(secondInvoiced.getInvoice().getInternalNumber()).isEqualTo("A1-2");
    }

    @Test
    void openCashSession_usesKioskConfiguredOpeningAmount() throws Exception {
        kioskB.setPosOpeningCashAmount(new BigDecimal("500.00"));
        locationRepository.save(kioskB);
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskCashSessionResponse session = kioskPosService.openCashSession(KioskCashSessionOpenRequest.builder()
                .kioskLocationId(kioskB.getId())
                .build());

        assertThat(session.getOpeningAmount()).isEqualByComparingTo("500.00");
    }

    @Test
    void discount_percent_and_fixed() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskPromotionEntity percentPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("10%")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("10"))
                .active(true)
                .build());

        KioskPosSaleResponse percentSale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(percentPromo.getId())
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(percentSale.getSubtotal()).isEqualByComparingTo("250.00");
        assertThat(percentSale.getDiscountAmount()).isEqualByComparingTo("25.00");
        assertThat(percentSale.getTotalAmount()).isEqualByComparingTo("225.00");

        KioskPromotionEntity fixedPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("Q50")
                .discountType("FIXED")
                .discountValue(new BigDecimal("50"))
                .active(true)
                .build());

        KioskPosSaleResponse fixedSale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(fixedPromo.getId())
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(fixedSale.getDiscountAmount()).isEqualByComparingTo("50.00");
        assertThat(fixedSale.getTotalAmount()).isEqualByComparingTo("200.00");
    }

    @Autowired
    private com.fossiles.fossilescorebackend.application.service.store.StorePromotionService storePromotionService;

    @Autowired
    private com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository productWebRepository;

    @Test
    void cotizacionDeLaPagina_sinSesionYConPromocionEnLinea() throws Exception {
        wallet.setStatus("ACTIVE");
        wallet = productRepository.save(wallet);
        productWebRepository.save(com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity.builder()
                .productId(wallet.getId()).published(true).build());
        com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderItem item =
                new com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderItem();
        item.setProductId(wallet.getId());
        item.setColorId(negro.getId());
        item.setSize("Única");
        item.setQuantity(1);

        var sinPromo = storePromotionService.quote(List.of(item), "TARJETA", null, null);
        assertThat(sinPromo.getPromotionName()).isNull();
        assertThat(sinPromo.getLines()).hasSize(1);

        promotionRepository.save(KioskPromotionEntity.builder()
                .name("Web 20%").discountType("PERCENT").discountValue(new BigDecimal("20"))
                .active(true).appliesOnline(true).build());
        var conPromo = storePromotionService.quote(List.of(item), "CONTRA_ENTREGA", null, null);
        assertThat(conPromo.getPromotionName()).isEqualTo("Web 20%");
        assertThat(conPromo.getLines().get(0).getUnitPrice()).isEqualByComparingTo("200.00");
    }

    @Test
    void promocionEnLinea_soloLasMarcadasYNoEntranAlPos() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        promotionRepository.save(KioskPromotionEntity.builder()
                .name("Solo kioscos 50%").discountType("PERCENT").discountValue(new BigDecimal("50"))
                .active(true).build());
        KioskPromotionEntity online = promotionRepository.save(KioskPromotionEntity.builder()
                .name("Solo en línea 20%").discountType("PERCENT").discountValue(new BigDecimal("20"))
                .active(true).appliesKiosks(false).appliesOnline(true).build());
        promotionRepository.save(KioskPromotionEntity.builder()
                .name("Ambos Q10").discountType("FIXED").discountValue(new BigDecimal("10"))
                .active(true).appliesOnline(true).build());

        List<KioskPosService.OnlineLine> lines = List.of(
                new KioskPosService.OnlineLine(wallet.getId(), negro.getId(), null, new BigDecimal("2"), new BigDecimal("250.00")));
        KioskPosService.OnlineDiscount best = kioskPosService.estimateOnlinePromotion(lines, null, "CONTRA_ENTREGA");
        assertThat(best.promotionId()).isEqualTo(online.getId());
        assertThat(best.discountAmount()).isEqualByComparingTo("100.00");
        assertThat(best.lineDiscounts().get(0)).isEqualByComparingTo("100.00");

        assertThat(kioskPosService.getOnlinePromotions()).extracting("name")
                .containsExactlyInAnyOrder("Solo en línea 20%", "Ambos Q10");
        assertThat(kioskPosService.getPromotions(true, kioskA.getId())).extracting("name")
                .contains("Solo kioscos 50%", "Ambos Q10")
                .doesNotContain("Solo en línea 20%");
        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA").cardAuthNumber("123456").cardLast4("1234").cardBrand("VISA")
                .promotionId(online.getId())
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build()))
                .hasMessageContaining("solo de venta en línea");
    }

    @Test
    void createSale_chargeWithoutDiscount_skipsDefaultAndPromotion() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskPromotionEntity percentPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("10%")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("10"))
                .active(true)
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(percentPromo.getId())
                .manualDiscountPercent(new BigDecimal("15"))
                .chargeWithoutDiscount(true)
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("250.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("250.00");
        assertThat(sale.getPromotionId()).isNull();
        assertThat(sale.getPromotionName()).isNull();
    }

    @Test
    void discount_tiered_percent_by_audience_line() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        ProductCategoryEntity bolsosCategory = productCategoryRepository.save(ProductCategoryEntity.builder()
                .code("BOL")
                .name("Bolsos dama")
                .build());
        ProductCategoryEntity tarjeterosCategory = productCategoryRepository.save(ProductCategoryEntity.builder()
                .code("TAR")
                .name("Tarjeteros")
                .build());

        ProductEntity damaProduct = productRepository.save(ProductEntity.builder()
                .code("DAMA-001")
                .name("Bolso Dama")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("DAMA")
                .categoryId(bolsosCategory.getId())
                .build());
        ProductEntity caballeroProduct = productRepository.save(ProductEntity.builder()
                .code("CAB-001")
                .name("Billetera Caballero")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("CABALLERO")
                .categoryId(billeterasCategory.getId())
                .build());
        ProductEntity unisexProduct = productRepository.save(ProductEntity.builder()
                .code("UNI-001")
                .name("Tarjetero Unisex")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("UNISEX")
                .categoryId(tarjeterosCategory.getId())
                .build());

        seedInventory(damaProduct.getId(), 5);
        seedInventory(caballeroProduct.getId(), 5);
        seedInventory(unisexProduct.getId(), 5);

        var created = kioskPosService.createPromotion(KioskPromotionRequest.builder()
                .name("Liquidacion por linea")
                .discountType("TIERED_PERCENT")
                .active(true)
                .tiers(List.of(
                        KioskPromotionTierRequest.builder()
                                .audienceCategory("DAMA")
                                .categoryId(bolsosCategory.getId())
                                .discountValue(new BigDecimal("15"))
                                .build(),
                        KioskPromotionTierRequest.builder()
                                .audienceCategory("CABALLERO")
                                .categoryId(billeterasCategory.getId())
                                .discountValue(new BigDecimal("10"))
                                .build(),
                        KioskPromotionTierRequest.builder()
                                .audienceCategory("UNISEX")
                                .categoryId(tarjeterosCategory.getId())
                                .discountValue(new BigDecimal("5"))
                                .build()))
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(created.getId())
                .items(List.of(
                        item(damaProduct.getId(), negro.getId(), BigDecimal.ONE),
                        item(caballeroProduct.getId(), negro.getId(), BigDecimal.ONE),
                        item(unisexProduct.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("300.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("30.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("270.00");
    }

    @Test
    void discount_tiered_percent_zero_tier_skips_line() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        ProductCategoryEntity bolsosCategory = productCategoryRepository.save(ProductCategoryEntity.builder()
                .code("BOL2")
                .name("Bolsos teen")
                .build());
        ProductCategoryEntity tarjeterosCategory = productCategoryRepository.save(ProductCategoryEntity.builder()
                .code("TAR2")
                .name("Monederos")
                .build());

        ProductEntity damaProduct = productRepository.save(ProductEntity.builder()
                .code("DAMA-002")
                .name("Bolso Dama Promo")
                .salePrice(new BigDecimal("200.00"))
                .audienceCategory("DAMA")
                .categoryId(bolsosCategory.getId())
                .build());
        ProductEntity unisexProduct = productRepository.save(ProductEntity.builder()
                .code("UNI-002")
                .name("Monedero Unisex Promo")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("UNISEX")
                .categoryId(tarjeterosCategory.getId())
                .build());

        seedInventory(damaProduct.getId(), 5);
        seedInventory(unisexProduct.getId(), 5);

        KioskPromotionEntity tieredPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("Solo dama")
                .discountType("TIERED_PERCENT")
                .discountValue(BigDecimal.ZERO)
                .active(true)
                .build());
        tieredPromo.setTiers(new ArrayList<>(List.of(
                KioskPromotionTierEntity.builder()
                        .promotion(tieredPromo)
                        .audienceCategory("DAMA")
                        .categoryId(bolsosCategory.getId())
                        .discountValue(new BigDecimal("10"))
                        .build(),
                KioskPromotionTierEntity.builder()
                        .promotion(tieredPromo)
                        .audienceCategory("UNISEX")
                        .categoryId(tarjeterosCategory.getId())
                        .discountValue(BigDecimal.ZERO)
                        .build())));
        promotionRepository.save(tieredPromo);

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(tieredPromo.getId())
                .items(List.of(
                        item(damaProduct.getId(), negro.getId(), BigDecimal.ONE),
                        item(unisexProduct.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("300.00");
        // dama 10% (tier) = 20; unisex con tier en 0 → sin descuento
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("20.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("280.00");
    }

    @Test
    void discount_tiered_percent_only_applies_to_lines_with_tier() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        ProductCategoryEntity mariconerasCategory = productCategoryRepository.save(ProductCategoryEntity.builder()
                .code("MAR")
                .name("Mariconeras")
                .build());

        ProductEntity mariconera = productRepository.save(ProductEntity.builder()
                .code("MR-4")
                .name("Mariconera Multiple")
                .salePrice(new BigDecimal("708.00"))
                .audienceCategory("CABALLERO")
                .categoryId(mariconerasCategory.getId())
                .build());
        ProductEntity billetera = productRepository.save(ProductEntity.builder()
                .code("B-57")
                .name("Billetera Florencia")
                .salePrice(new BigDecimal("517.00"))
                .audienceCategory("CABALLERO")
                .categoryId(billeterasCategory.getId())
                .build());

        seedInventory(mariconera.getId(), 5);
        seedInventory(billetera.getId(), 5);

        var created = kioskPosService.createPromotion(KioskPromotionRequest.builder()
                .name("BONO 14")
                .discountType("TIERED_PERCENT")
                .active(true)
                .tiers(List.of(
                        KioskPromotionTierRequest.builder()
                                .audienceCategory("CABALLERO")
                                .categoryId(billeterasCategory.getId())
                                .discountValue(new BigDecimal("15"))
                                .build(),
                        KioskPromotionTierRequest.builder()
                                .audienceCategory("DAMA")
                                .categoryId(billeterasCategory.getId())
                                .discountValue(new BigDecimal("15"))
                                .build()))
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(created.getId())
                .items(List.of(
                        item(mariconera.getId(), negro.getId(), BigDecimal.ONE),
                        item(billetera.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        // mariconera sin tier → 0; billetera 517*15% = 77.55
        assertThat(sale.getSubtotal()).isEqualByComparingTo("1225.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("77.55");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("1147.45");
    }

    @Test
    void discount_auto_applies_tier_without_manual_selection() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        ProductEntity caballeroProduct = productRepository.save(ProductEntity.builder()
                .code("CAB-AUTO")
                .name("Billetera Auto")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("CABALLERO")
                .categoryId(billeterasCategory.getId())
                .build());
        seedInventory(caballeroProduct.getId(), 5);

        KioskPromotionEntity tieredPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("Auto caballero billeteras")
                .discountType("TIERED_PERCENT")
                .discountValue(BigDecimal.ZERO)
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());
        tieredPromo.setTiers(new ArrayList<>(List.of(
                KioskPromotionTierEntity.builder()
                        .promotion(tieredPromo)
                        .audienceCategory("CABALLERO")
                        .categoryId(billeterasCategory.getId())
                        .discountValue(new BigDecimal("10"))
                        .build())));
        promotionRepository.save(tieredPromo);

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(caballeroProduct.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("10.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("90.00");
        assertThat(sale.getPromotionName()).isEqualTo("Promoción automática");
    }

    @Test
    void no_discount_applies_without_promotion() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("250.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("250.00");
        assertThat(sale.getPromotionId()).isNull();
        assertThat(sale.getPromotionName()).isNull();
    }

    @Test
    void promotion_percent_applies_on_original_price() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPromotionEntity percentPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("15% promo")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("15"))
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(percentPromo.getId())
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("250.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("37.50");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("212.50");
        assertThat(sale.getPromotionName()).isEqualTo("15% promo");
    }

    @Test
    void discount_never_applies_to_packaging() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        ProductEntity packaging = productRepository.save(ProductEntity.builder()
                .code("SUM-001")
                .name("Empaque regalo")
                .salePrice(new BigDecimal("20.00"))
                .categoryId(billeterasCategory.getId())
                .build());
        seedInventory(packaging.getId(), 5);

        KioskPromotionEntity tieredPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("No empaques")
                .discountType("TIERED_PERCENT")
                .discountValue(BigDecimal.ZERO)
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());
        tieredPromo.setTiers(new ArrayList<>(List.of(
                KioskPromotionTierEntity.builder()
                        .promotion(tieredPromo)
                        .audienceCategory("UNISEX")
                        .categoryId(billeterasCategory.getId())
                        .discountValue(new BigDecimal("50"))
                        .build())));
        promotionRepository.save(tieredPromo);

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(packaging.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("20.00");
    }

    @Test
    void discount_manual_percent_excludes_packaging() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        ProductEntity packaging = productRepository.save(ProductEntity.builder()
                .code("SUM-002")
                .name("Bolsa SUM")
                .salePrice(new BigDecimal("20.00"))
                .build());
        seedInventory(packaging.getId(), 5);

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .manualDiscountPercent(new BigDecimal("10"))
                .items(List.of(
                        item(wallet.getId(), negro.getId(), BigDecimal.ONE),
                        item(packaging.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("270.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("25.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("245.00");
    }

    @Test
    void packagingPosPrice_ignoresCatalogDiscountedPrice() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        ProductEntity packaging = productRepository.save(ProductEntity.builder()
                .code("SUM-003")
                .name("Bolsa SUM precio fijo")
                .salePrice(new BigDecimal("2.00"))
                .discountedPrice(new BigDecimal("1.80"))
                .build());
        seedInventory(packaging.getId(), 5);

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(packaging.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getItems()).hasSize(1);
        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("2.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("2.00");
    }

    @Test
    void discount_auto_applies_percent_without_manual_selection() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPromotionEntity percentPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("10% auto")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("10"))
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("25.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("225.00");
        assertThat(sale.getPromotionId()).isEqualTo(percentPromo.getId());
        assertThat(sale.getPromotionName()).isEqualTo("10% auto");
    }

    @Test
    void discount_auto_applies_combo_without_manual_selection() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPromotionEntity combo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("2x1 auto")
                .discountType("COMBO")
                .discountValue(BigDecimal.ZERO)
                .comboBuyQty(2)
                .comboPayQty(1)
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(wallet.getId(), negro.getId(), new BigDecimal("2"))))
                .build());

        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("250.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("250.00");
        assertThat(sale.getPromotionId()).isEqualTo(combo.getId());
        assertThat(sale.getPromotionName()).isEqualTo("2x1 auto");
    }

    @Test
    void admin_manage_view_lists_all_promotions_including_other_kiosk() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskPromotionEntity promoA = promotionRepository.save(KioskPromotionEntity.builder()
                .name("Promo kiosko A")
                .discountType("TIERED_PERCENT")
                .discountValue(BigDecimal.ZERO)
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());
        promoA.setTiers(new ArrayList<>(List.of(
                KioskPromotionTierEntity.builder()
                        .promotion(promoA)
                        .audienceCategory("CABALLERO")
                        .categoryId(billeterasCategory.getId())
                        .discountValue(new BigDecimal("10"))
                        .build())));
        promotionRepository.save(promoA);

        var rows = kioskPosService.getPromotions(false, kioskB.getId());

        assertThat(rows.stream().anyMatch(row -> "Promo kiosko A".equals(row.getName()))).isTrue();
    }

    @Test
    void managerDashboard_reflects_completed_sales() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        var dashboard = kioskPosService.getManagerDashboard(kioskA.getId());

        assertThat(dashboard.getToday().getCount()).isEqualTo(1);
        assertThat(dashboard.getToday().getAmount()).isEqualByComparingTo(sale.getTotalAmount());
        assertThat(dashboard.getMonthToDate().getCount()).isEqualTo(1);
        assertThat(dashboard.getMonthToDate().getAmount()).isEqualByComparingTo(sale.getTotalAmount());
    }

    @Test
    void managerDashboard_compares_with_last_year_from_historic_sales() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        LocalDate today = GuatemalaDateTime.today();
        LocalDate todayLastYear = today.minusYears(1);
        LocalDate monthStartLastYear = today.withDayOfMonth(1).minusYears(1);
        KioskSiteEntity site = kioskSiteRepository.save(KioskSiteEntity.builder()
                .name("KIOSKO A").locationId(kioskA.getId()).build());
        kioskDailySalesHistRepository.save(KioskDailySalesHistEntity.builder()
                .siteId(site.getId()).saleDate(todayLastYear).amount(new BigDecimal("250.00")).build());
        BigDecimal expectedMonthToDateLastYear = new BigDecimal("250.00");
        if (!monthStartLastYear.equals(todayLastYear)) {
            kioskDailySalesHistRepository.save(KioskDailySalesHistEntity.builder()
                    .siteId(site.getId()).saleDate(monthStartLastYear).amount(new BigDecimal("100.00")).build());
            expectedMonthToDateLastYear = new BigDecimal("350.00");
        }

        var dashboard = kioskPosService.getManagerDashboard(kioskA.getId());

        assertThat(dashboard.getTodayLastYear().getAmount()).isEqualByComparingTo("250.00");
        assertThat(dashboard.getTodayLastYear().getCount()).isNull();
        assertThat(dashboard.getMonthToDateLastYear().getAmount()).isEqualByComparingTo(expectedMonthToDateLastYear);
        // Sin ventas hoy: el dia sin operacion es 0.00 y la variacion contra 250.00 es -100 %.
        assertThat(dashboard.getToday().getAmount()).isEqualByComparingTo("0.00");
        assertThat(dashboard.getGrowthVsLastYearPercent()).isEqualByComparingTo("-100.0");
    }

    @Test
    void managerDashboard_excludes_test_sales() {
        KioskSaleEntity testSale = KioskSaleEntity.builder().status("COMPLETED").testSale(true).build();
        KioskSaleEntity realSale = KioskSaleEntity.builder().status("COMPLETED").testSale(false).build();

        assertThat(KioskPosService.countsForManagerDashboard(testSale)).isFalse();
        assertThat(KioskPosService.countsForManagerDashboard(realSale)).isTrue();
    }

    @Test
    void discount_percent_with_audience_line_keeps_legacy_behavior() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        ProductEntity damaProduct = productRepository.save(ProductEntity.builder()
                .code("DAMA-003")
                .name("Bolso Dama Legacy")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("DAMA")
                .build());
        ProductEntity caballeroProduct = productRepository.save(ProductEntity.builder()
                .code("CAB-003")
                .name("Billetera Caballero Legacy")
                .salePrice(new BigDecimal("100.00"))
                .audienceCategory("CABALLERO")
                .build());

        seedInventory(damaProduct.getId(), 5);
        seedInventory(caballeroProduct.getId(), 5);

        KioskPromotionEntity damaPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("10% Dama")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("10"))
                .audienceCategory("DAMA")
                .active(true)
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(damaPromo.getId())
                .items(List.of(
                        item(damaProduct.getId(), negro.getId(), BigDecimal.ONE),
                        item(caballeroProduct.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("200.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("10.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("190.00");
    }

    @Test
    void discount_combo_2x1() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskPromotionEntity combo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("2x1")
                .discountType("COMBO")
                .discountValue(BigDecimal.ZERO)
                .comboBuyQty(2)
                .comboPayQty(1)
                .active(true)
                .build());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .promotionId(combo.getId())
                .items(List.of(item(wallet.getId(), negro.getId(), new BigDecimal("2"))))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("500.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("250.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("250.00");
    }

    @Test
    void cash_change_calculation() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("300.00"))
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getTotalAmount()).isEqualByComparingTo("250.00");
        assertThat(sale.getAmountReceived()).isEqualByComparingTo("300.00");
        assertThat(sale.getChangeAmount()).isEqualByComparingTo("50.00");
    }

    @Test
    void report_matches_sales() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("250.00"))
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("TARJETA")
                .cardAuthNumber("123456")
                .cardLast4("1234")
                .cardBrand("VISA")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        LocalDate today = LocalDate.now();
        KioskPosReportsResponse report = kioskPosService.getCurrentKioskReport(today, today, kioskA.getId());

        assertThat(report.getSalesCount()).isEqualTo(2);
        assertThat(report.getTotalItems()).isEqualByComparingTo("2");
        assertThat(report.getTotalAmount()).isEqualByComparingTo("500.00");
        assertThat(report.getAverageTicket()).isEqualByComparingTo("250.00");
    }

    @Test
    void encargada_cannot_access_other_kiosk() {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.getCurrentContext(kioskB.getId(), null, null, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("No tienes acceso");
    }

    @Test
    void findAvailabilityInKiosks_scoped_to_assigned_kiosk() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        var availability = kioskPosService.findAvailabilityInKiosks(
                wallet.getId(), negro.getId(), true, kioskA.getId());

        assertThat(availability).hasSize(1);
        assertThat(availability.get(0).getKioskId()).isEqualTo(kioskA.getId());
    }

    @Test
    void encargada_cannot_query_promotions_for_other_kiosk() {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.getPromotions(true, kioskB.getId()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("No tienes acceso");
    }

    @Test
    void admin_can_create_promotion() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        var created = kioskPosService.createPromotion(KioskPromotionRequest.builder()
                .name("Promo test")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("5"))
                .active(true)
                .build());

        assertThat(created.getName()).isEqualTo("Promo test");
    }

    @Test
    void pendingDeposit_applies_to_test_sale_cash() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .cashAmount(new BigDecimal("100.00"))
                .testSale(true)
                .build();

        assertThat(KioskPosService.isPendingDeposit(sale)).isTrue();
        assertThat(KioskPosService.pendingDepositCashAmount(sale)).isEqualByComparingTo("100.00");
    }

    @Test
    void pendingDeposit_applies_to_mixto_with_cash() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("MIXTO")
                .totalAmount(new BigDecimal("150.00"))
                .cashAmount(new BigDecimal("50.00"))
                .cardAmount(new BigDecimal("100.00"))
                .testSale(true)
                .build();

        assertThat(KioskPosService.isPendingDeposit(sale)).isTrue();
        assertThat(KioskPosService.pendingDepositCashAmount(sale)).isEqualByComparingTo("50.00");
    }

    @Test
    void pendingDeposit_does_not_apply_to_card_only() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("TARJETA")
                .totalAmount(new BigDecimal("100.00"))
                .cardAmount(new BigDecimal("100.00"))
                .build();

        assertThat(KioskPosService.isPendingDeposit(sale)).isFalse();
    }

    @Test
    void resolveCashAmountForDeposit_cashSaleUsesTotalNotAmountReceived() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .amountReceived(new BigDecimal("500.00"))
                .cashAmount(new BigDecimal("500.00"))
                .build();

        assertThat(KioskPosService.resolveCashAmountForDeposit(sale)).isEqualByComparingTo("100.00");
    }

    @Test
    void resolveCardAmountForReport_ignoresCardAmountOnCashSale() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .cardAmount(new BigDecimal("50.00"))
                .build();

        assertThat(KioskPosService.resolveCardAmountForReport(sale)).isEqualByComparingTo("0");
    }

    @Test
    void mainSheetPaymentParts_mixtoSumEqualsTotal() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .paymentMethod("MIXTO")
                .totalAmount(new BigDecimal("200.00"))
                .cashAmount(new BigDecimal("80.00"))
                .cardAmount(new BigDecimal("120.00"))
                .depositSlipNumber("DEP-1")
                .build();

        BigDecimal card = KioskPosService.resolveCardAmountForReport(sale);
        BigDecimal cash = KioskPosService.resolveCashAmountForDeposit(sale);
        assertThat(card).isEqualByComparingTo("120.00");
        assertThat(cash).isEqualByComparingTo("80.00");
        assertThat(card.add(cash)).isEqualByComparingTo("200.00");
    }

    @Test
    void resolveReportSaleAmount_cardUsesCardPartNotFullTotalForMixto() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .paymentMethod("MIXTO")
                .totalAmount(new BigDecimal("200.00"))
                .cashAmount(new BigDecimal("80.00"))
                .cardAmount(new BigDecimal("120.00"))
                .build();

        assertThat(KioskPosService.resolveReportSaleAmount(sale, "CARD"))
                .isEqualByComparingTo("120.00");
        assertThat(KioskPosService.resolveReportSaleAmount(sale, null))
                .isEqualByComparingTo("200.00");
    }

    @Test
    void resolveNetDepositAmount_subtractsLinkedDisbursementsFromCashSale() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("500.00"))
                .build();

        assertThat(KioskPosService.resolveNetDepositAmount(sale, new BigDecimal("50.00")))
                .isEqualByComparingTo("450.00");
        assertThat(KioskPosService.pendingDepositCashAmount(sale, new BigDecimal("50.00")))
                .isEqualByComparingTo("450.00");
        assertThat(KioskPosService.isPendingDeposit(sale, new BigDecimal("50.00"))).isTrue();
    }

    @Test
    void resolveNetDepositAmount_zeroWhenFullyDisbursed() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("500.00"))
                .build();

        assertThat(KioskPosService.resolveNetDepositAmount(sale, new BigDecimal("500.00")))
                .isEqualByComparingTo("0.00");
        assertThat(KioskPosService.isPendingDeposit(sale, new BigDecimal("500.00"))).isFalse();
    }

    @Test
    void pendingDeposit_withoutDisbursements_usesGrossCashAmount() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .build();

        assertThat(KioskPosService.pendingDepositCashAmount(sale)).isEqualByComparingTo("100.00");
        assertThat(KioskPosService.isPendingDeposit(sale)).isTrue();
    }

    @Test
    void resolveNetDepositAmount_mixtoUsesCashPartOnly() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("MIXTO")
                .totalAmount(new BigDecimal("150.00"))
                .cashAmount(new BigDecimal("50.00"))
                .cardAmount(new BigDecimal("100.00"))
                .build();

        assertThat(KioskPosService.resolveNetDepositAmount(sale, new BigDecimal("10.00")))
                .isEqualByComparingTo("40.00");
    }

    private void seedInventory(Long productId, int quantity) {
        inventoryRepository.save(ProductInventoryLocation.builder()
                .productId(productId)
                .locationId(kioskA.getId())
                .colorId(negro.getId())
                .quantity(new BigDecimal(quantity))
                .build());

        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskA.getId())
                .productId(productId)
                .colorId(negro.getId())
                .currentStock(quantity)
                .build());
    }

    @Test
    void resolveCardAmountForReport_splitTwoCardsSumsBothParts() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .paymentMethod("TARJETA")
                .totalAmount(new BigDecimal("300.00"))
                .cardAmount(new BigDecimal("180.00"))
                .card2Amount(new BigDecimal("120.00"))
                .build();

        assertThat(KioskPosService.hasSplitCardPayment(sale)).isTrue();
        assertThat(KioskPosService.resolveCardAmountForReport(sale)).isEqualByComparingTo("300.00");
    }

    @Test
    void resolveCardAmountForReport_singleCardTarjetaUsesTotalWhenCardAmountMissing() {
        KioskSaleEntity sale = KioskSaleEntity.builder()
                .paymentMethod("TARJETA")
                .totalAmount(new BigDecimal("250.00"))
                .cardAuthNumber("AUTH-1")
                .cardLast4("1234")
                .build();

        assertThat(KioskPosService.hasSplitCardPayment(sale)).isFalse();
        assertThat(KioskPosService.resolveCardAmountForReport(sale)).isEqualByComparingTo("250.00");
    }

    @Test
    void resolveCardBrandForReport_usesSecondCardBrandWhenProvided() {
        assertThat(KioskPosService.resolveCardBrandForReport("AMEX", "VISA")).isEqualTo("AMEX");
        assertThat(KioskPosService.resolveCardBrandForReport("MASTER", "VISA")).isEqualTo("MC");
    }

    @Test
    void getBankDeposits_filtersBySaleDate_notDepositRecordedAt() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        LocalDate saleDay = LocalDate.of(2026, 8, 5);

        KioskPosSaleResponse created = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("300.00"))
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        KioskSaleEntity sale = saleRepository.findById(created.getId()).orElseThrow();
        sale.setSaleDate(saleDay);
        sale.setSoldAt(saleDay.atTime(10, 15));
        saleRepository.save(sale);

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        kioskPosService.registerDepositSlip(
                created.getId(),
                kioskA.getId(),
                KioskPosDepositSlipUpdateRequest.builder()
                        .depositSlipNumber("BI-9988")
                        .depositBank("INDUSTRIAL")
                        .build());

        // Boleta registrada al día siguiente (caso típico que vaciaba el reporte viejo).
        sale = saleRepository.findById(created.getId()).orElseThrow();
        sale.setDepositRecordedAt(saleDay.plusDays(1).atTime(9, 0));
        saleRepository.saveAndFlush(sale);

        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
        KioskBankDepositReportResponse report = kioskPosService.getBankDeposits(
                saleDay, saleDay, kioskA.getId());

        assertThat(report.getRows()).hasSize(1);
        assertThat(report.getRows().get(0).getDocumentNumber()).isEqualTo("BI-9988");
        assertThat(report.getRows().get(0).getBankName()).containsIgnoringCase("Industrial");
        assertThat(report.getRows().get(0).getAmount()).isEqualByComparingTo(created.getTotalAmount());

        // El día de registro de boleta no debe ser el criterio del rango de ventas.
        KioskBankDepositReportResponse onlyRecordDay = kioskPosService.getBankDeposits(
                saleDay.plusDays(1), saleDay.plusDays(1), kioskA.getId());
        assertThat(onlyRecordDay.getRows()).isEmpty();
    }

    @Test
    void qualifiesForBankDepositReport_acceptsIndustrialAndGtBanks() {
        KioskSaleEntity industrial = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .depositSlipNumber("X-1")
                .depositBank("INDUSTRIAL")
                .build();
        KioskSaleEntity gt = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .depositSlipNumber("X-2")
                .depositBank("GT_CONTINENTAL")
                .build();
        KioskSaleEntity withoutSlip = KioskSaleEntity.builder()
                .status("COMPLETED")
                .paymentMethod("EFECTIVO")
                .totalAmount(new BigDecimal("100.00"))
                .build();

        assertThat(KioskPosService.qualifiesForBankDepositReport(industrial)).isTrue();
        assertThat(KioskPosService.qualifiesForBankDepositReport(gt)).isTrue();
        assertThat(KioskPosService.qualifiesForBankDepositReport(withoutSlip)).isFalse();
    }

    @Test
    void normalizeDepositBankCode_recognizesBanrural() {
        assertThat(KioskPosService.normalizeDepositBankCode("BANRURAL")).isEqualTo("BANRURAL");
        assertThat(KioskPosService.normalizeDepositBankCode("Banrural")).isEqualTo("BANRURAL");
        assertThat(KioskPosService.normalizeDepositBankCode("Banco Industrial")).isEqualTo("INDUSTRIAL");
        assertThat(KioskPosService.normalizeDepositBankCode("otro")).isNull();
    }

    @Test
    void createSale_appliesCinchoSizeSurcharge() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        ProductEntity cincho = productRepository.save(ProductEntity.builder()
                .code("FOSS-3")
                .name("CINCHO JOAQUIN")
                .salePrice(new BigDecimal("250.00"))
                .cinchoType("CASUAL")
                .categoryId(billeterasCategory.getId())
                .build());

        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskA.getId())
                .productId(cincho.getId())
                .colorId(negro.getId())
                .currentStock(3)
                .sizesData("{\"42\":1,\"48\":1,\"50\":1}")
                .build());

        KioskPosSaleResponse sale48 = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .chargeWithoutDiscount(true)
                .items(List.of(KioskPosSaleRequest.ItemRequest.builder()
                        .productId(cincho.getId())
                        .colorId(negro.getId())
                        .size("48")
                        .quantity(BigDecimal.ONE)
                        .build()))
                .build());
        assertThat(sale48.getItems()).hasSize(1);
        assertThat(sale48.getItems().get(0).getUnitPrice()).isEqualByComparingTo("300.00");
        assertThat(sale48.getTotalAmount()).isEqualByComparingTo("300.00");

        KioskPosSaleResponse sale50 = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .chargeWithoutDiscount(true)
                .items(List.of(KioskPosSaleRequest.ItemRequest.builder()
                        .productId(cincho.getId())
                        .colorId(negro.getId())
                        .size("50")
                        .quantity(BigDecimal.ONE)
                        .build()))
                .build());
        assertThat(sale50.getItems()).hasSize(1);
        assertThat(sale50.getItems().get(0).getUnitPrice()).isEqualByComparingTo("350.00");
        assertThat(sale50.getTotalAmount()).isEqualByComparingTo("350.00");

        KioskPosSaleResponse sale42 = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .chargeWithoutDiscount(true)
                .items(List.of(KioskPosSaleRequest.ItemRequest.builder()
                        .productId(cincho.getId())
                        .colorId(negro.getId())
                        .size("42")
                        .quantity(BigDecimal.ONE)
                        .build()))
                .build());
        assertThat(sale42.getItems().get(0).getUnitPrice()).isEqualByComparingTo("250.00");
    }

    @Test
    void createSale_entrecuerosRequiresShippingSheetAndUsesItAsInternalNumber() throws Exception {
        kioskA.setPosMode("ENTRECUEROS");
        kioskA = locationRepository.save(kioskA);
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .requestInvoice(false)
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("hoja de envío");

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .requestInvoice(false)
                .shippingSheetNumber(" 1842 ")
                .items(List.of(item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getShippingSheetNumber()).isEqualTo("1842");
        assertThat(sale.getInternalNumber()).isEqualTo("1842");
        assertThat(sale.getFelStatus()).isEqualTo("SKIPPED");
        assertThat(saleRepository.findById(sale.getId()).orElseThrow().getShippingSheetNumber())
                .isEqualTo("1842");
    }

    @Test
    void entrecueros_sale_rejectsPackagingAloneAndPersistsNothing() {
        enableEntrecuerosKiosk();
        ProductEntity packaging = savePackaging("SUM-EC-SOLO", "Bolsa Entrecueros", "12.00");
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertEntrecuerosSaleRejected(
                List.of(item(packaging.getId(), negro.getId(), BigDecimal.ONE)),
                "Bolsa Entrecueros",
                packaging.getId());
    }

    @Test
    void entrecueros_sale_rejectsMixedCasualAndPackaging() {
        enableEntrecuerosKiosk();
        ProductEntity casual = saveCasual("FOSS-CAS-6", "Cincho Casual");
        ProductEntity packaging = savePackaging("SUM-EC-MIX", "Caja Empaque", "5.00");
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertEntrecuerosSaleRejected(
                List.of(
                        item(casual.getId(), negro.getId(), new BigDecimal("6")),
                        item(packaging.getId(), negro.getId(), new BigDecimal("2"))),
                "Caja Empaque",
                packaging.getId());
        assertThat(currentStock(casual.getId())).isEqualTo(10);
    }

    @Test
    void entrecueros_sale_rejectsMixedPackagingWalletAndCasual() {
        enableEntrecuerosKiosk();
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);
        ProductEntity packaging = savePackaging("SUM-EC-MIX2", "Bolsa Mixta", "4.00");
        ProductEntity casual = saveCasual("FOSS-CAS-2", "Cincho Casual Mixto");
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertEntrecuerosSaleRejected(
                List.of(
                        item(packaging.getId(), negro.getId(), new BigDecimal("6")),
                        item(wallet.getId(), negro.getId(), BigDecimal.ONE),
                        item(casual.getId(), negro.getId(), new BigDecimal("2"))),
                "Bolsa Mixta",
                packaging.getId());
        assertThat(currentStock(wallet.getId())).isEqualTo(5);
        assertThat(currentStock(casual.getId())).isEqualTo(10);
    }

    @Test
    void entrecueros_estimate_rejectsPackaging() throws Exception {
        enableEntrecuerosKiosk();
        ProductEntity packaging = savePackaging("SUM-EC-EST", "Empaque Cotizacion", "9.00");
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.estimatePromotionDiscount(estimateRequest(List.of(
                estimateItem(packaging.getId(), BigDecimal.ONE)))))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Entrecueros no vende empaque: Empaque Cotizacion.");

        assertThatThrownBy(() -> kioskPosService.estimatePromotionDiscount(estimateRequest(List.of(
                estimateItem(wallet.getId(), new BigDecimal("6")),
                estimateItem(packaging.getId(), new BigDecimal("2"))))))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Entrecueros no vende empaque: Empaque Cotizacion.");
        assertThat(saleRepository.count()).isZero();
    }

    @Test
    void entrecueros_catalog_excludesPackaging() throws Exception {
        enableEntrecuerosKiosk();
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);
        ProductEntity inStock = savePackaging("SUM-EC-STK", "Bolsa en stock", "3.00");
        productRepository.save(ProductEntity.builder()
                .code("SUM-EC-CAT")
                .name("Bolsa sin stock")
                .salePrice(new BigDecimal("3.00"))
                .entrecuerosEnabled(true)
                .build());
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosContextResponse context = kioskPosService.getCurrentContext(kioskA.getId(), null, null, null);

        assertThat(context.getPosMode()).isEqualTo("ENTRECUEROS");
        assertThat(context.getInventory())
                .extracting(KioskPosContextResponse.InventoryItem::getProductCode)
                .contains("BILL-001")
                .doesNotContain("SUM-EC-STK", "SUM-EC-CAT");
        assertThat(currentStock(inStock.getId())).isEqualTo(20);
    }

    @Test
    void kiosk_catalogIncludesPackaging_andSaleChargesFullPrice() throws Exception {
        ProductEntity catalogOnly = productRepository.save(ProductEntity.builder()
                .code("SUM-POS-CAT")
                .name("Bolsa catalogo")
                .salePrice(new BigDecimal("8.00"))
                .discountedPrice(new BigDecimal("1.00"))
                .build());
        ProductEntity packaging = productRepository.save(ProductEntity.builder()
                .code("SUM-POS-STK")
                .name("Bolsa vendible")
                .salePrice(new BigDecimal("8.00"))
                .discountedPrice(new BigDecimal("1.00"))
                .build());
        seedInventory(packaging.getId(), 5);
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPosContextResponse context = kioskPosService.getCurrentContext(kioskA.getId(), null, null, null);
        assertThat(context.getInventory())
                .extracting(KioskPosContextResponse.InventoryItem::getProductCode)
                .contains("SUM-POS-CAT", "SUM-POS-STK", "BILL-001");
        assertThat(context.getInventory())
                .filteredOn(item -> "SUM-POS-CAT".equals(item.getProductCode()))
                .singleElement()
                .extracting(KioskPosContextResponse.InventoryItem::getSuggestedUnitPrice)
                .isEqualTo(new BigDecimal("8.00"));
        assertThat(catalogOnly.getId()).isNotNull();

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("20.00"))
                .items(List.of(item(packaging.getId(), negro.getId(), new BigDecimal("2"))))
                .build());

        assertThat(sale.getItems()).hasSize(1);
        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("8.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("16.00");
        assertThat(currentStock(packaging.getId())).isEqualTo(3);
    }

    @Test
    void entrecueros_restoreAndExchange_rejectPackagingBeforeSave() {
        enableEntrecuerosKiosk();
        ProductEntity packaging = savePackaging("SUM-EC-REST", "Empaque Restaurado", "6.00");
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        assertThatThrownBy(() -> kioskPosService.restoreSale(KioskPosSaleRestoreRequest.builder()
                .saleNumber("POS-20261009-0099")
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("20.00"))
                .createTaxInvoiceDraft(false)
                .items(List.of(KioskPosSaleRestoreRequest.RestoreItemRequest.builder()
                        .productId(packaging.getId())
                        .colorId(negro.getId())
                        .quantity(BigDecimal.ONE)
                        .unitPrice(new BigDecimal("6.00"))
                        .build()))
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Entrecueros no vende empaque: Empaque Restaurado.");

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        assertThatThrownBy(() -> kioskPosService.createExchangeSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("20.00"))
                .exchangeCreditAmount(new BigDecimal("6.00"))
                .shippingSheetNumber("1842")
                .items(List.of(item(packaging.getId(), negro.getId(), BigDecimal.ONE)))
                .build(), "CAM-EC-1"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Entrecueros no vende empaque: Empaque Restaurado.");

        assertThat(saleRepository.count()).isZero();
        assertThat(currentStock(packaging.getId())).isEqualTo(20);
    }

    private void enableEntrecuerosKiosk() {
        kioskA.setPosMode("ENTRECUEROS");
        kioskA = locationRepository.save(kioskA);
    }

    private ProductEntity savePackaging(String code, String name, String salePrice) {
        ProductEntity packaging = productRepository.save(ProductEntity.builder()
                .code(code)
                .name(name)
                .salePrice(new BigDecimal(salePrice))
                .entrecuerosEnabled(true)
                .build());
        seedInventory(packaging.getId(), 20);
        return packaging;
    }

    private ProductEntity saveCasual(String code, String name) {
        ProductEntity casual = productRepository.save(ProductEntity.builder()
                .code(code)
                .name(name)
                .cinchoType("CASUAL")
                .salePrice(new BigDecimal("100.00"))
                .entrecuerosEnabled(true)
                .entrecuerosPriceUnit(new BigDecimal("100.00"))
                .build());
        seedInventory(casual.getId(), 10);
        return casual;
    }

    private void assertEntrecuerosSaleRejected(
            List<KioskPosSaleRequest.ItemRequest> items,
            String packagingName,
            Long packagingProductId
    ) {
        long salesBefore = saleRepository.count();
        int stockBefore = currentStock(packagingProductId);
        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("5000.00"))
                .shippingSheetNumber("1842")
                .items(items)
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Entrecueros no vende empaque: " + packagingName + ".");
        assertThat(saleRepository.count()).isEqualTo(salesBefore);
        assertThat(currentStock(packagingProductId)).isEqualTo(stockBefore);
    }

    private KioskPosPromotionEstimateRequest estimateRequest(
            List<KioskPosPromotionEstimateRequest.ItemRequest> items
    ) {
        return KioskPosPromotionEstimateRequest.builder()
                .kioskLocationId(kioskA.getId())
                .items(items)
                .build();
    }

    private static KioskPosPromotionEstimateRequest.ItemRequest estimateItem(Long productId, BigDecimal qty) {
        return KioskPosPromotionEstimateRequest.ItemRequest.builder()
                .productId(productId)
                .quantity(qty)
                .build();
    }

    private int currentStock(Long productId) {
        return kioscoStockRepository
                .findByLocationIdAndProductIdAndColorId(kioskA.getId(), productId, negro.getId())
                .map(row -> row.getCurrentStock() != null ? row.getCurrentStock() : 0)
                .orElse(0);
    }

    private KioskPosExtraRequestResponse requestExtra(BigDecimal qty, String extra) throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        return extraRequestService.create(KioskPosExtraRequestCreateRequest.builder()
                .kioskLocationId(kioskA.getId())
                .productId(wallet.getId())
                .colorId(negro.getId())
                .quantity(qty)
                .description("Hebilla grabada")
                .extraAmount(new BigDecimal(extra))
                .catalogUnitPrice(new BigDecimal("250.00"))
                .build());
    }

    @Test
    void createSale_withApprovedExtra_chargesExtraWithoutDiscountAndConsumesRequest() throws Exception {
        KioskPosExtraRequestResponse request = requestExtra(new BigDecimal("2"), "15.00");
        assertThat(request.getStatus()).isEqualTo("PENDING");
        assertThat(request.getExtraTotal()).isEqualByComparingTo("30.00");

        KioskPromotionEntity percentPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("10%")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("10"))
                .active(true)
                .build());
        KioskPosSaleRequest.ItemRequest withExtra = item(wallet.getId(), negro.getId(), new BigDecimal("2"));
        withExtra.setExtraRequestId(request.getId());
        KioskPosSaleRequest sale = KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("1000.00"))
                .promotionId(percentPromo.getId())
                .items(List.of(withExtra, item(wallet.getId(), negro.getId(), BigDecimal.ONE)))
                .build();

        // Sin autorizar no se puede cobrar.
        assertThatThrownBy(() -> kioskPosService.createSale(sale))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("no está autorizado");

        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
        assertThat(extraRequestService.authorize(request.getId()).getStatus()).isEqualTo("APPROVED");

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        KioskPosSaleResponse saved = kioskPosService.createSale(sale);

        // 3 piezas × 250 + extra 2 × 15 = 780; el 10% solo sobre la base (750 → 75).
        assertThat(saved.getSubtotal()).isEqualByComparingTo("780.00");
        assertThat(saved.getDiscountAmount()).isEqualByComparingTo("75.00");
        assertThat(saved.getTotalAmount()).isEqualByComparingTo("705.00");
        KioskPosSaleResponse.Item extraLine = saved.getItems().stream()
                .filter(i -> i.getExtraRequestId() != null).findFirst().orElseThrow();
        assertThat(extraLine.getUnitPrice()).isEqualByComparingTo("265.00");
        assertThat(extraLine.getExtraAmount()).isEqualByComparingTo("15.00");
        assertThat(extraLine.getExtraDescription()).isEqualTo("Hebilla grabada");

        // La solicitud queda usada y no se puede reutilizar.
        assertThat(extraRequestService.listForKiosk(kioskA.getId())).isEmpty();
        KioskPosSaleRequest reuse = KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("1000.00"))
                .items(List.of(withExtra))
                .build();
        assertThatThrownBy(() -> kioskPosService.createSale(reuse))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("ya se usó");
    }

    @Test
    void createSale_extraLineMustMatchRequestedQuantity() throws Exception {
        KioskPosExtraRequestResponse request = requestExtra(new BigDecimal("2"), "15.00");
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
        extraRequestService.authorize(request.getId());

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        KioskPosSaleRequest.ItemRequest wrongQty = item(wallet.getId(), negro.getId(), new BigDecimal("1"));
        wrongQty.setExtraRequestId(request.getId());
        assertThatThrownBy(() -> kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("1000.00"))
                .items(List.of(wrongQty))
                .build()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("no corresponde");
    }

    @Test
    void rejectedExtraRequest_blocksSaleAndShowsReason() throws Exception {
        KioskPosExtraRequestResponse request = requestExtra(BigDecimal.ONE, "20.00");
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
        var rejected = extraRequestService.reject(
                request.getId(),
                new com.fossiles.fossilescorebackend.application.dto.request.KioskExchangeRejectRequest("No aplica"));
        assertThat(rejected.getStatus()).isEqualTo("REJECTED");

        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        assertThat(extraRequestService.listForKiosk(kioskA.getId()))
                .singleElement()
                .satisfies(row -> assertThat(row.getRejectionReason()).isEqualTo("No aplica"));
        // La encargada no puede autorizar sus propias solicitudes.
        assertThatThrownBy(() -> extraRequestService.authorize(request.getId()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void heldCart_roundTripsAndIsRemovedOnResume() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        var held = heldCartService.hold(KioskPosHeldCartRequest.builder()
                .kioskLocationId(kioskA.getId())
                .label("Cliente gorra")
                .cartJson("{\"cart\":[{\"key\":\"1\"}]}")
                .build());
        assertThat(heldCartService.list(kioskA.getId())).hasSize(1);

        var resumed = heldCartService.resume(held.getId());
        assertThat(resumed.getCartJson()).contains("\"key\":\"1\"");
        assertThat(heldCartService.list(kioskA.getId())).isEmpty();
        assertThatThrownBy(() -> heldCartService.resume(held.getId())).isInstanceOf(BusinessException.class);
    }

    private static final String PRICE_EDIT_DENIED =
            "Solo el kiosko Miraflores (A15) o administración pueden editar precios de venta.";

    @Test
    void editedPrice_a15AcceptsLowerFinalPriceWithoutDiscount() throws Exception {
        UserEntity seller = saveSeller("a15.pos");
        LocationEntity a15 = saveKiosk("A15", "Kiosko Zona 15", seller);
        seedInventoryAt(a15.getId(), wallet.getId(), 5);
        openSession(seller, a15.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(cashSale(a15.getId(), new BigDecimal("180.00"), List.of(
                pricedItem(wallet.getId(), new BigDecimal("180.00"), true, BigDecimal.ONE))));

        assertThat(sale.getItems()).hasSize(1);
        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("180.00");
        assertThat(sale.getItems().get(0).getLineTotal()).isEqualByComparingTo("180.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("180.00");
        assertFelIdentity(sale.getId());
        assertThat(felItem(sale.getId(), "Billetera Clasica").unit()).isEqualByComparingTo("180.00");
        assertThat(felItem(sale.getId(), "Billetera Clasica").discount()).isEqualByComparingTo("0.00");
    }

    @Test
    void editedPrice_adminAtOtherKioskAcceptsLowerPriceAsFinal() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(cashSale(kioskA.getId(), new BigDecimal("190.00"), List.of(
                pricedItem(wallet.getId(), new BigDecimal("190.00"), null, BigDecimal.ONE))));

        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("190.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("190.00");
    }

    @Test
    void editedPrice_kioskNamedMirafloresAcceptsLowerPrice() throws Exception {
        UserEntity seller = saveSeller("miraflores.pos");
        LocationEntity kiosk = saveKiosk("B20", "Sucursal Miraflores", seller);
        seedInventoryAt(kiosk.getId(), wallet.getId(), 5);
        openSession(seller, kiosk.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(cashSale(kiosk.getId(), new BigDecimal("150.00"), List.of(
                pricedItem(wallet.getId(), new BigDecimal("150.00"), true, BigDecimal.ONE))));

        assertThat(sale.getKioskCode()).isEqualTo("B20");
        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("150.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("150.00");
    }

    @Test
    void editedPrice_unauthorizedKioskRejectsUnitPrice() {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        assertThatThrownBy(() -> kioskPosService.createSale(cashSale(kioskA.getId(), new BigDecimal("100.00"), List.of(
                pricedItem(wallet.getId(), new BigDecimal("100.00"), false, BigDecimal.ONE)))))
                .isInstanceOf(BusinessException.class)
                .hasMessage(PRICE_EDIT_DENIED);
    }

    @Test
    void editedPrice_priceFinalFalseDiscountsTheEditedBase() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
        ProductEntity bag = productRepository.save(ProductEntity.builder()
                .code("BOL-EDIT")
                .name("Bolso Lista")
                .salePrice(new BigDecimal("100.00"))
                .build());
        seedInventory(bag.getId(), 5);

        KioskPosSaleRequest.ItemRequest edited = pricedItem(wallet.getId(), new BigDecimal("200.00"), false, BigDecimal.ONE);
        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("270.00"))
                .manualDiscountPercent(new BigDecimal("10"))
                .items(List.of(edited, item(bag.getId(), negro.getId(), BigDecimal.ONE)))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("300.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("30.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("270.00");
        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("200.00");
        assertThat(sale.getItems().get(0).getLineTotal()).isEqualByComparingTo("200.00");
        assertFelIdentity(sale.getId());
        FelLine editedLine = felItem(sale.getId(), "Billetera Clasica");
        assertThat(editedLine.unit()).isEqualByComparingTo("200.00");
        assertThat(editedLine.discount()).isEqualByComparingTo("20.00");
        assertThat(editedLine.total()).isEqualByComparingTo("180.00");
        FelLine catalogLine = felItem(sale.getId(), "Bolso Lista");
        assertThat(catalogLine.discount()).isEqualByComparingTo("0.00");
        assertThat(catalogLine.total()).isEqualByComparingTo("90.00");
    }

    @Test
    void editedPrice_priceFinalFalseAppliesDiscountOnAwkwardQuantity() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());

        KioskPosSaleResponse sale = kioskPosService.createSale(KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("89.99"))
                .manualDiscountPercent(new BigDecimal("10"))
                .items(List.of(pricedItem(wallet.getId(), new BigDecimal("33.33"), false, new BigDecimal("3"))))
                .build());

        assertThat(sale.getSubtotal()).isEqualByComparingTo("99.99");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("10.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("89.99");
        assertThat(sale.getItems().get(0).getUnitPrice()).isEqualByComparingTo("33.33");
        assertThat(sale.getItems().get(0).getLineTotal()).isEqualByComparingTo("99.99");
        assertFelIdentity(sale.getId());
        FelLine line = felItem(sale.getId(), "Billetera Clasica");
        assertThat(line.unit()).isEqualByComparingTo("33.33");
        assertThat(line.discount()).isEqualByComparingTo("10.00");
        assertThat(line.total()).isEqualByComparingTo("89.99");
    }

    @Test
    void editedPrice_entrecuerosAdminUsesEditedPriceWithoutMovingOtherTiers() throws Exception {
        enableEntrecuerosKiosk();
        when(securityUtil.getCurrentUserId()).thenReturn(admin.getId());
        ProductEntity bundle = saveSyntheticWallet("B-1", "Billetera Uno");
        ProductEntity other = saveSyntheticWallet("B-10", "Billetera Megan");

        KioskPosSaleResponse bundled = kioskPosService.createSale(entrecuerosSale(List.of(
                syntheticItem(bundle.getId(), new BigDecimal("3"), null, null))));
        assertThat(bundled.getItems().get(0).getUnitPrice()).isEqualByComparingTo("43.33");
        assertThat(bundled.getItems().get(0).getLineTotal()).isEqualByComparingTo("130.00");
        assertThat(bundled.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(felItem(bundled.getId(), "Billetera Uno").bundleAdjusted()).isTrue();

        KioskPosSaleRequest.ItemRequest edited = syntheticItem(
                bundle.getId(), new BigDecimal("3"), new BigDecimal("25.00"), false);
        KioskPosSaleResponse sale = kioskPosService.createSale(entrecuerosSale(List.of(
                syntheticItem(other.getId(), BigDecimal.ONE, null, null),
                edited)));

        KioskPosSaleResponse.Item otherLine = lineByCode(sale, "B-10");
        KioskPosSaleResponse.Item editedLine = lineByCode(sale, "B-1");
        assertThat(otherLine.getUnitPrice()).isEqualByComparingTo("40.00");
        assertThat(otherLine.getLineTotal()).isEqualByComparingTo("40.00");
        assertThat(editedLine.getUnitPrice()).isEqualByComparingTo("25.00");
        assertThat(editedLine.getLineTotal()).isEqualByComparingTo("75.00");
        assertThat(sale.getDiscountAmount()).isEqualByComparingTo("0.00");
        assertThat(sale.getTotalAmount()).isEqualByComparingTo("115.00");
        assertFelIdentity(sale.getId());
        assertThat(felItem(sale.getId(), "Billetera Uno").unit()).isEqualByComparingTo("25.00");
        assertThat(felItem(sale.getId(), "Billetera Uno").discount()).isEqualByComparingTo("0.00");
        assertThat(felItem(sale.getId(), "Billetera Megan").unit()).isEqualByComparingTo("40.00");
    }

    @Test
    void editedPrice_entrecuerosUnauthorizedUnitPriceIsRejected() {
        enableEntrecuerosKiosk();
        wallet.setEntrecuerosEnabled(true);
        wallet = productRepository.save(wallet);
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());
        long salesBefore = saleRepository.count();

        assertThatThrownBy(() -> kioskPosService.createSale(entrecuerosSale(List.of(
                pricedItem(wallet.getId(), new BigDecimal("20.00"), false, BigDecimal.ONE)))))
                .isInstanceOf(BusinessException.class)
                .hasMessage(PRICE_EDIT_DENIED);
        assertThat(saleRepository.count()).isEqualTo(salesBefore);
    }

    private KioskPosSaleResponse.Item lineByCode(KioskPosSaleResponse sale, String code) {
        return sale.getItems().stream()
                .filter(line -> code.equals(line.getProductCode()))
                .findFirst()
                .orElseThrow();
    }

    private ProductEntity saveSyntheticWallet(String code, String name) {
        ProductEntity product = productRepository.save(ProductEntity.builder()
                .code(code)
                .name(name)
                .salePrice(new BigDecimal("200.00"))
                .entrecuerosEnabled(true)
                .build());
        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(kioskA.getId())
                .productId(product.getId())
                .colorId(negro.getId())
                .hardwareCondition("SINTETICO")
                .currentStock(10)
                .build());
        return product;
    }

    private KioskPosSaleRequest entrecuerosSale(List<KioskPosSaleRequest.ItemRequest> items) {
        return KioskPosSaleRequest.builder()
                .kioskLocationId(kioskA.getId())
                .paymentMethod("EFECTIVO")
                .amountReceived(new BigDecimal("500.00"))
                .shippingSheetNumber("1842")
                .manualDiscountPercent(new BigDecimal("10"))
                .items(items)
                .build();
    }

    private KioskPosSaleRequest.ItemRequest syntheticItem(
            Long productId,
            BigDecimal quantity,
            BigDecimal unitPrice,
            Boolean priceFinal
    ) {
        return KioskPosSaleRequest.ItemRequest.builder()
                .productId(productId)
                .colorId(negro.getId())
                .hardwareCondition("SINTETICO")
                .quantity(quantity)
                .unitPrice(unitPrice)
                .priceFinal(priceFinal)
                .build();
    }

    private KioskPosSaleRequest cashSale(
            Long kioskId,
            BigDecimal amountReceived,
            List<KioskPosSaleRequest.ItemRequest> items
    ) {
        return KioskPosSaleRequest.builder()
                .kioskLocationId(kioskId)
                .paymentMethod("EFECTIVO")
                .amountReceived(amountReceived)
                .manualDiscountPercent(new BigDecimal("10"))
                .items(items)
                .build();
    }

    private KioskPosSaleRequest.ItemRequest pricedItem(
            Long productId,
            BigDecimal unitPrice,
            Boolean priceFinal,
            BigDecimal quantity
    ) {
        KioskPosSaleRequest.ItemRequest line = item(productId, negro.getId(), quantity);
        line.setUnitPrice(unitPrice);
        line.setPriceFinal(priceFinal);
        return line;
    }

    private UserEntity saveSeller(String username) {
        RoleEntity role = roleRepository.findByName("ENCARGADA").orElseThrow();
        return userRepository.save(UserEntity.builder()
                .username(username)
                .email(username + "@fossiles.test")
                .password("x")
                .status("ACTIVE")
                .roles(new HashSet<>(Set.of(role)))
                .build());
    }

    private LocationEntity saveKiosk(String code, String name, UserEntity encargado) {
        return locationRepository.save(LocationEntity.builder()
                .code(code)
                .name(name)
                .categoria("KIOSKO")
                .encargadoId(encargado.getId())
                .build());
    }

    private void seedInventoryAt(Long locationId, Long productId, int quantity) {
        inventoryRepository.save(ProductInventoryLocation.builder()
                .productId(productId)
                .locationId(locationId)
                .colorId(negro.getId())
                .quantity(new BigDecimal(quantity))
                .build());
        kioscoStockRepository.save(KioscoStockEntity.builder()
                .locationId(locationId)
                .productId(productId)
                .colorId(negro.getId())
                .currentStock(quantity)
                .build());
    }

    private void openSession(UserEntity user, Long kioskId) throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(user.getId());
        kioskPosService.openCashSession(KioskCashSessionOpenRequest.builder()
                .kioskLocationId(kioskId)
                .build());
    }

    private void assertFelIdentity(Long saleId) {
        String xml = felXml(saleId);
        Matcher items = Pattern.compile("<dte:Item\\b.*?</dte:Item>", Pattern.DOTALL).matcher(xml);
        assertThat(items.find()).isTrue();
        do {
            FelLine line = felLine(items.group());
            assertThat(line.unit().multiply(line.quantity()).setScale(2, RoundingMode.HALF_UP).subtract(line.discount()))
                    .isEqualByComparingTo(line.total());
        } while (items.find());
    }

    private FelLine felItem(Long saleId, String descriptionPart) {
        String xml = felXml(saleId);
        Matcher items = Pattern.compile("<dte:Item\\b.*?</dte:Item>", Pattern.DOTALL).matcher(xml);
        while (items.find()) {
            String block = items.group();
            if (block.contains(descriptionPart)) {
                return felLine(block);
            }
        }
        throw new AssertionError("No FEL line contains " + descriptionPart);
    }

    private String felXml(Long saleId) {
        KioskSaleEntity sale = saleRepository.findById(saleId).orElseThrow();
        return felFactXmlBuilder.buildUnsignedXml(
                saleInvoiceMapper.fromSale(sale),
                felEmissionProperties.resolveCredentials(true));
    }

    private static FelLine felLine(String block) {
        return new FelLine(
                xmlAmount(block, "Cantidad"),
                xmlAmount(block, "PrecioUnitario"),
                xmlAmount(block, "Descuento"),
                xmlAmount(block, "Total"),
                block.contains("<dte:PrecioUnitario>43.34</dte:PrecioUnitario>"));
    }

    private static BigDecimal xmlAmount(String block, String tag) {
        Matcher matcher = Pattern.compile("<dte:" + tag + ">([^<]+)</dte:" + tag + ">").matcher(block);
        if (!matcher.find()) {
            throw new AssertionError("Missing " + tag + " in " + block);
        }
        return new BigDecimal(matcher.group(1));
    }

    @Test
    void getPromotions_resolves_user_assigned_kiosk_when_kioskLocationId_not_provided() throws Exception {
        when(securityUtil.getCurrentUserId()).thenReturn(encargada.getId());

        KioskPromotionEntity scopedPromo = promotionRepository.save(KioskPromotionEntity.builder()
                .name("BLACK FRIDAY RULES")
                .discountType("PERCENT")
                .discountValue(new BigDecimal("15"))
                .kioskLocationId(kioskA.getId())
                .active(true)
                .build());

        var promotions = kioskPosService.getPromotions(true, null);

        assertThat(promotions.stream()
                .anyMatch(p -> "BLACK FRIDAY RULES".equals(p.getName())))
                .isTrue();
    }

    private record FelLine(BigDecimal quantity, BigDecimal unit, BigDecimal discount, BigDecimal total,
                           boolean bundleAdjusted) {
    }

    private static KioskPosSaleRequest.ItemRequest item(Long productId, Long colorId, BigDecimal qty) {
        return KioskPosSaleRequest.ItemRequest.builder()
                .productId(productId)
                .colorId(colorId)
                .quantity(qty)
                .build();
    }
}
