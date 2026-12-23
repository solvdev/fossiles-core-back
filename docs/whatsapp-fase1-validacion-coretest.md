# WhatsApp Fase 1 (kioscos): validación en coretest antes de producción

Fecha: 2026-12-07. Alcance: base WhatsApp, factura y garantía, «combina con», plantillas y capacitación.
Lo de Fase 2 (chatbot, campañas, Facebook e Instagram) va en la misma rama, visible y en paralelo.
En producción arranca apagado por configuración: `AI_ENABLED`, Messenger, Instagram y descuento con código en `false`.
Rama: `feature/whatsapp-fase1-kioscos` (back y front).

**Regla:** nada pasa a producción hasta que todas las pruebas de abajo estén en ✅.

## 0. Cómo está coretest hoy

- Coretest sale de la rama `develop`, base `fosstest`. `release` y `main` no lo actualizan.
- El back de coretest es del 27/11 (1.271.28, `cf36b49`), 64 commits atrás de `release`, **sin** el módulo.
- El front de `develop` tiene una versión del 04/12 de las pantallas de WhatsApp, sin back que las atienda.

## 1. Arreglos antes de subir a coretest (hechos, sin probar en navegador)

- [x] Una compra nueva o una importación ya no borra la BAJA del cliente.
- [x] Permiso para ofertas: casilla en el POS (la factura y garantía siguen automáticas).
- [x] Webhook: rechaza todo si no está configurado el App Secret.
- [x] Fuera la factura de ejemplo «SOLU»: el kiosco de prueba certifica en el ambiente de pruebas de INFILE.
- [x] Factura/garantía y «combina con» nacen apagados; con el envío en OFF no se encola nada automático.
- [x] `sync-prod-db`: la copia queda con WhatsApp en OFF, sin llaves y sin cola.

## Fase 2 en paralelo

- Un webhook por app de Meta: cuando producción reciba los mensajes del PBX, coretest deja de recibirlos.
  Para seguir probando el chatbot hace falta una segunda app de Meta con número de prueba apuntando a coretest.
- Falta construir el horario del bot (lo pide la adenda antes de encenderlo en vivo) y correr las 40 preguntas reales.

## 2. Preparar coretest

- [ ] Refrescar `fosstest` con datos de producción (`/sync-prod-db`; reemplaza la base, guarda respaldo).
- [ ] Correr `scripts/produccion-whatsapp-chatbot/01-antes-del-back-tablas-y-permisos.sql` y luego el 02 en `fosstest`.
- [ ] Merge a `develop` (back y front): `release` + rama de Fase 1.
- [ ] Confirmar versión nueva en `https://coretest.fossilescorp.com/api/public/version`.
- [ ] Confirmar que coretest tiene las credenciales de pruebas de INFILE.
- [ ] Marcar un kiosco como kiosco de prueba (`pos_test_mode`).
- [ ] Configuración: modo **TEST**, números de prueba, token, App Secret, `phone_number_id`,
      URL pública `https://coretest.fossilescorp.com`.
- [ ] Webhook de Meta → `https://coretest.fossilescorp.com/api/public/whatsapp/webhook`
      (campos `messages` y `smb_message_echoes`).

## 3. Plantillas en Meta (enviar a aprobación ya)

El botón de la plantilla lleva el dominio fijo, así que hacen falta dos plantillas de factura.

| Plantilla | Categoría | Botón «Ver Factura» (URL dinámica) |
|---|---|---|
| `factura_garantia_pruebas` | Utilidad | `https://coretest.fossilescorp.com/api/public/whatsapp/garantia/{{1}}` |
| `factura_garantia` | Utilidad | `https://core.fossilescorp.com/api/public/whatsapp/garantia/{{1}}` |
| `oferta_combina` | Marketing | sin botón |

Idioma: español (`es`).

Texto de factura (las dos), 5 variables:

```
¡Hola {{1}}! 😊
Gracias por comprar en *Fossiles*.

🧾 *Factura:* {{2}}
💰 *Total:* {{3}}
🛡️ *Garantía hasta:* {{4}}
🔑 *Tu código de cliente:* {{5}}

👉 Mira tu factura y tu garantía aquí. Con tu código reclamas la garantía sin la factura impresa.

Guarda este mensaje por si lo necesitas. ¡Que lo disfrutes! 💛
```

