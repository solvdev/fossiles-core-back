package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.AccountingEntryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.CostCenterEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LedgerAccountEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ManualJournalEntryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.AccountingEntryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.CostCenterRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LedgerAccountRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ManualJournalEntryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Partidas contables manuales: el contador registra un asiento con varias líneas (Debe / Haber) que deben cuadrar.
 * Las líneas se guardan en {@code accounting_entry} con {@code document_type = MANUAL_ENTRY}, así salen en Asientos
 * Contables junto a las automáticas. Una partida no se edita: se anula (se registra la reversa con la fecha de la
 * anulación) y se hace otra. También mantiene el catálogo de cuentas ({@code ledger_account}).
 */
@Service
@RequiredArgsConstructor
public class ManualJournalService {

    public static final String DOCUMENT_TYPE = "MANUAL_ENTRY";
    public static final String VOID_DOCUMENT_TYPE = "MANUAL_ENTRY_VOID";

    private static final int MAX_LINES = 200;
    private static final Pattern ACCOUNT_CODE = Pattern.compile("[0-9A-Za-z][0-9A-Za-z.\\-]{0,49}");

    private final ManualJournalEntryRepository entryRepository;
    private final AccountingEntryRepository accountingEntryRepository;
    private final LedgerAccountRepository accountRepository;
    private final CostCenterRepository costCenterRepository;
    private final UserRepository userRepository;
    private final ManualJournalAccessGuard guard;

    // ------------------------------------------------------------------------------------------------ DTOs

    public record LineRequest(String accountCode, String description, BigDecimal debit, BigDecimal credit,
                              Long costCenterId) {}

    public record CreateRequest(LocalDate entryDate, String description, String reference, List<LineRequest> lines) {}

    public record LineView(String accountCode, String accountName, String description, BigDecimal debit,
                           BigDecimal credit, Long costCenterId, String costCenterName) {}

    public record EntryView(Long id, String number, LocalDate entryDate, String description, String reference,
                            BigDecimal total, String status, String voidReason, LocalDateTime voidedAt,
                            String createdByName, LocalDateTime createdAt, List<LineView> lines) {}

    public record ListResponse(LocalDate today, LocalDate from, LocalDate to, List<EntryView> rows,
                               boolean canCreate, boolean canVoid) {}

    public record AccountRequest(String code, String name, Boolean active) {}

    public record AccountView(Long id, String code, String name, boolean active) {}

    public record AccountsResponse(List<AccountView> rows, boolean canEdit) {}

    // ------------------------------------------------------------------------------------------------ Partidas

