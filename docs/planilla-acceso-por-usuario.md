# Acceso por cuenta en Planillas

En `/admin/payroll`, cada asignación en `payroll_user_section` permite a una cuenta ver y preparar un grupo. La carga inicial asigna **Kioscos** a `mdelapaz`, **Administración** a `rob.lique` y **Planta** a `gminas`. Para dar acceso completo, se asignan los tres grupos a la cuenta administrativa autorizada usando la sentencia indicada en la migración. Antes de aprobar, numerar cheques, registrar el pago o anular, el servidor comprueba además el permiso de liquidación y el alcance de toda la corrida. [Asignaciones](../scripts/migration-payroll-user-sections.sql)

Kioscos tiene su propia corrida el 15 y a fin de mes. Administración paga en esas mismas fechas y Planta el 5 y el 20. El calendario adelanta los pagos en días inhábiles. Las corridas históricas compartidas se consultan por sección con totales del grupo autorizado. Las cuentas con alcance parcial las ven en modo de consulta. Novedades reconoce los cierres de Kioscos en esas corridas históricas.

## Base de datos

En cada entorno, aplicar `migration-payroll-user-sections.sql` antes de iniciar el backend. La migración separa Kioscos y asigna el acceso por cuenta en una sola transacción. Al reaplicarla, se preservan los grupos y permisos editados después de la primera aplicación. Revisar la asignación resultante antes de habilitar el acceso a la pantalla. [Migración](../scripts/migration-payroll-user-sections.sql)

```sql
SELECT u.username, array_agg(s.pay_group ORDER BY s.pay_group) AS grupos
FROM payroll_user_section s
JOIN users u ON u.id = s.user_id
GROUP BY u.username
ORDER BY u.username;
```

## Contraseña y comprobación

**Preparar**, **Preparar de nuevo** y **Abrir planilla** sobre un borrador solicitan la contraseña de la cuenta activa. La API la valida en `POST /api/payroll/runs` o `POST /api/payroll/runs/{id}/open`. El historial muestra las fechas y el estado de un borrador hasta que se confirma la contraseña. Al abrirlo, el servidor entrega un comprobante válido durante 30 minutos para esa corrida y sesión. La interfaz lo conserva en memoria mientras está abierta y lo envía en `X-Payroll-Draft-Access` para operar el borrador. [Validación de contraseña](../src/main/java/com/fossiles/fossilescorebackend/application/service/PayrollDraftAccess.java)

Comprobar con una cuenta asignada que su calendario y sus exportaciones incluyan únicamente sus datos. Si su único acceso es Planillas, el inicio de sesión la lleva directamente a `/admin/payroll`. Probar una contraseña incorrecta y después la correcta al preparar y al abrir un borrador. Confirmar que una cuenta con los tres grupos pueda abrir cualquiera de ellos con su propia contraseña.

En móvil, comprobar que un error sea visible junto al campo de contraseña y que las acciones del modal sigan disponibles. Con teclado, `Tab` mantiene el foco en el modal, `Enter` envía el formulario y `Escape` devuelve el foco al botón que lo abrió. Las tablas anchas se desplazan dentro de su contenedor.

Las pruebas del backend se ejecutan desde la raíz con `./gradlew test --tests '*Payroll*' --tests '*ManualEmployeeChargeIntegrationTest'`.
