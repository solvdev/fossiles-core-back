package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaAdminService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaCampaignService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaCatalogSyncService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaAccessGuard;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaBotDocumentService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaBotRuleService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaBotTestService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaBotTools;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaChatbotService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaDemographicsService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaMenuImageService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaInfoTopicService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaProductPhotoService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaResultsService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaSocialClient;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Módulo Marketing > WhatsApp y Chatbot. Permisos MARKETING.WHATSAPP.VER / EDITAR (validados en el servicio). */
@RestController
@RequestMapping("/api/whatsapp")
@RequiredArgsConstructor
public class WhatsAppAdminController {

    private final WaAdminService admin;
    private final WaCampaignService campaigns;
    private final WaAccessGuard guard;
    private final WaInfoTopicService infoTopics;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaAdService ads;
    private final WaBotDocumentService botDocuments;
    private final WaProductPhotoService productPhotos;
    private final WaBotTools botTools;
    private final WaChatbotService chatbot;
    private final WaMenuImageService menus;
    private final WaCatalogSyncService catalogSync;
    private final WaBotTestService botTests;
    private final WaResultsService results;
    private final WaDemographicsService demographics;
    private final WaBotRuleService botRules;
    private final WaSocialClient socialClient;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaQuickReplyService quickReplies;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaCustomerCodeService customerCodes;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaChatLabelService chatLabels;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaPushService push;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaStoreTemplateService storeTemplates;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaTemplateService templates;

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview() throws BusinessException {
        return ResponseEntity.ok(admin.overview());
    }

