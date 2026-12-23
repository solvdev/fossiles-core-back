# Paso a producción: WhatsApp y Chatbot

Rama `feature/remarketing-chatbot-demo`. Estos son todos los SQL que necesita el módulo. El front no tiene SQL.

## Orden

| # | Script | Cuándo | Qué hace |
|---|--------|--------|----------|
| 1 | `01-antes-del-back-tablas-y-permisos.sql` | **Antes** de desplegar el back | Crea las 10 tablas `wa_*` con sus índices (incluye `wa_ai_usage`, las columnas `wa_contact.bot_paused_until` y `blocked_at` y el índice único de mensajes entrantes), deja el modo de envío en `OFF` y da los permisos `MARKETING.WHATSAPP.VER` / `EDITAR` a los roles de administración. |
| 2 | `02-despues-verificar.sql` | Después del 1 (o del deploy) | Solo lectura. Debe dar 10 tablas, `pausa_asesora = 1`, `bloqueo = 1`, `indice_unico = 1`, 2 permisos, al menos 1 rol y modo `OFF`. |
| 5 | `05-codigo-unico-y-descuentos-programados.sql` | **Antes** del back que trae el código único | El código pasa a ser del cliente (`wa_contact.customer_code`, uno por celular; los clientes que ya compraron se quedan con el de su primera venta), quita el índice único de `wa_warranty.code` y crea `wa_code_discount` / `wa_code_discount_target` (descuentos programados por fechas). Sin correrlo, el back sigue generando un código por venta. |
| 6 | `06-anio-de-nacimiento.sql` | **Antes** del back que guarda el año | Agrega `wa_contact.birth_year` (año de nacimiento, para llevar registro de edades). Sin correrlo, el back sigue funcionando y solo no guarda el año. |
| 7 | `07-reclamos-de-garantia.sql` | **Antes** del back que registra reclamos | Crea `wa_warranty_claim` (reclamos de garantía atendidos en kiosco). Sin correrlo, Garantías sigue igual y no aparece «Registrar reclamo». |
| 8 | `08-documentos-del-bot.sql` | **Antes** del back que lee documentos | Crea `wa_bot_document` (preguntas frecuentes y habilidades que se suben en Configuración > Documentos del bot). Sin correrlo, el bot sigue igual y la pantalla avisa que falta. |
| 9 | `09-fotos-por-lado.sql` | Antes o después del back | Agrega `side` a `wa_product_photo` (qué lado muestra cada foto). Sin correrlo, las fotos siguen igual pero no se pueden marcar por lado. |
| 10 | `10-respuestas-rapidas-y-venta-desde-chat.sql` | **Antes** del back con venta desde el chat | Crea `wa_quick_reply` (respuestas rápidas con `/nombre`) y agrega a `wa_order` quién hizo la venta, de qué mensaje vino, el código y el descuento. Sin correrlo, el chat sigue igual y avisa al guardar. |
| 12 | `12-fotos-en-respuestas-rapidas.sql` | Antes o después del back | Agrega `photos` a `wa_quick_reply` (fotos de cada respuesta rápida, un enlace por línea). Sin correrlo, las respuestas siguen siendo solo texto y al agregar una foto avisa que falta. |

Los dos se pueden correr más de una vez sin problema (en local y fosstest basta volver a correr el 1 para tomar lo nuevo): el 1 usa `IF NOT EXISTS` y `NOT EXISTS`, todo dentro de `BEGIN … COMMIT`.
Si el back sube sin el script 1, el módulo queda apagado y el resto del sistema funciona igual.

## Después del deploy (desde la pantalla, no por SQL)

En Marketing > WhatsApp y Chatbot > Configuración:

1. Token de Meta, `phone_number_id` de kioscos y de venta en línea (PBX), y la llave de la IA.
2. Webhook de Meta apuntando a `https://<dominio-del-back>/api/public/whatsapp/webhook`, con los campos **messages** y **smb_message_echoes** suscritos. El segundo trae lo que las asesoras contestan desde la app de WhatsApp Business (número en coexistencia): así se ve en la conversación y el bot se calla en ese chat los minutos de «Minutos que el bot se calla cuando contesta una asesora».
3. Precio del modelo de IA (US$ por millón de tokens de entrada y salida) para ver el costo en Resultados.
4. Formulario de pedido, información de la tienda y temas (guía de tallas, cuentas, términos) con sus fotos.
5. Modo de envío: dejarlo en **TEST** con los números de prueba. Pasar a **LIVE** solo cuando se decida que el bot conteste a clientes reales.

Las plantillas `factura_garantia` y `oferta_combina` tienen que estar aprobadas en Meta antes de usar factura + garantía o remarketing.

### Facebook Messenger e Instagram (opcional)

Usan la misma app de Meta, la misma URL del webhook y el mismo App Secret. Configuración > «Facebook e Instagram»:

1. En la app de Meta: agregar los productos Messenger e Instagram; conectar la página y la cuenta profesional de Instagram (ligada a la página).
2. Webhooks, objeto **Page**: misma URL y verify token; campos `messages`, `messaging_postbacks`, `message_echoes`, `message_deliveries`, `message_reads`. Objeto **Instagram**: `messages`, `messaging_postbacks`. Suscribir la página a la app.
3. En la cuenta de Instagram: permitir el acceso a mensajes por herramientas conectadas.
4. Pegar id de la página, id de Instagram, id de la app y el token permanente de la página; «Probar conexión».
5. Permisos `pages_messaging`, `pages_manage_metadata`, `instagram_basic`, `instagram_manage_messages` (y Human Agent para contestar hasta 7 días). Sin App Review aprobado solo responde a cuentas con rol en la app.
6. Encender cada red. En modo TEST, agregar el cliente de prueba como `fb:<id>` / `ig:<id>` en los números de prueba (el id sale en Conversaciones).

Esos clientes no traen celular: el bot se lo pide para el pedido y desde ahí se ligan sus compras. No reciben campañas ni plantillas (son solo de WhatsApp).

## Para quitarlo (si hiciera falta)

No hay script de reversa: las tablas `wa_*` son nuevas y nada más del sistema depende de ellas. Con apagar el modo de envío (`OFF`) el módulo deja de mandar mensajes.
