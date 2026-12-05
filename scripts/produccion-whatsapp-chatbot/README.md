# Paso a producción: WhatsApp y Chatbot

Rama `feature/remarketing-chatbot-demo`. Estos son todos los SQL que necesita el módulo. El front no tiene SQL.

## Orden

| # | Script | Cuándo | Qué hace |
|---|--------|--------|----------|
| 1 | `01-antes-del-back-tablas-y-permisos.sql` | **Antes** de desplegar el back | Crea las 7 tablas `wa_*` con sus índices, deja el modo de envío en `OFF` y da los permisos `MARKETING.WHATSAPP.VER` / `EDITAR` a los roles de administración. |
| 2 | `02-despues-verificar.sql` | Después del 1 (o del deploy) | Solo lectura. Debe dar 7 tablas, 2 permisos, al menos 1 rol y modo `OFF`. |

Los dos se pueden correr más de una vez sin problema: el 1 usa `IF NOT EXISTS` y `NOT EXISTS`, todo dentro de `BEGIN … COMMIT`.
Si el back sube sin el script 1, el módulo queda apagado y el resto del sistema funciona igual.

## Después del deploy (desde la pantalla, no por SQL)

En Marketing > WhatsApp y Chatbot > Configuración:

1. Token de Meta, `phone_number_id` de kioscos y de venta en línea (PBX), y la llave de la IA.
2. Webhook de Meta apuntando a `https://<dominio-del-back>/api/public/whatsapp/webhook`, con el campo **messages** suscrito.
3. Formulario de pedido, información de la tienda y temas (guía de tallas, cuentas, términos) con sus fotos.
4. Modo de envío: dejarlo en **TEST** con los números de prueba. Pasar a **LIVE** solo cuando se decida que el bot conteste a clientes reales.

Las plantillas `factura_garantia` y `oferta_combina` tienen que estar aprobadas en Meta antes de usar factura + garantía o remarketing.

## Para quitarlo (si hiciera falta)

No hay script de reversa: las tablas `wa_*` son nuevas y nada más del sistema depende de ellas. Con apagar el modo de envío (`OFF`) el módulo deja de mandar mensajes.