    /** Ventas que genera lo que se manda por WhatsApp (embudo por tipo y campañas) y costo de la IA. */
    @GetMapping("/results")
    public ResponseEntity<Map<String, Object>> results(
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) Integer days,
            @RequestParam(defaultValue = "false") boolean includeTest) throws BusinessException {
        return ResponseEntity.ok(results.results(from, to, days, includeTest));
    }

    /** Sexo y edad de quienes compran en kiosco, desde que el remarketing llega a todos. Solo agregados. */
    @GetMapping("/results/demographics")
    public ResponseEntity<Map<String, Object>> demographics(
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) Long kioskId,
            @RequestParam(defaultValue = "false") boolean includeTest) throws BusinessException {
        return ResponseEntity.ok(demographics.demographics(from, to, kioskId, includeTest));
    }

    // --- plantillas de los avisos al cliente de la tienda (crearlas en Meta y ver si ya están aprobadas)
    @GetMapping("/store-templates")
    public ResponseEntity<java.util.List<Map<String, Object>>> storeTemplates() throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(storeTemplates.status());
    }

    @PostMapping("/store-templates/{key}")
    public ResponseEntity<java.util.List<Map<String, Object>>> createStoreTemplate(@PathVariable String key) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(storeTemplates.submit(key));
    }

    // --- plantillas: las de Meta y los borradores de Core
    @GetMapping("/templates")
    public ResponseEntity<Map<String, Object>> templates() throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(templates.overview());
    }

    @PutMapping("/templates/drafts")
    public ResponseEntity<Map<String, Object>> saveTemplateDraft(@RequestBody Map<String, Object> draft) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(templates.saveDraft(draft));
    }

    @DeleteMapping("/templates/drafts/{id}")
    public ResponseEntity<Map<String, Object>> deleteTemplateDraft(@PathVariable String id) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(templates.deleteDraft(id));
    }

    @PostMapping("/templates/drafts/{id}/submit")
    public ResponseEntity<Map<String, Object>> submitTemplateDraft(@PathVariable String id) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(templates.submit(id));
    }

    // --- configuración
    @GetMapping("/settings")
    public ResponseEntity<Map<String, Object>> settings() throws BusinessException {
        return ResponseEntity.ok(admin.getSettings());
    }

    @PutMapping("/settings")
    public ResponseEntity<Map<String, Object>> updateSettings(@RequestBody Map<String, String> values) throws BusinessException {
        return ResponseEntity.ok(admin.updateSettings(values));
    }

    @DeleteMapping("/settings/secret/{key}")
    public ResponseEntity<Map<String, Object>> clearSecret(@PathVariable String key) throws BusinessException {
        return ResponseEntity.ok(admin.clearSecret(key));
    }

    // --- temas de información de la tienda (texto y fotos que usa el bot)
    @GetMapping("/info-topics")
    public ResponseEntity<List<Map<String, Object>>> infoTopics() throws BusinessException {
        return ResponseEntity.ok(infoTopics.list());
    }

    @PutMapping("/info-topics")
    public ResponseEntity<Map<String, Object>> saveInfoTopic(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(infoTopics.save(body));
    }

    @DeleteMapping("/info-topics/{id}")
    public ResponseEntity<Void> deleteInfoTopic(@PathVariable long id) throws BusinessException {
        infoTopics.delete(id);
        return ResponseEntity.noContent().build();
    }

    // --- anuncios de Meta que traen clientes al chat
    @GetMapping("/ads")
    public ResponseEntity<Map<String, Object>> ads() throws BusinessException {
        return ResponseEntity.ok(ads.list());
    }

    @PutMapping("/ads/{id}")
    public ResponseEntity<Map<String, Object>> updateAd(@PathVariable long id, @RequestBody Map<String, Object> body)
            throws BusinessException {
        return ResponseEntity.ok(ads.update(id, body));
    }

    // --- documentos del bot (preguntas frecuentes y habilidades)
    @GetMapping("/bot-documents")
    public ResponseEntity<Map<String, Object>> botDocuments() throws BusinessException {
        return ResponseEntity.ok(botDocuments.list());
    }

    /** Lee un Excel, .docx, .pdf, .md o .txt y devuelve su texto para revisarlo; no guarda. */
    @PostMapping(value = "/bot-documents/extract", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> extractBotDocument(
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) throws BusinessException {
        return ResponseEntity.ok(botDocuments.extract(file));
    }

    @PutMapping("/bot-documents")
    public ResponseEntity<Map<String, Object>> saveBotDocument(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(botDocuments.save(body));
    }

    @DeleteMapping("/bot-documents/{id}")
    public ResponseEntity<Void> deleteBotDocument(@PathVariable long id) throws BusinessException {
        botDocuments.delete(id);
        return ResponseEntity.noContent().build();
    }

    /** Prueba el token de la página de Facebook: nombre de la página y la cuenta de Instagram ligada. */
    @GetMapping("/social/check")
    public ResponseEntity<Map<String, Object>> socialCheck() throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(socialClient.check());
    }

    // --- reglas del bot (qué ofrece, nombres, colores, kioscos, asesora, instrucciones)
    @GetMapping("/bot-rules")
    public ResponseEntity<Map<String, Object>> botRules() throws BusinessException {
        return ResponseEntity.ok(botRules.list());
    }

    @PutMapping("/bot-rules")
    public ResponseEntity<Map<String, Object>> saveBotRule(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(botRules.save(body));
    }

    @DeleteMapping("/bot-rules/{id}")
    public ResponseEntity<Void> deleteBotRule(@PathVariable long id) throws BusinessException {
        botRules.delete(id);
        return ResponseEntity.noContent().build();
    }

    /** Qué haría una regla antes de guardarla (productos que toca, nombres, ubicaciones o si un mensaje la activa). */
    @PostMapping("/bot-rules/preview")
    public ResponseEntity<Map<String, Object>> previewBotRule(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(botRules.preview(body));
    }

    @PostMapping("/test-send")
    public ResponseEntity<Map<String, Object>> testSend(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(admin.testSend(body));
    }

    @PostMapping("/bot/test")
    public ResponseEntity<Map<String, Object>> testBot(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(admin.testBot(body));
    }

    // --- pruebas del bot (preguntas guardadas que se vuelven a correr)
    @GetMapping("/bot/tests")
    public ResponseEntity<Map<String, Object>> botTests() throws BusinessException {
        return ResponseEntity.ok(botTests.list());
    }

    @PostMapping("/bot/tests")
    public ResponseEntity<Map<String, Object>> saveBotTest(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(botTests.save(body));
    }

    @DeleteMapping("/bot/tests/{id}")
    public ResponseEntity<Map<String, Object>> deleteBotTest(@PathVariable String id) throws BusinessException {
        return ResponseEntity.ok(botTests.delete(id));
    }

    @PostMapping("/bot/tests/{id}/run")
    public ResponseEntity<Map<String, Object>> runBotTest(@PathVariable String id) throws BusinessException {
        return ResponseEntity.ok(botTests.run(id));
    }

    @PostMapping("/bot/tests/reset")
    public ResponseEntity<Map<String, Object>> resetBotTests() throws BusinessException {
        return ResponseEntity.ok(botTests.reset());
    }

    // --- bitácora / cola
    @GetMapping("/messages")
    public ResponseEntity<List<Map<String, Object>>> messages(
            @RequestParam(required = false) String purpose,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) String phone,
            @RequestParam(required = false) Integer days) throws BusinessException {
        return ResponseEntity.ok(admin.messages(purpose, status, channel, phone, days));
    }

    @PostMapping("/messages/{id}/retry")
    public ResponseEntity<Void> retry(@PathVariable long id) throws BusinessException {
        admin.retryMessage(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/messages/{id}/send-now")
    public ResponseEntity<Map<String, Object>> sendNow(@PathVariable long id) throws BusinessException {
        return ResponseEntity.ok(admin.sendMessageNow(id));
    }

    /** Sube ya los productos del sistema al catálogo de Meta (también corre solo cada 6 horas). */
    @PostMapping("/catalog/sync")
    public ResponseEntity<Map<String, Object>> catalogSync() throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(catalogSync.sync());
    }

    /** Última sincronización y lo que Meta respondió de cada lote (productos rechazados). */
    @GetMapping("/catalog/status")
    public ResponseEntity<Map<String, Object>> catalogStatus() throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(catalogSync.status());
    }

    /** Imagen del menú con fotos que mandó el bot (mensajes MENU), dibujada de nuevo desde su receta. */
    @GetMapping(value = "/messages/{id}/menu", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> messageMenu(@PathVariable long id) throws Exception {
        guard.assertCanView();
        byte[] jpeg = chatbot.menuImageOfMessage(id);
        return jpeg == null ? ResponseEntity.notFound().build() : ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(jpeg);
    }

    /** Vista previa del menú con fotos en «Probar el bot» (la receta viene en la respuesta de /bot/test). */
    @PostMapping(value = "/menu/preview", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> menuPreview(@RequestBody WaMenuImageService.MenuSpec spec) throws Exception {
        guard.assertCanView();
        if (spec == null || spec.items() == null || spec.items().isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(menus.render(spec));
    }

    @PostMapping("/messages/{id}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable long id) throws BusinessException {
        admin.cancelMessage(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/queue/process")
    public ResponseEntity<Map<String, Object>> processQueue() throws BusinessException {
        return ResponseEntity.ok(admin.processQueueNow());
    }

    // --- conversaciones
    @GetMapping("/advisor-queue")
    public ResponseEntity<Map<String, Object>> advisorQueue() throws BusinessException {
        return ResponseEntity.ok(admin.advisorQueue());
    }

    @GetMapping("/conversations")
    public ResponseEntity<List<Map<String, Object>>> conversations(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) Boolean needsAdvisor,
            @RequestParam(required = false) Boolean unanswered,
            @RequestParam(required = false) String status) throws BusinessException {
        return ResponseEntity.ok(admin.conversations(search, tag, needsAdvisor, unanswered, status));
    }

    /** Contadores de las pestañas de la bandeja: { pending, bot, advisor }. */
    @GetMapping("/conversations/counts")
    public ResponseEntity<Map<String, Object>> conversationCounts() throws BusinessException {
        return ResponseEntity.ok(admin.conversationCounts());
    }

    /** «Que conteste el bot» en uno o varios chats: { contactIds: [..], on: true|false }. */
    @PostMapping("/conversations/bot-take")
    public ResponseEntity<Map<String, Object>> botTake(@RequestBody Map<String, Object> body) throws BusinessException {
        List<Long> ids = new java.util.ArrayList<>();
        if (body.get("contactIds") instanceof List<?> raw) {
            for (Object o : raw) {
                if (o instanceof Number n) {
                    ids.add(n.longValue());
                }
            }
        }
        return ResponseEntity.ok(admin.botTake(ids, !Boolean.FALSE.equals(body.get("on"))));
    }

    /** Chat en vivo: id del último mensaje; la pantalla recarga solo cuando cambia. */
    @GetMapping("/conversations/pulse")
    public ResponseEntity<Map<String, Object>> conversationsPulse() throws BusinessException {
        return ResponseEntity.ok(admin.conversationsPulse());
    }

    @GetMapping("/conversations/{contactId}")
    public ResponseEntity<Map<String, Object>> thread(@PathVariable long contactId) throws BusinessException {
        return ResponseEntity.ok(admin.thread(contactId));
    }

    @PostMapping("/conversations/{contactId}/reply")
    public ResponseEntity<Map<String, Object>> reply(@PathVariable long contactId, @RequestBody Map<String, String> body)
            throws BusinessException {
        return ResponseEntity.ok(admin.reply(contactId, body.get("text")));
    }

    /** Foto del asesor (JPG o PNG, hasta 5 MB) con texto opcional como pie. */
    @PostMapping(value = "/conversations/{contactId}/reply-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> replyImage(@PathVariable long contactId,
            @org.springframework.web.bind.annotation.RequestPart("file") org.springframework.web.multipart.MultipartFile file,
            @RequestParam(required = false) String text) throws BusinessException {
        return ResponseEntity.ok(admin.replyImage(contactId, file, text));
    }

    /** Foto de una respuesta rápida: ya está subida, se manda por su enlace. */
    @PostMapping("/conversations/{contactId}/reply-image-link")
    public ResponseEntity<Map<String, Object>> replyImageLink(@PathVariable long contactId, @RequestBody Map<String, Object> body)
            throws BusinessException {
        String url = body.get("url") == null ? "" : body.get("url").toString();
        quickReplies.assertPhoto(url);
        return ResponseEntity.ok(admin.replyImageLink(contactId, url, body.get("text") == null ? null : body.get("text").toString()));
    }

    @PostMapping("/conversations/{contactId}/bot")
    public ResponseEntity<Map<String, Object>> bot(@PathVariable long contactId, @RequestBody Map<String, Boolean> body)
            throws BusinessException {
        return ResponseEntity.ok(admin.setBotPaused(contactId, Boolean.TRUE.equals(body.get("paused"))));
    }

    /** Etiqueta puesta por el asesor desde el chat: { tag, on }. */
    @PostMapping("/conversations/{contactId}/label")
    public ResponseEntity<Map<String, Object>> label(@PathVariable long contactId, @RequestBody Map<String, Object> body)
            throws BusinessException {
        return ResponseEntity.ok(admin.setChatLabel(contactId, String.valueOf(body.get("tag")), Boolean.TRUE.equals(body.get("on"))));
    }

    @PostMapping("/conversations/{contactId}/block")
    public ResponseEntity<Map<String, Object>> block(@PathVariable long contactId, @RequestBody Map<String, Boolean> body)
            throws BusinessException {
        return ResponseEntity.ok(admin.setBlocked(contactId, Boolean.TRUE.equals(body.get("blocked"))));
    }

    // --- etiquetas del chat (4 fijas + las que crea el equipo). Guardar y borrar devuelven la lista completa.
    @GetMapping("/chat-labels")
    public ResponseEntity<List<Map<String, Object>>> chatLabels() throws BusinessException {
        return ResponseEntity.ok(chatLabels.list());
    }

    @PutMapping("/chat-labels")
    public ResponseEntity<List<Map<String, Object>>> saveChatLabel(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(chatLabels.save(body));
    }

    @DeleteMapping("/chat-labels/{id}")
    public ResponseEntity<List<Map<String, Object>>> deleteChatLabel(@PathVariable long id) throws BusinessException {
        return ResponseEntity.ok(chatLabels.delete(id));
    }

    // --- notificaciones push de la app móvil
    @GetMapping("/push/status")
    public ResponseEntity<Map<String, Object>> pushStatus() throws BusinessException {
        return ResponseEntity.ok(push.status());
    }

    /** Aviso de prueba a los teléfonos registrados; devuelve lo que respondió Firebase. */
    @PostMapping("/push/test")
    public ResponseEntity<Map<String, Object>> pushTest() throws BusinessException {
        return ResponseEntity.ok(push.test());
    }

    /** La app registra su token: { token, platform }. */
    @PostMapping("/push/devices")
    public ResponseEntity<Map<String, Object>> registerPushDevice(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(push.register(body));
    }

    /** Al cerrar sesión en el teléfono: { token }. */
    @PostMapping("/push/devices/remove")
    public ResponseEntity<Map<String, Object>> removePushDevice(@RequestBody Map<String, Object> body) {
        push.unregister(body.get("token") == null ? null : body.get("token").toString());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // --- respuestas rápidas (/nombre en el chat)
    @GetMapping("/quick-replies")
    public ResponseEntity<List<Map<String, Object>>> quickReplies() throws BusinessException {
        return ResponseEntity.ok(quickReplies.list());
    }

    @PutMapping("/quick-replies")
    public ResponseEntity<List<Map<String, Object>>> saveQuickReply(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(quickReplies.save(body));
    }

    @PostMapping(value = "/quick-replies/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadQuickReplyPhoto(
            @org.springframework.web.bind.annotation.RequestPart("file") org.springframework.web.multipart.MultipartFile file)
            throws BusinessException {
        return ResponseEntity.ok(quickReplies.uploadPhoto(file));
    }

    @DeleteMapping("/quick-replies/{id}")
    public ResponseEntity<List<Map<String, Object>>> deleteQuickReply(@PathVariable long id) throws BusinessException {
        return ResponseEntity.ok(quickReplies.delete(id));
    }

    // --- contactos y etiquetas
    @GetMapping("/contacts")
    public ResponseEntity<List<Map<String, Object>>> contacts(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) Boolean optInOnly) throws BusinessException {
        return ResponseEntity.ok(admin.contacts(search, tag, optInOnly));
    }

    @PutMapping("/contacts/{id}")
    public ResponseEntity<Map<String, Object>> updateContact(@PathVariable long id, @RequestBody Map<String, Object> body)
            throws BusinessException {
        return ResponseEntity.ok(admin.updateContact(id, body));
    }

    @PostMapping("/contacts/import")
    public ResponseEntity<Map<String, Object>> importContacts(
            @RequestParam(required = false) Integer months,
            @RequestParam(defaultValue = "false") boolean optInOnlineWhatsapp) throws BusinessException {
        return ResponseEntity.ok(admin.importContacts(months, optInOnlineWhatsapp));
    }

    @GetMapping("/tags")
    public ResponseEntity<List<Map<String, Object>>> tags() throws BusinessException {
        return ResponseEntity.ok(admin.tags());
    }

    // --- kioscos: reglas de venta cruzada y garantías
    @GetMapping("/rules")
    public ResponseEntity<List<Map<String, Object>>> rules() throws BusinessException {
        return ResponseEntity.ok(admin.rules());
    }

    @PostMapping("/rules")
    public ResponseEntity<List<Map<String, Object>>> createRule(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(admin.saveRule(null, body));
    }

    @PutMapping("/rules/{id}")
    public ResponseEntity<List<Map<String, Object>>> updateRule(@PathVariable long id, @RequestBody Map<String, Object> body)
            throws BusinessException {
        return ResponseEntity.ok(admin.saveRule(id, body));
    }

    @DeleteMapping("/rules/{id}")
    public ResponseEntity<List<Map<String, Object>>> deleteRule(@PathVariable long id) throws BusinessException {
        return ResponseEntity.ok(admin.deleteRule(id));
    }

    // --- descuentos programados por fechas para los códigos de cliente
    @GetMapping("/code-discounts")
    public ResponseEntity<List<Map<String, Object>>> codeDiscounts() throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(customerCodes.listScheduled());
    }

    @PostMapping("/code-discounts")
    public ResponseEntity<Map<String, Object>> createCodeDiscount(@RequestBody Map<String, Object> body)
            throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(customerCodes.saveScheduled(null, body, guard.currentUserId()));
    }

    @PutMapping("/code-discounts/{id}")
    public ResponseEntity<Map<String, Object>> updateCodeDiscount(@PathVariable long id, @RequestBody Map<String, Object> body)
            throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(customerCodes.saveScheduled(id, body, guard.currentUserId()));
    }

    @DeleteMapping("/code-discounts/{id}")
    public ResponseEntity<List<Map<String, Object>>> deleteCodeDiscount(@PathVariable long id) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(customerCodes.deleteScheduled(id));
    }

    @PostMapping("/warranties/{id}/send")
    public ResponseEntity<List<Map<String, Object>>> resendWarranty(@PathVariable long id) throws BusinessException {
        return ResponseEntity.ok(admin.resendWarranty(id));
    }

    @GetMapping("/warranties")
    public ResponseEntity<List<Map<String, Object>>> warranties(@RequestParam(required = false) String search)
            throws BusinessException {
        return ResponseEntity.ok(admin.warranties(search));
    }

    // --- fotos por color
    @GetMapping("/product-photos")
    public ResponseEntity<List<Map<String, Object>>> productPhotoSummary() throws BusinessException {
        return ResponseEntity.ok(productPhotos.summary());
    }

    @GetMapping("/product-photos/{productId}")
    public ResponseEntity<Map<String, Object>> productPhotos(@PathVariable long productId) throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(productPhotos.detail(productId, botTools.colorsOf(productId)));
    }

    @PostMapping("/product-photos")
    public ResponseEntity<Map<String, Object>> addProductPhoto(@RequestBody Map<String, Object> body) throws BusinessException {
        return ResponseEntity.ok(productPhotos.add(body));
    }

    @PutMapping("/product-photos/photo/{id}/side")
    public ResponseEntity<Void> setProductPhotoSide(@PathVariable long id, @RequestBody Map<String, Object> body) throws BusinessException {
        productPhotos.setSide(id, body);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/product-photos/order")
    public ResponseEntity<Void> reorderProductPhotos(@RequestBody Map<String, Object> body) throws BusinessException {
        productPhotos.reorder(body);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/product-photos/photo/{id}")
    public ResponseEntity<Void> deleteProductPhoto(@PathVariable long id) throws BusinessException {
        productPhotos.delete(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/lookup/products")
    public ResponseEntity<List<Map<String, Object>>> lookupProducts(@RequestParam(required = false) String q,
                                                                    @RequestParam(required = false) Long categoryId)
            throws BusinessException {
        return ResponseEntity.ok(admin.lookupProducts(q, categoryId));
    }

    @GetMapping("/lookup/kiosks")
    public ResponseEntity<List<Map<String, Object>>> lookupKiosks() throws BusinessException {
        return ResponseEntity.ok(admin.lookupKiosks());
    }

    @GetMapping("/lookup/categories")
    public ResponseEntity<List<Map<String, Object>>> lookupCategories() throws BusinessException {
        return ResponseEntity.ok(admin.lookupCategories());
    }

    // --- campañas
    @GetMapping("/campaigns")
    public ResponseEntity<List<Map<String, Object>>> campaigns() throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(campaigns.list());
    }

    @PostMapping("/campaigns")
    public ResponseEntity<Map<String, Object>> createCampaign(@RequestBody Map<String, Object> body) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(campaigns.save(null, body, guard.currentUserId()));
    }

    @PutMapping("/campaigns/{id}")
    public ResponseEntity<Map<String, Object>> updateCampaign(@PathVariable long id, @RequestBody Map<String, Object> body)
            throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(campaigns.save(id, body, guard.currentUserId()));
    }

    @GetMapping("/campaigns/audience")
    public ResponseEntity<Map<String, Object>> audience(
            @RequestParam(required = false) String tags,
            @RequestParam(required = false) String mode) throws BusinessException {
        guard.assertCanView();
        return ResponseEntity.ok(campaigns.audience(tags, mode));
    }

    @PostMapping("/campaigns/{id}/launch")
    public ResponseEntity<Map<String, Object>> launch(@PathVariable long id) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(campaigns.launchNow(id, guard.currentUserId()));
    }

    @PostMapping("/campaigns/{id}/schedule")
    public ResponseEntity<Map<String, Object>> schedule(@PathVariable long id, @RequestBody Map<String, String> body)
            throws BusinessException {
        guard.assertCanEdit();
        String when = body.get("scheduledAt");
        LocalDateTime at;
        try {
            at = when == null || when.isBlank() ? LocalDateTime.now() : LocalDateTime.parse(when.length() == 16 ? when + ":00" : when);
        } catch (Exception ex) {
            throw new BusinessException("Fecha/hora inválida.");
        }
        return ResponseEntity.ok(campaigns.schedule(id, at));
    }

    @PostMapping("/campaigns/{id}/cancel")
    public ResponseEntity<Map<String, Object>> cancelCampaign(@PathVariable long id) throws BusinessException {
        guard.assertCanEdit();
        return ResponseEntity.ok(campaigns.cancel(id));
    }
}