    @Transactional(readOnly = true)
    public ListResponse list(LocalDate from, LocalDate to) throws BusinessException {
        guard.assertCanView();
        LocalDate today = GuatemalaDateTime.today();
        LocalDate end = to != null ? to : today;
        LocalDate start = from != null ? from : end.withDayOfMonth(1);
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha «Desde» no puede ser posterior a «Hasta».");
        }
        List<ManualJournalEntryEntity> entries = entryRepository.findByEntryDateBetweenOrderByEntryDateDescIdDesc(start, end);
        return new ListResponse(today, start, end, views(entries), guard.canCreate(), guard.canVoid());
    }

    @Transactional(readOnly = true)
    public EntryView get(Long id) throws BusinessException {
        guard.assertCanView();
        return views(List.of(find(id))).get(0);
    }

    @Transactional
    public EntryView create(CreateRequest request) throws BusinessException {
        Long userId = guard.assertCanCreate();
        if (request == null) {
            throw new BusinessException("Faltan los datos de la partida.");
        }
        if (request.entryDate() == null) {
            throw new BusinessException("Indique la fecha de la partida.");
        }
        if (request.entryDate().isAfter(GuatemalaDateTime.today().plusYears(1))) {
            throw new BusinessException("La fecha de la partida está demasiado lejos en el futuro.");
        }
        String description = clean(request.description());
        if (description == null) {
            throw new BusinessException("Indique la descripción de la partida.");
        }
        if (description.length() > 500) {
            throw new BusinessException("La descripción no puede pasar de 500 caracteres.");
        }
        String reference = clean(request.reference());
        if (reference != null && reference.length() > 100) {
            throw new BusinessException("La referencia no puede pasar de 100 caracteres.");
        }

        List<LineRequest> lines = request.lines() == null ? List.of()
                : request.lines().stream().filter(Objects::nonNull).filter(l -> !isBlankLine(l)).toList();
        if (lines.size() < 2) {
            throw new BusinessException("La partida necesita al menos dos líneas: una al Debe y otra al Haber.");
        }
        if (lines.size() > MAX_LINES) {
            throw new BusinessException("La partida no puede tener más de " + MAX_LINES + " líneas.");
        }

        Set<String> codes = lines.stream().map(l -> normalizeCode(l.accountCode())).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, LedgerAccountEntity> accounts = accountRepository.findByCodeIn(codes).stream()
                .collect(Collectors.toMap(LedgerAccountEntity::getCode, a -> a, (a, b) -> a));
        Set<Long> costCenterIds = lines.stream().map(LineRequest::costCenterId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, CostCenterEntity> costCenters = new HashMap<>();
        costCenterRepository.findAllById(costCenterIds).forEach(c -> costCenters.put(c.getId(), c));

        BigDecimal debitTotal = BigDecimal.ZERO;
        BigDecimal creditTotal = BigDecimal.ZERO;
        List<AccountingEntryEntity> rows = new ArrayList<>();
        int n = 0;
        for (LineRequest line : lines) {
            n++;
            String code = normalizeCode(line.accountCode());
            if (code == null) {
                throw new BusinessException("Línea " + n + ": indique la cuenta.");
            }
            LedgerAccountEntity account = accounts.get(code);
            if (account == null) {
                throw new BusinessException("Línea " + n + ": la cuenta " + code + " no está en el catálogo de cuentas.");
            }
            if (!Boolean.TRUE.equals(account.getActive())) {
                throw new BusinessException("Línea " + n + ": la cuenta " + code + " está desactivada.");
            }
            BigDecimal debit = money(line.debit());
            BigDecimal credit = money(line.credit());
            if (debit.signum() < 0 || credit.signum() < 0) {
                throw new BusinessException("Línea " + n + ": los montos no pueden ser negativos.");
            }
            if (debit.signum() > 0 == credit.signum() > 0) {
                throw new BusinessException("Línea " + n + ": ponga el monto al Debe o al Haber, no en los dos ni en ninguno.");
            }
            if (line.costCenterId() != null && !costCenters.containsKey(line.costCenterId())) {
                throw new BusinessException("Línea " + n + ": el centro de costo no existe.");
            }
            String lineDescription = clean(line.description());
            if (lineDescription != null && lineDescription.length() > 500) {
                throw new BusinessException("Línea " + n + ": la descripción no puede pasar de 500 caracteres.");
            }
            debitTotal = debitTotal.add(debit);
            creditTotal = creditTotal.add(credit);
            rows.add(AccountingEntryEntity.builder()
                    .documentType(DOCUMENT_TYPE)
                    .entryDate(request.entryDate().atStartOfDay())
                    .accountCode(account.getCode())
                    .accountName(account.getName())
                    .debitAmount(debit)
                    .creditAmount(credit)
                    .description(lineDescription != null ? lineDescription : description)
                    .costCenterId(line.costCenterId())
                    .createdBy(userId)
                    .build());
        }
        if (debitTotal.compareTo(creditTotal) != 0) {
            throw new BusinessException("La partida no cuadra: Debe Q " + debitTotal.toPlainString() + " y Haber Q "
                    + creditTotal.toPlainString() + " (diferencia Q " + debitTotal.subtract(creditTotal).abs().toPlainString() + ").");
        }

        ManualJournalEntryEntity entry = entryRepository.save(ManualJournalEntryEntity.builder()
                .entryDate(request.entryDate())
                .description(description)
                .reference(reference)
                .total(debitTotal)
                .createdBy(userId)
                .build());
        entry.setNumber(String.format("PD-%05d", entry.getId()));
        entryRepository.save(entry);
        for (AccountingEntryEntity row : rows) {
            row.setDocumentId(entry.getId());
            row.setReferenceNumber(entry.getNumber());
        }
        accountingEntryRepository.saveAll(rows);
        return views(List.of(entry)).get(0);
    }

    /** Anula la partida: registra la reversa (Debe ↔ Haber) con la fecha de hoy. Una sola vez. */
    @Transactional
    public EntryView voidEntry(Long id, String reason) throws BusinessException {
        Long userId = guard.assertCanVoid();
        ManualJournalEntryEntity entry = find(id);
        if (!ManualJournalEntryEntity.STATUS_ACTIVE.equals(entry.getStatus())) {
            throw new BusinessException("La partida ya está anulada.");
        }
        String why = clean(reason);
        if (why == null) {
            throw new BusinessException("Indique el motivo de la anulación.");
        }
        if (why.length() > 300) {
            throw new BusinessException("El motivo no puede pasar de 300 caracteres.");
        }
        LocalDateTime now = GuatemalaDateTime.now();
        List<AccountingEntryEntity> reversal = accountingEntryRepository
                .findByDocumentTypeAndDocumentId(DOCUMENT_TYPE, entry.getId()).stream()
                .map(original -> AccountingEntryEntity.builder()
                        .documentType(VOID_DOCUMENT_TYPE).documentId(entry.getId()).entryDate(now)
                        .accountCode(original.getAccountCode()).accountName(original.getAccountName())
                        .debitAmount(original.getCreditAmount()).creditAmount(original.getDebitAmount())
                        .costCenterId(original.getCostCenterId())
                        .description("Anulación " + entry.getNumber() + ": " + why)
                        .referenceNumber(entry.getNumber())
                        .createdBy(userId)
                        .build())
                .toList();
        if (accountingEntryRepository.findByDocumentTypeAndDocumentId(VOID_DOCUMENT_TYPE, entry.getId()).isEmpty()) {
            accountingEntryRepository.saveAll(reversal);
        }
        entry.setStatus(ManualJournalEntryEntity.STATUS_VOID);
        entry.setVoidReason(why);
        entry.setVoidedAt(now);
        entry.setVoidedBy(userId);
        entryRepository.save(entry);
        return views(List.of(entry)).get(0);
    }

    // ------------------------------------------------------------------------------------------------ Catálogo

    @Transactional(readOnly = true)
    public AccountsResponse accounts() throws BusinessException {
        guard.assertCanView();
        List<AccountView> rows = accountRepository.findAll().stream()
                .sorted(Comparator.comparing(LedgerAccountEntity::getCode, ManualJournalService::compareCodes))
                .map(a -> new AccountView(a.getId(), a.getCode(), a.getName(), Boolean.TRUE.equals(a.getActive())))
                .toList();
        return new AccountsResponse(rows, guard.canCreate());
    }

    @Transactional
    public AccountView createAccount(AccountRequest request) throws BusinessException {
        Long userId = guard.assertCanCreate();
        String code = normalizeCode(request == null ? null : request.code());
        if (code == null || !ACCOUNT_CODE.matcher(code).matches()) {
            throw new BusinessException("Indique un código de cuenta válido, por ejemplo 1.1.1.01.");
        }
        if (accountRepository.findByCode(code).isPresent()) {
            throw new BusinessException("La cuenta " + code + " ya existe.");
        }
        String name = validName(request.name());
        LedgerAccountEntity saved = accountRepository.save(LedgerAccountEntity.builder()
                .code(code)
                .name(name)
                .active(request.active() == null || request.active())
                .createdBy(userId)
                .build());
        return new AccountView(saved.getId(), saved.getCode(), saved.getName(), Boolean.TRUE.equals(saved.getActive()));
    }

    /** Cambia el nombre o la activa/desactiva. El código no cambia, porque ya puede tener asientos. */
    @Transactional
    public AccountView updateAccount(Long id, AccountRequest request) throws BusinessException {
        guard.assertCanCreate();
        LedgerAccountEntity account = accountRepository.findById(id)
                .orElseThrow(() -> new BusinessException("La cuenta no existe."));
        if (request == null) {
            throw new BusinessException("Faltan los datos de la cuenta.");
        }
        if (request.name() != null) {
            account.setName(validName(request.name()));
        }
        if (request.active() != null) {
            account.setActive(request.active());
        }
        account.setUpdatedAt(GuatemalaDateTime.now());
        LedgerAccountEntity saved = accountRepository.save(account);
        return new AccountView(saved.getId(), saved.getCode(), saved.getName(), Boolean.TRUE.equals(saved.getActive()));
    }

    // ------------------------------------------------------------------------------------------------ Apoyo

    private ManualJournalEntryEntity find(Long id) throws BusinessException {
        return entryRepository.findById(id).orElseThrow(() -> new BusinessException("La partida no existe."));
    }

    private List<EntryView> views(List<ManualJournalEntryEntity> entries) {
        if (entries.isEmpty()) {
            return List.of();
        }
        Map<Long, List<AccountingEntryEntity>> linesByEntry = new LinkedHashMap<>();
        accountingEntryRepository.findByDocumentTypeAndDocumentIdInOrderByIdAsc(DOCUMENT_TYPE,
                        entries.stream().map(ManualJournalEntryEntity::getId).toList())
                .forEach(l -> linesByEntry.computeIfAbsent(l.getDocumentId(), k -> new ArrayList<>()).add(l));

        Set<Long> costCenterIds = new HashSet<>();
        linesByEntry.values().forEach(ls -> ls.forEach(l -> {
            if (l.getCostCenterId() != null) {
                costCenterIds.add(l.getCostCenterId());
            }
        }));
        Map<Long, String> costCenterNames = new HashMap<>();
        costCenterRepository.findAllById(costCenterIds).forEach(c -> costCenterNames.put(c.getId(), c.getName()));

        Set<Long> userIds = entries.stream().map(ManualJournalEntryEntity::getCreatedBy).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> userNames = new HashMap<>();
        userRepository.findAllById(userIds).forEach(u -> userNames.put(u.getId(), displayName(u)));

        return entries.stream().map(e -> new EntryView(e.getId(), e.getNumber(), e.getEntryDate(), e.getDescription(),
                e.getReference(), e.getTotal(), e.getStatus(), e.getVoidReason(), e.getVoidedAt(),
                e.getCreatedBy() != null ? userNames.get(e.getCreatedBy()) : null, e.getCreatedAt(),
                linesByEntry.getOrDefault(e.getId(), List.of()).stream()
                        .map(l -> new LineView(l.getAccountCode(), l.getAccountName(), l.getDescription(),
                                money(l.getDebitAmount()), money(l.getCreditAmount()), l.getCostCenterId(),
                                l.getCostCenterId() != null ? costCenterNames.get(l.getCostCenterId()) : null))
                        .toList()))
                .toList();
    }

    private static String displayName(UserEntity user) {
        String full = ((user.getFirstName() == null ? "" : user.getFirstName()) + " "
                + (user.getLastName() == null ? "" : user.getLastName())).trim();
        return full.isEmpty() ? user.getUsername() : full;
    }

    private static boolean isBlankLine(LineRequest line) {
        return clean(line.accountCode()) == null && money(line.debit()).signum() == 0
                && money(line.credit()).signum() == 0 && clean(line.description()) == null;
    }

    private static String validName(String raw) throws BusinessException {
        String name = clean(raw);
        if (name == null) {
            throw new BusinessException("Indique el nombre de la cuenta.");
        }
        if (name.length() > 200) {
            throw new BusinessException("El nombre de la cuenta no puede pasar de 200 caracteres.");
        }
        return name;
    }

    static String normalizeCode(String raw) {
        String code = clean(raw);
        return code == null ? null : code.replace(" ", "").toUpperCase(java.util.Locale.ROOT);
    }

    /** Ordena 1.1.2 antes que 1.1.10: compara número por número. */
    static int compareCodes(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < Math.min(pa.length, pb.length); i++) {
            int c;
            if (pa[i].matches("\\d+") && pb[i].matches("\\d+")) {
                c = new BigDecimal(pa[i]).compareTo(new BigDecimal(pb[i]));
            } else {
                c = pa[i].compareToIgnoreCase(pb[i]);
            }
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(pa.length, pb.length);
    }

    private static BigDecimal money(BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(2) : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
