package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.request.KioskMainSheetCertificationRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskCashExpenseRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskCashSessionCloseRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskCashSessionOpenRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskExchangeRejectRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskExchangeVoidRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosExtraRequestCreateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosHeldCartRequest;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosExtraRequestResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosHeldCartResponse;
import com.fossiles.fossilescorebackend.application.service.KioskPosExtraRequestService;
import com.fossiles.fossilescorebackend.application.service.KioskPosHeldCartService;
import com.fossiles.fossilescorebackend.application.dto.request.KioskExchangeCompleteRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskExchangePreviewRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskSimpleReturnRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosDepositSlipUpdateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosPromotionEstimateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosSaleInvoiceContactRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosSalePaymentUpdateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosSaleRestoreRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPosSaleRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskSaleVoidRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPromotionRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskPromotionSimulateRequest;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCashExpenseResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCashSessionResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCashSessionDailySummaryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCashCloseReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCashSessionHistoryItemResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskCustomerProfileResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskExchangeCompleteResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskExchangePreviewResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskExchangeSlipResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPendingDepositSummaryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosContextResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPromotionResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPromotionSimulateResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosManagerDashboardResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosPromotionEstimateResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskDisbursementReportRowResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskBankDepositReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskMainSheetReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskVoucherReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosReportsResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskPosSaleResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskSalesByProductColorReportResponse;
import com.fossiles.fossilescorebackend.application.dto.request.KioscoPhysicalCountItemUpsertRequest;
import com.fossiles.fossilescorebackend.application.dto.response.KioscoInternalCountSummaryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioscoPhysicalCountReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskProductAvailabilityResponse;
import com.fossiles.fossilescorebackend.application.dto.response.TaxpayerLookupResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.KioscoInternalCountService;
import com.fossiles.fossilescorebackend.application.service.KioskExchangeService;
import com.fossiles.fossilescorebackend.application.service.KioskPosService;
import com.fossiles.fossilescorebackend.application.service.KioskSalesByProductColorReportService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/kiosk-pos")
@RequiredArgsConstructor
public class KioskPosController {

    private final KioskPosService kioskPosService;
    private final KioskExchangeService kioskExchangeService;
    private final KioskPosExtraRequestService kioskPosExtraRequestService;
    private final KioskPosHeldCartService kioskPosHeldCartService;
    private final KioscoInternalCountService kioscoInternalCountService;
    private final KioskSalesByProductColorReportService kioskSalesByProductColorReportService;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaCustomerCodeService customerCodes;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaWarrantyClaimService warrantyClaims;

