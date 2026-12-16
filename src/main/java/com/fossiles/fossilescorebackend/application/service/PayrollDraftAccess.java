package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.PayrollRunRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.EncryptionUtil;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/** La apertura siempre exige contraseña. El comprobante solo sirve para operar ese borrador en esa sesión. */
@Service
public class PayrollDraftAccess {
    private static final String HEADER = "X-Payroll-Draft-Access";
    private static final String REOPEN = "Vuelva a abrir el borrador con su contraseña.";
    private static final Duration VALIDITY = Duration.ofMinutes(30);

    private final SecurityUtil security;
    private final EncryptionUtil encryption;
    private final PasswordEncoder encoder;
    private final PayrollRunRepository runs;
    private final HttpServletRequest request;
    private final SecretKey signingRoot;

    public PayrollDraftAccess(SecurityUtil security, EncryptionUtil encryption, PasswordEncoder encoder,
                              PayrollRunRepository runs, HttpServletRequest request, @Value("${jwt.secret}") String secret) {
        this.security = security;
        this.encryption = encryption;
        this.encoder = encoder;
        this.runs = runs;
        this.request = request;
        this.signingRoot = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public void verifyPassword(String encryptedPassword) {
        UserEntity user = security.getCurrentUser().orElseThrow(PayrollDraftAccess::invalidPassword);
        if (!"active".equalsIgnoreCase(user.getStatus()) || encryptedPassword == null || encryptedPassword.isBlank()
                || encryptedPassword.length() > 2048) {
            throw invalidPassword();
        }
        String plaintext;
        try {
            plaintext = encryption.decrypt(encryptedPassword);
        } catch (RuntimeException malformed) {
            throw invalidPassword();
        }
        if (plaintext.isEmpty() || !encoder.matches(plaintext, user.getPassword())) throw invalidPassword();
    }

    public String issue(Long runId) {
        Instant now = Instant.now();
        return Jwts.builder().subject(runId.toString()).issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(VALIDITY))).signWith(sessionKey()).compact();
    }

    public void requireProof(Long runId) {
        String proof = request.getHeader(HEADER);
        if (proof == null || proof.isBlank()) throw new AccessDeniedException(REOPEN);
        try {
            Jwts.parser().verifyWith(sessionKey()).requireSubject(runId.toString()).build().parseSignedClaims(proof);
        } catch (JwtException | IllegalArgumentException invalid) {
            throw new AccessDeniedException(REOPEN);
        }
    }

    public void requireProofIfDraft(Long id) {
        // BORRADOR es siempre el estado inicial; una corrida cerrada nunca regresa a él.
        if (runs.findById(id).filter(run -> PayrollRunService.STATUS_DRAFT.equals(run.getStatus())).isPresent()) {
            requireProof(id);
        }
    }

    private SecretKey sessionKey() {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() <= 7) {
            throw new AccessDeniedException(REOPEN);
        }
        // Otra clave de firma impide usar este comprobante como JWT de login o en otra sesión.
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signingRoot);
            return Keys.hmacShaKeyFor(mac.doFinal(("payroll-draft-v1:" + authorization).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("No se pudo validar la sesión de planilla.", ex);
        }
    }

    private static AccessDeniedException invalidPassword() {
        return new AccessDeniedException("No se pudo confirmar la contraseña de su cuenta.");
    }
}
