package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PayrollRunEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.PayrollRunRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.EncryptionUtil;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PayrollDraftAccessTest {
    private final SecurityUtil security = mock(SecurityUtil.class);
    private final EncryptionUtil encryption = mock(EncryptionUtil.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final PayrollRunRepository runs = mock(PayrollRunRepository.class);
    private final MockHttpServletRequest http = new MockHttpServletRequest();
    private final PayrollDraftAccess drafts = new PayrollDraftAccess(security, encryption, encoder, runs, http,
            "test-key-only-012345678901234567890123456789");

    @Test
    void verifiesOnlyTheLoggedInActiveAccount() {
        var user = UserEntity.builder().id(3L).status("active").password(encoder.encode("test-pass")).build();
        when(security.getCurrentUser()).thenReturn(Optional.of(user));
        when(encryption.decrypt("matching")).thenReturn("test-pass");
        when(encryption.decrypt("wrong")).thenReturn("other-test-pass");
        when(encryption.decrypt("malformed")).thenThrow(new IllegalArgumentException("ciphertext"));
        assertThatCode(() -> drafts.verifyPassword("matching")).doesNotThrowAnyException();
        assertThatThrownBy(() -> drafts.verifyPassword("wrong")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> drafts.verifyPassword("malformed")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> drafts.verifyPassword(null)).isInstanceOf(AccessDeniedException.class);
        user.setStatus("inactive");
        assertThatThrownBy(() -> drafts.verifyPassword("matching")).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void draftOperationsRequireProofForThisRunAndSession() {
        var draft = PayrollRunEntity.builder().id(1L).status("BORRADOR").build();
        when(runs.findById(1L)).thenReturn(Optional.of(draft));
        http.addHeader("Authorization", "Bearer session-A");
        assertThatThrownBy(() -> drafts.requireProofIfDraft(1L)).isInstanceOf(AccessDeniedException.class);
        http.addHeader("X-Payroll-Draft-Access", drafts.issue(1L));
        assertThatCode(() -> drafts.requireProofIfDraft(1L)).doesNotThrowAnyException();
        assertThatThrownBy(() -> drafts.requireProof(2L)).isInstanceOf(AccessDeniedException.class);
        http.removeHeader("Authorization");
        http.addHeader("Authorization", "Bearer session-B");
        assertThatThrownBy(() -> drafts.requireProof(1L)).isInstanceOf(AccessDeniedException.class);
        draft.setStatus("APROBADA");
        assertThatCode(() -> drafts.requireProofIfDraft(1L)).doesNotThrowAnyException();
    }
}
