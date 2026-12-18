package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.EmployeeEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PayrollParameterEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.EmployeeRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.PayrollParameterRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.RoleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.EncryptionUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:payroll_access;MODE=PostgreSQL;NON_KEYWORDS=YEAR,MONTH;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class PayrollAccessHttpIntegrationTest {
    private static final String API = "/api/payroll";
    private static final String DATE = "2026-10-15";
    private static final String KIOSK_PASSWORD = "kiosk-fixture-pass";
    private static final String OFFICE_PASSWORD = "office-fixture-pass";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired RoleRepository roles;
    @Autowired EmployeeRepository employees;
    @Autowired PayrollParameterRepository parameters;
    @Autowired PayrollRunService runService;
    @Autowired PasswordEncoder passwords;
    @Autowired EncryptionUtil encryption;
    @Autowired JdbcTemplate jdbc;

    @Test
    void payrollAssignmentIsPerAccountAndDraftsRequireTheCurrentAccountsPassword() throws Exception {
        RoleEntity commonRole = roles.save(RoleEntity.builder().name("Administracion").build());
        RoleEntity logistics = roles.save(RoleEntity.builder().name("Logistica").build());
        String kiosk = login("prueba.kiosco", KIOSK_PASSWORD, logistics, "KIOSCOS");
        String office = login("prueba.oficina", OFFICE_PASSWORD, commonRole, "ADMINISTRACION");
        String plant = login("prueba.planta", "plant-fixture-pass", commonRole, "PLANTA");
        String full = login("prueba.todas", "full-fixture-pass", commonRole, "PLANTA", "ADMINISTRACION", "KIOSCOS");
        String unassigned = login("prueba.sin.grupo", "unassigned-fixture-pass", commonRole);

        mvc.perform(get(API + "/access").header(HttpHeaders.AUTHORIZATION, kiosk))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groups", containsInAnyOrder("KIOSCOS")))
                .andExpect(jsonPath("$.canPrepare").value(true)).andExpect(jsonPath("$.canApprove").value(false));
        mvc.perform(get(API + "/access").header(HttpHeaders.AUTHORIZATION, full)).andExpect(status().isOk())
                .andExpect(jsonPath("$.groups", containsInAnyOrder("PLANTA", "ADMINISTRACION", "KIOSCOS")));
        mvc.perform(get(API + "/runs").header(HttpHeaders.AUTHORIZATION, unassigned)).andExpect(status().isForbidden());
        mvc.perform(get(API + "/pay-days").param("payGroup", "PLANTA").header(HttpHeaders.AUTHORIZATION, kiosk))
                .andExpect(status().isForbidden());

        prepareFixture();
        Long automatic = runService.createScheduledDraft("KIOSCOS", LocalDate.parse(DATE)).orElseThrow();
        String draftPath = API + "/runs/" + automatic;
        mvc.perform(get(draftPath).header(HttpHeaders.AUTHORIZATION, kiosk)).andExpect(status().isForbidden());
        mvc.perform(get(draftPath).header(HttpHeaders.AUTHORIZATION, full)).andExpect(status().isForbidden());
        mvc.perform(postJson(draftPath + "/open", kiosk, Map.of("encryptedPassword", encryption.encrypt(OFFICE_PASSWORD))))
                .andExpect(status().isForbidden());
        mvc.perform(postJson(draftPath + "/open", office, Map.of("encryptedPassword", encryption.encrypt(OFFICE_PASSWORD))))
                .andExpect(status().isForbidden());
        MvcResult opened = mvc.perform(postJson(draftPath + "/open", kiosk,
                        Map.of("encryptedPassword", encryption.encrypt(KIOSK_PASSWORD))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lines.length()").value(1))
                .andExpect(jsonPath("$.lines[0].paySection").value("KIOSCOS"))
                .andReturn();
        String draftProof = json.readTree(opened.getResponse().getContentAsString()).get("draftAccessToken").asText();
        assertThat(draftProof).isNotBlank();
        mvc.perform(post(draftPath + "/recalculate").header(HttpHeaders.AUTHORIZATION, kiosk))
                .andExpect(status().isForbidden());
        mvc.perform(post(draftPath + "/recalculate").header(HttpHeaders.AUTHORIZATION, kiosk)
                        .header("X-Payroll-Draft-Access", draftProof))
                .andExpect(status().isOk()).andExpect(jsonPath("$.payGroup").value("KIOSCOS"));

        mvc.perform(postJson(API + "/runs", office, Map.of("payGroup", "ADMINISTRACION", "scheduledDate", DATE)))
                .andExpect(status().isBadRequest());
        mvc.perform(postJson(API + "/runs", office,
                        Map.of("payGroup", "ADMINISTRACION", "scheduledDate", DATE, "encryptedPassword", encryption.encrypt(OFFICE_PASSWORD))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lines.length()").value(1))
                .andExpect(jsonPath("$.lines[0].paySection").value("ADMINISTRACION"));

        mvc.perform(get(API + "/runs").header(HttpHeaders.AUTHORIZATION, kiosk))
                .andExpect(status().isOk()).andExpect(jsonPath("$[*].payGroup", containsInAnyOrder("KIOSCOS")))
                .andExpect(jsonPath("$[0].totalNet").doesNotExist())
                .andExpect(jsonPath("$[0].lines").doesNotExist());
        mvc.perform(get(API + "/runs").header(HttpHeaders.AUTHORIZATION, plant))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get(API + "/runs").header(HttpHeaders.AUTHORIZATION, full))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].payGroup", containsInAnyOrder("KIOSCOS", "ADMINISTRACION")));

        MvcResult prepared = mvc.perform(postJson(API + "/runs", kiosk,
                        Map.of("payGroup", "KIOSCOS", "scheduledDate", "2026-10-31",
                                "encryptedPassword", encryption.encrypt(KIOSK_PASSWORD))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lines[0].paySection").value("KIOSCOS"))
                .andReturn();
        var kioskDraft = json.readTree(prepared.getResponse().getContentAsString());
        mvc.perform(post(API + "/runs/" + kioskDraft.get("id").asLong() + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, kiosk)
                        .header("X-Payroll-Draft-Access", kioskDraft.get("draftAccessToken").asText()))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder postJson(
            String path, String authorization, Map<String, String> body) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        if (authorization != null) request.header(HttpHeaders.AUTHORIZATION, authorization);
        return request;
    }

    private String login(String username, String password, RoleEntity role, String... groups) throws Exception {
        UserEntity user = users.save(UserEntity.builder().username(username).email(username + "@example.test")
                .roles(new HashSet<>(Set.of(role))).status("active").password(passwords.encode(password)).build());
        for (String group : groups) {
            jdbc.update("INSERT INTO payroll_user_section (user_id, pay_group) VALUES (?, ?)", user.getId(), group);
        }
        MvcResult login = mvc.perform(postJson("/api/auth/login", null,
                        Map.of("usernameOrEmail", username, "encryptedPassword", encryption.encrypt(password))))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + json.readTree(login.getResponse().getContentAsString()).get("token").asText();
    }

    private void prepareFixture() {
        Map.of(
                PayrollParameters.IGSS_LABORAL_PCT, "4.83", PayrollParameters.IGSS_PATRONAL_PCT, "10.67",
                PayrollParameters.IRTRA_PCT, "1", PayrollParameters.INTECAP_PCT, "1",
                PayrollParameters.BONIFICACION_INCENTIVO_MENSUAL, "250", PayrollParameters.ISR_DEDUCCION_PERSONAL, "48000",
                PayrollParameters.ISR_TRAMO_LIMITE, "300000", PayrollParameters.ISR_TASA_TRAMO1_PCT, "5",
                PayrollParameters.ISR_TASA_TRAMO2_PCT, "7", PayrollParameters.ISR_CUOTA_FIJA_TRAMO2, "15000"
        ).forEach((code, value) -> parameters.save(PayrollParameterEntity.builder()
                .code(code).value(new BigDecimal(value)).effectiveFrom(LocalDate.of(2026, 1, 1)).build()));
        employees.save(EmployeeEntity.builder().firstName("Persona Kiosco").status("active").payGroup("KIOSCOS")
                .employmentType("PLANILLA").paymentMethod("CHEQUE").salary(new BigDecimal("4000")).build());
        employees.save(EmployeeEntity.builder().firstName("Persona Oficina").status("active").payGroup("ADMINISTRACION")
                .employmentType("PLANILLA").paymentMethod("CHEQUE").salary(new BigDecimal("4500")).build());
    }
}