Texto de `oferta_combina`, 4 variables:

```
¡Hola {{1}}! 👋
Esperamos que estés disfrutando tu {{2}} 😊

Encontramos algo que combina perfecto con lo que te llevaste 👇
🛍️ *{{3}}*
🎁 *Solo para ti:* {{4}}

¿Te lo apartamos? Responde *SÍ* y te ayudamos, o pasa por cualquier kiosco Fossiles 💛

Si no quieres recibir ofertas, responde BAJA.
```

## 4. Pruebas en coretest

| # | Flujo | Resultado esperado | ✅ |
|---|---|---|---|
| 1 | Venta con celular de prueba y factura certificada | Llega el mensaje; el botón abre la garantía y la factura | |
| 2 | Venta sin celular | La venta sale igual; nada en la bitácora | |
| 3 | Venta con celular que no está en la lista de prueba | Queda OMITIDO; no sale nada | |
| 4 | Venta a CF sin nombre | Saludo correcto | |
| 5 | FEL falla y se certifica después | No sale al fallar; al certificar sale una sola vez | |
| 6 | Reintentar o recertificar | No duplica mensajes | |
| 7 | Anular la venta o la factura | Garantía ANULADA; oferta pendiente cancelada | |
| 8 | Regla «combina con» + venta que aplica | Oferta programada al día y hora configurados; sale con «Enviar ahora» | |
| 9 | Venta que ya incluye el producto ofrecido | No se ofrece | |
| 10 | Venta sin marcar la casilla de ofertas | Recibe factura; la oferta queda OMITIDA | |
| 11 | Cliente responde BAJA y vuelve a comprar | Sigue sin recibir ofertas | |
| 12 | Cliente escribe «hola» | Se ve en Conversaciones; nadie responde solo (bot apagado) | |
| 13 | Asesora contesta desde la app de WhatsApp Business | Aparece en la conversación | |
| 14 | Respuesta manual desde el sistema | Llega al cliente | |
| 15 | Plantilla mal escrita o token malo | FALLIDO con el motivo; el reintento funciona al corregir | |
| 16 | Modo OFF con ventas, luego TEST | No sale nada en OFF y no se dispara una avalancha | |
| 17 | Buscar garantía en el POS por código y por celular | Encuentra la venta y la vigencia | |
| 18 | Usuario sin permiso `MARKETING.WHATSAPP.VER` | No ve el módulo | |
| 19 | Llamar al webhook sin firma | 401 | |
| 20 | POS normal: promociones, anulación, cambio, cierre de caja | Igual que antes | |
| 21 | Venta en línea: pantalla de ventas | Igual que antes; el panel del bot solo aparece si hay pedidos | |

Quién valida: yo (técnico) las 21; encargadas y administración las 1, 2, 4, 7, 12, 13 y 17 en un kiosco de prueba.

## 5. Paso a producción (solo con todo en ✅)

- [ ] Respaldo de la base de producción.
- [ ] SQL 01 en producción **antes** del back, luego el 02.
- [ ] PR de la rama de Fase 1 a `release` (`feat:`), back y front; promoción a `main`.
- [ ] Desplegar fuera del horario de kioscos.
- [ ] Configurar en producción: token, App Secret, URL pública; webhook de Meta apuntando a `core.fossilescorp.com`.
- [ ] Modo TEST en producción: una venta real de punta a punta con un número propio.
- [ ] LIVE con solo factura y garantía. Vigilar bitácora y calidad del número 2 o 3 días.
- [ ] Encender «combina con» y dar la capacitación.

## Del cliente

- Acceso a WhatsApp Business del PBX (+502 2462 5700) y al administrador comercial de Meta.
- Método de pago en Meta a nombre de Fossiles.
- Persona de contacto que apruebe plantillas y entregas.
- Reglas «combina con»: qué se ofrece al comprar qué, con qué beneficio y a los cuántos días.
- Meses de garantía y confirmación de quién contesta cuando un cliente responda «SÍ».
