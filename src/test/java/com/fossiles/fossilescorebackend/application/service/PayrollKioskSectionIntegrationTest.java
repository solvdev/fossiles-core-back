package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.PayrollRunCreateRequest;
import com.fossiles.fossilescorebackend.application.dto.response.PayrollProfileResponse;
import com.fossiles.fossilescorebackend.application.dto.response.PayrollRunResponse;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.DepartmentEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.EmployeeEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PayrollParameterEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.DepartmentRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.EmployeeRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.PayrollParameterRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.PayrollRunRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.PayrollRules;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/** Corridas independientes e histórico compartido entre Administración y Kioscos. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:payroll_kiosk;MODE=PostgreSQL;NON_KEYWORDS=YEAR,MONTH;DB_CLOSE_DELAY=-1")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class PayrollKioskSectionIntegrationTest {
    @Autowired PayrollRunService runs;
    @Autowired PayrollProfileService profiles;
    @Autowired EmployeeRepository employees;
    @Autowired DepartmentRepository departments;
    @Autowired PayrollParameterRepository parameters;
    @Autowired PayrollRunRepository runRepository;
    @MockitoBean PayrollAccessGuard guard;

    EmployeeEntity seller;
    EmployeeEntity accountant;
    LocalDate scheduledDate = LocalDate.of(2026, 10, 15);

    @BeforeEach
    void fixture() {
        when(guard.requireRunSections()).thenReturn(PayrollRules.PAY_GROUPS);
        LocalDate from = LocalDate.of(2026, 1, 1);
        parameters.saveAll(List.of(
                param(PayrollParameters.IGSS_LABORAL_PCT, "4.83", from), param(PayrollParameters.IGSS_PATRONAL_PCT, "10.67", from),
                param(PayrollParameters.IRTRA_PCT, "1", from), param(PayrollParameters.INTECAP_PCT, "1", from),
                param(PayrollParameters.BONIFICACION_INCENTIVO_MENSUAL, "250", from),
                param(PayrollParameters.ISR_DEDUCCION_PERSONAL, "48000", from), param(PayrollParameters.ISR_TRAMO_LIMITE, "300000", from),
                param(PayrollParameters.ISR_TASA_TRAMO1_PCT, "5", from), param(PayrollParameters.ISR_TASA_TRAMO2_PCT, "7", from),
                param(PayrollParameters.ISR_CUOTA_FIJA_TRAMO2, "15000", from)));
        DepartmentEntity kiosk = departments.save(DepartmentEntity.builder().code(code("K")).name("Kiosco Miraflores").build());
        DepartmentEntity office = departments.save(DepartmentEntity.builder().code(code("A")).name("Contabilidad").build());
        seller = employee("Vera", kiosk);
        accountant = employee("Carla", office);
    }

    @Test
    void sameCalendarCreatesIndependentRunsAndScopesEachOperation() throws Exception {
        PayrollRunResponse office = runs.create(request("ADMINISTRACION"));
        PayrollRunResponse kiosk = runs.create(request("KIOSCOS"));
        assertThat(office.getPeriodStart()).isEqualTo(kiosk.getPeriodStart());
        assertThat(office.getPayDate()).isEqualTo(kiosk.getPayDate());
        assertThat(office.getLines()).extracting(PayrollRunResponse.Line::getEmployeeId).containsExactly(accountant.getId());
        assertThat(kiosk.getLines()).extracting(PayrollRunResponse.Line::getEmployeeId).containsExactly(seller.getId());
        PayrollRunResponse.Line sellerLine = kiosk.getLines().getFirst();
        PayrollRunResponse.Line accountantLine = office.getLines().getFirst();
        assertThat(sellerLine.getKiosk()).isTrue();
        assertThat(sellerLine.getDepartmentName()).isEqualTo("Kiosco Miraflores");
        assertThat(accountantLine.getKiosk()).isFalse();
        assertThat(accountantLine.getDepartmentName()).isEqualTo("Contabilidad");

        List<PayrollProfileResponse> all = profiles.list();
        assertThat(all.stream().filter(p -> p.getId().equals(seller.getId())).findFirst().orElseThrow().getKiosk()).isTrue();
        assertThat(all.stream().filter(p -> p.getId().equals(accountant.getId())).findFirst().orElseThrow().getKiosk()).isFalse();

        when(guard.requireRunSections()).thenReturn(Set.of("KIOSCOS"));
        assertThat(runs.list()).extracting(PayrollRunResponse::getId).containsExactly(kiosk.getId());
        assertThat(runs.payDays(null, 3)).allMatch(day -> day.getPayGroup().equals("KIOSCOS"));
        assertThatThrownBy(() -> runs.get(office.getId())).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThatThrownBy(() -> runs.get(kiosk.getId(), false)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThatThrownBy(() -> runs.approve(office.getId())).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThatThrownBy(() -> runs.create(request("ADMINISTRACION"))).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }

    @Test
    void sharedRunShowsOnlyAuthorizedAmountsAndCannotBeModifiedByASingleSection() throws Exception {
        PayrollRunResponse office = runs.create(request("ADMINISTRACION"));
        var historical = runRepository.findById(office.getId()).orElseThrow();
        historical.setIncludesKiosks(true);
        runRepository.save(historical);
        var full = runs.recalculate(office.getId());
        assertThat(full.getLines()).hasSize(2);
        var sellerLine = full.getLines().stream().filter(line -> line.getEmployeeId().equals(seller.getId())).findFirst().orElseThrow();

        when(guard.requireRunSections()).thenReturn(Set.of("KIOSCOS"));
        PayrollRunResponse detail = runs.get(office.getId());
        assertThat(detail.isReadOnly()).isTrue();
        assertThat(detail.getPayGroup()).isEqualTo("KIOSCOS");
        assertThat(detail.getLines()).extracting(PayrollRunResponse.Line::getId).containsExactly(sellerLine.getId());
        assertThat(detail.getTotalNet()).isEqualByComparingTo(sellerLine.getNetPay());
        assertThat(detail.getTotalNet()).isLessThan(full.getTotalNet());
        assertThat(runs.list()).singleElement().satisfies(row -> assertThat(row.getTotalNet()).isNull());
        assertThatThrownBy(() -> runs.approve(office.getId())).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThatThrownBy(() -> runs.create(request("KIOSCOS"))).hasMessageContaining("compartida");
        assertThat(runs.createScheduledDraft("KIOSCOS", scheduledDate)).isEmpty();

        when(guard.requireRunSections()).thenReturn(PayrollRules.PAY_GROUPS);
        runs.approve(office.getId());
        when(guard.requireRunSections()).thenReturn(Set.of("KIOSCOS"));
        assertThat(runs.list()).singleElement().satisfies(row -> {
            assertThat(row.getTotalGross()).isEqualByComparingTo(detail.getTotalGross());
            assertThat(row.getTotalDeductions()).isEqualByComparingTo(detail.getTotalDeductions());
            assertThat(row.getTotalNet()).isEqualByComparingTo(detail.getTotalNet());
        });
    }

    private PayrollRunCreateRequest request(String group) {
        PayrollRunCreateRequest request = new PayrollRunCreateRequest();
        request.setPayGroup(group);
        request.setScheduledDate(scheduledDate);
        return request;
    }

    private EmployeeEntity employee(String firstName, DepartmentEntity department) {
        return employees.save(EmployeeEntity.builder()
                .firstName(firstName).lastName("Prueba").salary(new BigDecimal("4000"))
                .payGroup(PayrollRules.payGroupForDepartment(department.getName(), department.getCode()))
                .employmentType("PLANILLA").paymentMethod("CHEQUE")
                .departmentId(department.getId()).status("active").build());
    }

    private static PayrollParameterEntity param(String code, String value, LocalDate from) {
        return PayrollParameterEntity.builder().code(code).value(new BigDecimal(value)).effectiveFrom(from).build();
    }

    private static String code(String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }
}