    @GetMapping("/context")
    public ResponseEntity<KioskPosContextResponse> getContext(
            @RequestParam(required = false) Long kioskLocationId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String colorName
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getCurrentContext(kioskLocationId, search, categoryId, colorName));
    }

    @PostMapping("/sales")
    public ResponseEntity<KioskPosSaleResponse> createSale(@Valid @RequestBody KioskPosSaleRequest request)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.createSale(request));
    }

    @GetMapping("/sales/pending-fel")
    public ResponseEntity<KioskPosSaleResponse> getOldestPendingFelSale(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException, ResourceNotFoundException {
        KioskPosSaleResponse pending = kioskPosService.getOldestPendingFelSale(kioskLocationId);
        return pending == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(pending);
    }

    @PostMapping("/sales/restore")
    public ResponseEntity<KioskPosSaleResponse> restoreSale(@Valid @RequestBody KioskPosSaleRestoreRequest request)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.restoreSale(request));
    }

    @GetMapping("/sales/{id}")
    public ResponseEntity<KioskPosSaleResponse> getSaleById(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.getSaleById(id, kioskLocationId));
    }

    @PostMapping("/sales/{id}/void")
    public ResponseEntity<KioskPosSaleResponse> voidSale(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId,
            @Valid @RequestBody KioskSaleVoidRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.voidSale(id, kioskLocationId, request));
    }

    @PatchMapping("/sales/{id}/payment")
    public ResponseEntity<KioskPosSaleResponse> updateSalePayment(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId,
            @RequestBody KioskPosSalePaymentUpdateRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.updateSalePayment(id, kioskLocationId, request));
    }

    @PatchMapping("/sales/{id}/invoice-contact")
    public ResponseEntity<KioskPosSaleResponse> updateSaleInvoiceContact(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId,
            @RequestBody KioskPosSaleInvoiceContactRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.updateSaleInvoiceContact(id, kioskLocationId, request));
    }

    @PutMapping("/sales/{id}/deposit-slip")
    public ResponseEntity<KioskPosSaleResponse> registerDepositSlip(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId,
            @Valid @RequestBody KioskPosDepositSlipUpdateRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.registerDepositSlip(id, kioskLocationId, request));
    }

    @GetMapping("/deposits/pending-summary")
    public ResponseEntity<KioskPendingDepositSummaryResponse> getPendingDepositSummary(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getPendingDepositSummary(kioskLocationId));
    }

    @GetMapping("/taxpayers/lookup")
    public ResponseEntity<TaxpayerLookupResponse> lookupTaxpayer(@RequestParam String taxId)
            throws BusinessException {
        return ResponseEntity.ok(kioskPosService.lookupTaxpayer(taxId));
    }

    @GetMapping("/customers/by-tax-id")
    public ResponseEntity<KioskCustomerProfileResponse> getCustomerByTaxId(@RequestParam String taxId)
            throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getCustomerByTaxId(taxId));
    }

    @GetMapping("/sales/my-kiosk")
    public ResponseEntity<List<KioskPosSaleResponse>> getMyKioskSales(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getCurrentKioskSales(startDate, endDate, kioskLocationId));
    }

    @GetMapping("/promotions")
    public ResponseEntity<List<KioskPromotionResponse>> getPromotions(
            @RequestParam(required = false) Boolean activeOnly,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getPromotions(activeOnly, kioskLocationId));
    }

    /** Promociones que ya terminaron, para facturar ventas atrasadas. Solo administradores. */
    @GetMapping("/promotions/past")
    public ResponseEntity<List<KioskPromotionResponse>> getPastPromotions(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getPastPromotions(kioskLocationId));
    }

    @PostMapping("/promotions/estimate")
    public ResponseEntity<KioskPosPromotionEstimateResponse> estimatePromotionDiscount(
            @Valid @RequestBody KioskPosPromotionEstimateRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.estimatePromotionDiscount(request));
    }

    /**
     * Garantía por código de cliente, celular o número de venta/factura (kiosco o Marketing). Muestra la venta, el estado
     * de la garantía y si el código aún sirve como descuento.
     */
    @GetMapping("/customer-codes/search")
    public ResponseEntity<java.util.List<java.util.Map<String, Object>>> searchCustomerCodes(@RequestParam String q) {
        return ResponseEntity.ok(customerCodes.search(q));
    }

    /** Registra el reclamo de una garantía (cualquier kiosco puede atender la de otro) y devuelve su historial. */
    @PostMapping("/customer-codes/{warrantyId}/claims")
    public ResponseEntity<java.util.List<java.util.Map<String, Object>>> registerWarrantyClaim(
            @PathVariable Long warrantyId, @RequestBody java.util.Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(warrantyClaims.register(warrantyId, body));
    }

    /**
     * Cliente que ya compró con ese celular: su código único y sus datos, para que el cobro se llene solo.
     * POST para que el celular no viaje en la URL.
     */
    @PostMapping("/customer-codes/by-phone")
    public ResponseEntity<java.util.Map<String, Object>> customerByPhone(@RequestBody java.util.Map<String, Object> body) {
        Object phone = body == null ? null : body.get("phone");
        return ResponseEntity.ok(customerCodes.customerByPhone(phone == null ? null : phone.toString()));
    }

    /** Reglas vigentes del descuento con código (para mostrarlas en el POS). */
    @GetMapping("/customer-codes/rules")
    public ResponseEntity<java.util.Map<String, Object>> customerCodeRules(
            @RequestParam(required = false) Long kioskLocationId) {
        return ResponseEntity.ok(kioskLocationId == null ? customerCodes.rules() : customerCodes.rules(kioskLocationId));
    }

    /** Simulador: calcula una promoción (guardada, borrador o sin guardar) sin vender nada. */
    @PostMapping("/promotions/simulate")
    public ResponseEntity<KioskPromotionSimulateResponse> simulatePromotion(
            @RequestBody KioskPromotionSimulateRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.simulatePromotion(request));
    }

    /** Aprueba la promoción: desde ahora el POS la usa (si está activa y en fechas). */
    @PostMapping("/promotions/{id}/approve")
    public ResponseEntity<KioskPromotionResponse> approvePromotion(@PathVariable Long id)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.approvePromotion(id));
    }

    /** Vuelve la promoción a borrador: el POS deja de usarla, el simulador sigue disponible. */
    @PostMapping("/promotions/{id}/draft")
    public ResponseEntity<KioskPromotionResponse> returnPromotionToDraft(@PathVariable Long id)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.returnPromotionToDraft(id));
    }

    @PostMapping("/promotions")
    public ResponseEntity<KioskPromotionResponse> createPromotion(@RequestBody KioskPromotionRequest request)
            throws BusinessException {
        return ResponseEntity.ok(kioskPosService.createPromotion(request));
    }

    @PutMapping("/promotions/{id}")
    public ResponseEntity<KioskPromotionResponse> updatePromotion(
            @PathVariable Long id,
            @RequestBody KioskPromotionRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.updatePromotion(id, request));
    }

    @DeleteMapping("/promotions/{id}")
    public ResponseEntity<Void> deletePromotion(@PathVariable Long id)
            throws BusinessException, ResourceNotFoundException {
        kioskPosService.deletePromotion(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/dashboard/manager")
    public ResponseEntity<KioskPosManagerDashboardResponse> getManagerDashboard(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getManagerDashboard(kioskLocationId));
    }

    @GetMapping("/reports/my-kiosk")
    public ResponseEntity<KioskPosReportsResponse> getMyKioskReport(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getCurrentKioskReport(startDate, endDate, kioskLocationId));
    }

    @GetMapping("/reports/general")
    public ResponseEntity<KioskPosReportsResponse> getGeneralReport(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) String paymentKind
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getGeneralReport(startDate, endDate, paymentKind));
    }

    @GetMapping("/reports/general/sales")
    public ResponseEntity<List<KioskPosSaleResponse>> getGeneralSalesDetail(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId,
            @RequestParam(required = false) String paymentKind
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getGeneralSalesDetail(startDate, endDate, kioskLocationId, paymentKind));
    }

    @GetMapping("/reports/sales-by-product-color")
    public ResponseEntity<KioskSalesByProductColorReportResponse> getSalesByProductColorReport(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId,
            @RequestParam(required = false, defaultValue = "true") boolean includeZeroSales
    ) throws BusinessException {
        return ResponseEntity.ok(kioskSalesByProductColorReportService.getReport(
                startDate, endDate, kioskLocationId, includeZeroSales));
    }

    @GetMapping("/reports/consolidated-sales")
    public ResponseEntity<List<KioskPosSaleResponse>> getConsolidatedSalesReport(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) List<Long> kioskLocationIds
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getConsolidatedSalesReport(startDate, endDate, kioskLocationIds));
    }

    @GetMapping("/reports/general/disbursements")
    public ResponseEntity<List<KioskDisbursementReportRowResponse>> getGeneralDisbursements(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getGeneralDisbursements(startDate, endDate, kioskLocationId));
    }

    @GetMapping("/reports/general/bank-deposits")
    public ResponseEntity<KioskBankDepositReportResponse> getBankDeposits(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getBankDeposits(startDate, endDate, kioskLocationId));
    }

    @GetMapping("/reports/general/vouchers")
    public ResponseEntity<KioskVoucherReportResponse> getVoucherReport(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getVoucherReport(startDate, endDate, kioskLocationId));
    }

    @GetMapping("/reports/main-sheet")
    public ResponseEntity<KioskMainSheetReportResponse> getMainSheetReport(
            @RequestParam Long physicalCountId
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.getMainSheetReport(physicalCountId));
    }

    @PostMapping("/reports/main-sheet/certify")
    public ResponseEntity<KioskMainSheetReportResponse> certifyMainSheetReport(
            @RequestParam Long physicalCountId,
            @Valid @RequestBody KioskMainSheetCertificationRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.certifyMainSheetReport(physicalCountId, request));
    }

    @GetMapping("/availability")
    public ResponseEntity<List<KioskProductAvailabilityResponse>> getAvailability(
            @RequestParam Long productId,
            @RequestParam(required = false) Long colorId,
            @RequestParam(defaultValue = "false") boolean includeCurrentKiosk,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(
                kioskPosService.findAvailabilityInKiosks(productId, colorId, includeCurrentKiosk, kioskLocationId)
        );
    }

    @GetMapping("/cash-session/current")
    public ResponseEntity<KioskCashSessionResponse> getCurrentCashSession(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        KioskCashSessionResponse session = kioskPosService.getCurrentCashSession(kioskLocationId);
        if (session == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(session);
    }

    @PostMapping("/cash-session/open")
    public ResponseEntity<KioskCashSessionResponse> openCashSession(
            @RequestBody(required = false) KioskCashSessionOpenRequest request
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.openCashSession(request));
    }

    @PostMapping("/cash-session/{id}/close")
    public ResponseEntity<KioskCashSessionResponse> closeCashSession(
            @PathVariable Long id,
            @RequestBody KioskCashSessionCloseRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.closeCashSession(id, request));
    }

    @GetMapping("/cash-session/{id}/expenses")
    public ResponseEntity<List<KioskCashExpenseResponse>> listCashExpenses(
            @PathVariable Long id
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.listCashExpenses(id));
    }

    @PostMapping("/cash-session/{id}/expenses")
    public ResponseEntity<KioskCashExpenseResponse> addCashExpense(
            @PathVariable Long id,
            @Valid @RequestBody KioskCashExpenseRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.addCashExpense(id, request));
    }

    @GetMapping("/cash-session/daily-summary")
    public ResponseEntity<List<KioskCashSessionDailySummaryResponse>> getCashSessionDailySummaries(
            @RequestParam(required = false) Long kioskLocationId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getCashSessionDailySummaries(kioskLocationId, startDate, endDate));
    }

    @GetMapping("/cash-session/history")
    public ResponseEntity<List<KioskCashSessionHistoryItemResponse>> getCashSessionHistory(
            @RequestParam(required = false) Long kioskLocationId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosService.getCashSessionHistory(kioskLocationId, startDate, endDate));
    }

    @GetMapping("/cash-session/{id}/close-report")
    public ResponseEntity<KioskCashCloseReportResponse> getCashCloseReport(
            @PathVariable Long id
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosService.getCashCloseReport(id));
    }

    @GetMapping("/exchanges")
    public ResponseEntity<List<KioskExchangeSlipResponse>> listExchanges(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskExchangeService.listExchanges(kioskLocationId));
    }

    @GetMapping("/exchanges/pending-reintegros")
    public ResponseEntity<List<KioskExchangeSlipResponse>> listPendingReintegros(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskExchangeService.listPendingReintegros(kioskLocationId));
    }

    @GetMapping("/exchanges/pending-authorizations")
    public ResponseEntity<List<KioskExchangeSlipResponse>> listPendingAuthorizations(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskExchangeService.listPendingAuthorizations(kioskLocationId));
    }

    @GetMapping("/exchanges/{id}")
    public ResponseEntity<KioskExchangeSlipResponse> getExchangeById(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.getExchangeById(id, kioskLocationId));
    }

    @PostMapping("/exchanges/preview")
    public ResponseEntity<KioskExchangePreviewResponse> previewExchange(
            @Valid @RequestBody KioskExchangePreviewRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.previewExchange(request));
    }

    @PostMapping("/exchanges")
    public ResponseEntity<KioskExchangeCompleteResponse> completeExchange(
            @Valid @RequestBody KioskExchangeCompleteRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.completeExchange(request));
    }

    @PostMapping("/returns")
    public ResponseEntity<KioskExchangeSlipResponse> completeSimpleReturn(
            @Valid @RequestBody KioskSimpleReturnRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.completeSimpleReturn(request));
    }

    @PostMapping("/exchanges/{id}/reintegrate")
    public ResponseEntity<KioskExchangeSlipResponse> reintegrateExchange(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.reintegrate(id, kioskLocationId));
    }

    @PostMapping("/exchanges/{id}/authorize")
    public ResponseEntity<KioskExchangeSlipResponse> authorizeExchange(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.authorizeExchange(id, kioskLocationId));
    }

    @PostMapping("/exchanges/{id}/reject")
    public ResponseEntity<KioskExchangeSlipResponse> rejectExchange(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId,
            @Valid @RequestBody KioskExchangeRejectRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.rejectExchange(id, kioskLocationId, request));
    }

    /** Anula un cambio completado (solo administradores): revierte inventario y libera el número. */
    @PostMapping("/exchanges/{id}/void")
    public ResponseEntity<KioskExchangeSlipResponse> voidExchange(
            @PathVariable Long id,
            @RequestParam(required = false) Long kioskLocationId,
            @Valid @RequestBody KioskExchangeVoidRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.voidExchange(id, kioskLocationId, request));
    }

    // --- Complemento extra (solicitud + autorización) ---

    @PostMapping("/extra-requests")
    public ResponseEntity<KioskPosExtraRequestResponse> createExtraRequest(
            @Valid @RequestBody KioskPosExtraRequestCreateRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosExtraRequestService.create(request));
    }

    @GetMapping("/extra-requests")
    public ResponseEntity<List<KioskPosExtraRequestResponse>> listExtraRequests(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosExtraRequestService.listForKiosk(kioskLocationId));
    }

    @GetMapping("/extra-requests/pending-authorizations")
    public ResponseEntity<List<KioskPosExtraRequestResponse>> listPendingExtraRequests(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosExtraRequestService.listPendingAuthorizations(kioskLocationId));
    }

    @PostMapping("/extra-requests/{id}/authorize")
    public ResponseEntity<KioskPosExtraRequestResponse> authorizeExtraRequest(@PathVariable Long id)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosExtraRequestService.authorize(id));
    }

    @PostMapping("/extra-requests/{id}/reject")
    public ResponseEntity<KioskPosExtraRequestResponse> rejectExtraRequest(
            @PathVariable Long id,
            @Valid @RequestBody KioskExchangeRejectRequest request
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosExtraRequestService.reject(id, request));
    }

    @PostMapping("/extra-requests/{id}/cancel")
    public ResponseEntity<KioskPosExtraRequestResponse> cancelExtraRequest(@PathVariable Long id)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskPosExtraRequestService.cancel(id));
    }

    // --- Ventas (carritos) en espera ---

    @PostMapping("/held-carts")
    public ResponseEntity<KioskPosHeldCartResponse> holdCart(@Valid @RequestBody KioskPosHeldCartRequest request)
            throws BusinessException {
        return ResponseEntity.ok(kioskPosHeldCartService.hold(request));
    }

    @GetMapping("/held-carts")
    public ResponseEntity<List<KioskPosHeldCartResponse>> listHeldCarts(
            @RequestParam(required = false) Long kioskLocationId
    ) throws BusinessException {
        return ResponseEntity.ok(kioskPosHeldCartService.list(kioskLocationId));
    }

    @PostMapping("/held-carts/{id}/resume")
    public ResponseEntity<KioskPosHeldCartResponse> resumeHeldCart(@PathVariable Long id)
            throws BusinessException {
        return ResponseEntity.ok(kioskPosHeldCartService.resume(id));
    }

    @DeleteMapping("/held-carts/{id}")
    public ResponseEntity<Void> discardHeldCart(@PathVariable Long id) throws BusinessException {
        kioskPosHeldCartService.discard(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/sales/lookup")
    public ResponseEntity<KioskPosSaleResponse> lookupSale(
            @RequestParam String query,
            @RequestParam(required = false) Long kioskLocationId,
            @RequestParam(required = false, defaultValue = "false") boolean allKiosks
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioskExchangeService.lookupSale(kioskLocationId, query, allKiosks));
    }

    @PostMapping("/{kioskLocationId}/conteo-interno")
    public ResponseEntity<KioscoPhysicalCountReportResponse> startInternalCount(
            @PathVariable Long kioskLocationId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate countDate
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioscoInternalCountService.startOrGetDraft(kioskLocationId, countDate));
    }

    @GetMapping("/conteo-interno/{internalCountId}")
    public ResponseEntity<KioscoPhysicalCountReportResponse> getInternalCountReport(
            @PathVariable Long internalCountId
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioscoInternalCountService.getReport(internalCountId));
    }

    @PutMapping("/conteo-interno/{internalCountId}/items")
    public ResponseEntity<KioscoPhysicalCountReportResponse> upsertInternalCountItems(
            @PathVariable Long internalCountId,
            @RequestBody List<KioscoPhysicalCountItemUpsertRequest> items
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioscoInternalCountService.upsertItems(internalCountId, items));
    }

    @PostMapping("/conteo-interno/{internalCountId}/guardar")
    public ResponseEntity<KioscoPhysicalCountReportResponse> saveInternalCountSnapshot(
            @PathVariable Long internalCountId,
            @RequestParam(required = false) String notes
    ) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(kioscoInternalCountService.saveSnapshot(internalCountId, notes));
    }

    @GetMapping("/{kioskLocationId}/conteo-interno/historial")
    public ResponseEntity<List<KioscoInternalCountSummaryResponse>> listInternalCountHistory(
            @PathVariable Long kioskLocationId
    ) {
        return ResponseEntity.ok(kioscoInternalCountService.listHistory(kioskLocationId));
    }
}
