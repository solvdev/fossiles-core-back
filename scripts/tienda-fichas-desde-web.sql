-- Tienda en línea: fichas precargadas con el departamento, la sección y la descripción de la página web actual.
-- Correr DESPUÉS de migration-tienda-en-linea.sql. Quedan SIN publicar: se publican en Marketing > Tienda en línea.
-- Se puede correr varias veces: no toca los productos que ya tienen ficha.

BEGIN;

CREATE TEMP TABLE tmp_ficha (codigo text, departamento text, seccion text, grupo text, descripcion text, orden int, codigo_viejo text) ON COMMIT DROP;

INSERT INTO tmp_ficha VALUES
('B-18', 'DAMAS', 'billeteras', 'Checkbook', 'Billetera para dama, elaborada en 100% cuero con textura flora. Contiene múltiples divisiones interiores para identificacion, documentos, tarjetas y billetes.
Medidas: 19cm de ancho por 9 cm de alto.', 0, '1005DT'),
('B-49', 'DAMAS', 'billeteras', 'Checkbook', 'Billetera para dama 100% cuero', 2, 'grecia'),
('B-19', 'DAMAS', 'billeteras', 'Checkbook', 'Billetera para dama elaborada en 100% cuero. Contiene varias divisiones interiores para billetes, monedas, tarjetas e identificación.', 3, '1010'),
('P-3', 'DAMAS', 'billeteras', 'Checkbook', 'Ideal para las personas que gustan de una billetera con clase y que además sea espaciosa y ordenada, Marisol tiene múltiples compartimentos que resultan muy útiles para ordenar tarjetas, billetes y papelería. Capacidad para ocho tarjetas.', 4, '1006'),
('B-55-D', 'DAMAS', 'billeteras', 'Checkbook', 'Billetera elaborada en cuero con textura floral
Medidas 10.5 cm ancho x 9.5 cm alto', 5, 'maverik'),
('B-11', 'DAMAS', 'billeteras', 'Checkbook', 'Billetera de dama en color Cafe', 6, '1003D'),
('B-35', 'DAMAS', 'billeteras', 'Checkbook', 'Medidas: 19 cm de ancho por 9 cm de alto y 2 cm de fuelle.', 7, '1013'),
('B-3', 'DAMAS', 'billeteras', 'Checkbook', NULL, 8, '1204D'),
('B-60', 'DAMAS', 'billeteras', 'Multifunción', 'NUEVA !!! billetera de dama Alessandra elaborada en cuero.
Medidas 18.5 cm x 10 cm ancho.', 9, 'alessand'),
('B-36', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera dama con zipper en color cafe', 10, '1014'),
('B-45', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera multifuncional con portacelular, ranuras para 8 tarjetas y 2 ventanas para fotos. Cuenta con correa ajustable para usar al hombro o cruzada. Color Beige con textura floral.
Medidas: 21 cm de Ancho por 12 cm de Alto', 11, '2021AMB'),
('B-59', 'DAMAS', 'billeteras', 'Multifunción', 'NUEVA !!! billetera para dama Anika, elaborada en 100% cuero genuino.
Medidas: 9.5 cm x 12.5 cm alto.', 12, 'anika'),
('B-57', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera de dama 100% cuero genuino.
Medidas: 19 cm ancho x 10.5 cm de alto (cerrada)', 13, 'florenci'),
('B-51', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera para dama elaborada en 100% cuero Genuino Color Negro.
Medidas 11cm de ancho por 8 cm de alto.', 14, 'iliana'),
('B-46', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera Multifuncional con espacio para porta celular, 10 tarjetas, 1 portaretrato, monedero y portalapicero. Color Negro
Medidas: 21 cm de Ancho por 12 cm de Alto', 15, '2021JOH'),
('MO-1', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera doble, espacio para 4 tarjetas, compartimento frontal con cierre de broche.
Medidas: 17cm ancho, 10cm alto.', 16, '3519'),
('P-6', 'DAMAS', 'billeteras', 'Multifunción', 'Portachequera para dama', 17, '1404'),
('B-62D', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera de dama 100% cuero Genuino.
Medidias 8.5 cm ancho x 9.5 cm alto (cerrado)', 18, 'slide'),
('B-39', 'DAMAS', 'billeteras', 'Multifunción', 'Billetera detalle de piel con motivo floral.
Medidas: 15 cm de ancho por 9. 5 cm de alto. Varios compartimientos interiores para tarjetas, billetes y monedas.', 19, '1015'),
('B-54', 'DAMAS', 'billeteras', 'Triple', 'Billetera de dama 100% cuero.
Medidas 9cm ancho x 11.5 cm alto.', 20, 'angie'),
('B-52', 'DAMAS', 'billeteras', 'Triple', 'Billetera para dama elaborada en 100% cuero. Cuenta con espacio para tarjetas, billetes y portarretrato. Color Whisky
Medidas 8 cm ancho 10 cm alto.', 21, 'aranza'),
('B-23-1', 'DAMAS', 'billeteras', 'Triple', 'Medidas: 21 cm de ancho por 11 cm de alto y 3 cm de fuelle.', 22, '1011'),
('B-23-2', 'DAMAS', 'billeteras', 'Triple', 'Diseño Megan color Cafe', 24, '1011D'),
('BD-28', 'DAMAS', 'bolsos', 'Casual', 'Bolso de dama elaborado en 100% cuero color Negro combinado con Whisky
Medidas 12.5 cm ancho por 17.5 cm alto y 7 cm profundidad.', 25, 'angela'),
('BT-1', 'DAMAS', 'bolsos', 'Casual', 'Medidas: 26 cm ancho por 20 cm de alto.', 26, '2065D'),
('BT-8', 'DAMAS', 'bolsos', 'Casual', 'Bolso tipo cruzado, con asa de cuero ajustable y cierre de broche metálico.
17.5 x 18 x 8.5cm (Alto x Ancho x Fondo)', 27, '2080'),
('BO-CAM', 'DAMAS', 'bolsos', 'Casual', 'Bolso de dama Elaborado en Cuero. Color Whisky', 28, 'camila'),
('BT-10', 'DAMAS', 'bolsos', 'Casual', 'Bolso para dama con detalle de cuero floral y asas ajustables de cadena
Medidas: 20 cm de ancho por 18 cm de alto y 6 cm de fuelle.', 29, '2083'),
('BT-3', 'DAMAS', 'bolsos', 'Casual', 'Medidas: 20 cm ancho por 24 cm de alto.', 30, '2066D'),
('BT-5', 'DAMAS', 'bolsos', 'Casual', 'Bolso Jimena color negro con Diseño Jade.
Manos Libres Medidas: 20 cm ancho por 28 cm de alto y 4.5 cm de fondo.', 31, '2014DJ'),
('BT-2', 'DAMAS', 'bolsos', 'Casual', 'Bolso cruzado de cuero en color Whisky, con diseño perforado en la parte frontal. Cuenta con correa ajustable, bolsillo con cierre y tapa con broche. Práctico, ligero y perfecto para el uso diario.
Medidas: 22 cm ancho por 25 cm de alto.', 32, '2028D'),
('BD-8', 'DAMAS', 'bolsos', 'Casual', 'Bolso para dama elaborado en cuero liso y detalle de cuero con motivo floral en el fuelle.
Medidas: 35 cm de ancho por 30 cm de alto y 9 cm de fuelle. Cuenta con dos compartimientos interiores y uno exterior.', 33, '2081'),
('BT-9', 'DAMAS', 'bolsos', 'Casual', 'Bolso Color Coñac de estilo retro en material tipo cuero, con cierre frontal de broche. Incluye asa superior y correa ajustable para llevarlo como bolso colgante. Ligero, práctico y perfecto para el uso diario.
Medidas: 27 cm de ancho por 20 cm de alto y 8 cm de fondo.', 34, '2072'),
('BD-11', 'DAMAS', 'bolsos', 'Casual', 'Medidas: 33 cm de ancho por 22 cm de alto y 16 cm de fondo.', 35, '2070D'),
('BT-4', 'DAMAS', 'bolsos', 'Casual', 'Medidas: 26 cm de ancho por 18 cm de alto y 11 cm de fuelle.', 36, '2071'),
('BD-16', 'DAMAS', 'bolsos', 'Casual', 'Tamaño 17 pulgadas de ancho por 11.5 pulgadas de alto.', 37, '2074'),
('BD-1', 'DAMAS', 'bolsos', 'Formal', 'Medida: 36cm ancho x 27cm de alto.', 38, '1905D'),
('BD-25', 'DAMAS', 'bolsos', 'Formal', 'Elegantes accesorios en dorado Dos compartimientos independientes para una mejor organización Zíper en la parte trasera para mayor seguridad Úsalo como prefieras: en la mano, al hombro o cruzado con su correa ajustable.
Medidas: 14 cm de alto × 25 cm de ancho × 10 cm de fondo', 39, 'ana26'),
('BD-23', 'DAMAS', 'bolsos', 'Formal', 'Elaborado en 100% cuero Elegantes accesorios en dorado Dos compartimientos independientes para una mejor organización
Medidas: 21 cm de alto × 33 cm de ancho × 9 cm de fondo', 40, 'anahi'),
('BD-24', 'DAMAS', 'bolsos', 'Formal', 'Bolso de dama elaborado en 100% cuero color Whisky
Medidas 18 cm alto por 28 cm antho', 41, 'bandrea'),
('BD-21', 'DAMAS', 'bolsos', 'Formal', 'Es un bolso de diseño elegante y estructurado, de forma rectangular con estilo tipo bowling bag. Está elaborado en material que imita cuero, de color negro con un acabado liso y moderno.
24.5 cm ancho por 21 cm alto y 12.5 cm profundidad', 42, 'adriana'),
('BD-6', 'DAMAS', 'bolsos', 'Formal', 'Medidas 20 cm de ancho por 13 cm de alto.', 43, '2078'),
('BD-2', 'DAMAS', 'bolsos', 'Formal', 'Medidas 32 cm de ancho por 30 de alto con 11 cm de fondo.', 44, '2050D'),
('BD-3', 'DAMAS', 'bolsos', 'Formal', 'Medidas: 40 cm de ancho por 26 cm de alto.', 45, '1903'),
('BD-26', 'DAMAS', 'bolsos', 'Formal', 'El nuevo Bolso Fátima está diseñado para la mujer que busca un accesorio sofisticado y funcional para acompañarla en cada momento del día. Diseño versátil y elegante Color Whisky
Medidas: 15 cm de alto x 40 cm de ancho', 46, 'fatima'),
('BD-7', 'DAMAS', 'bolsos', 'Formal', 'Medidas 45.5cm de ancho por 26cm de alto.', 47, '2030D'),
('BD-9', 'DAMAS', 'bolsos', 'Formal', 'Bolso color Negro. Bolso de mano o de manos libres.
Medidas: 38 cm de ancho por 23 cm de alto.', 48, '2077'),
('BD-10', 'DAMAS', 'bolsos', 'Formal', 'Medidas 30 cm de ancho por 20 cm de alto con 11 cm de ancho. Compartimentos internos: bolso con zipper, dos bolsillos y 3 porta tarjetas.', 49, '2062F'),
('BD-27', 'DAMAS', 'bolsos', 'Formal', 'Presentamos el Bolso Tania, un diseño pensado para acompañarte con sofisticación y practicidad en cada ocasión. - Herrajes y zipper en dorado - 3 compartimientos para mantener todo organizado - Color Negro
Medidas: 23 cm de ancho × 22 cm de alto', 50, 'tania'),
('BD-14', 'DAMAS', 'bolsos', 'Formal', 'Medidas 33 cm de ancho por 33 de alto con 12 cm de fondo.', 51, '2060D'),
('BD-15', 'DAMAS', 'bolsos', 'Formal', '35cm ancho, 22cm alto.', 52, '2003D'),
('BD-17', 'DAMAS', 'bolsos', 'Formal', 'Medidas 29 cm de ancho por 26 de alto con 13 cm de fondo.', 53, '2073'),
('BD-18', 'DAMAS', 'bolsos', 'Formal', 'Medidas 35 cm de ancho por 31 de alto.', 54, '2040D'),
('FOSS-37', 'DAMAS', 'cinchos', 'Casual', 'Cincho de Dama Color Negro 100% cuero
Tallas de la 32 a la 42', 55, '2020104'),
('FOSS-35', 'DAMAS', 'cinchos', 'Casual', 'Cincho de Dama Casual Color Negro 100% cuero
Tallas de la 32 a la 42', 56, '2020102'),
('FOSS-38', 'DAMAS', 'cinchos', 'Casual', 'Cincho de Dama color Negro 100% cuero
Tallas de la 32 a la 42', 57, '2020103'),
('FOSS-33', 'DAMAS', 'cinchos', 'Reversible', 'Cincho de Dama Reversible en color negro y cafe
Tallas 28 a la 42', 58, '2051'),
('FOSS-36', 'DAMAS', 'cinchos', 'Reversible', 'Cincho de Dama Reversible en color Negro / Cafe
Tallas de la 32 a la 42', 59, '2020101'),
('CM-2', 'DAMAS', 'cosmetiqueras', 'Accesorios', 'Medidas: 12 cm de alto por 14cm de ancho en parte inferior y 18 cm en la parte superior.', 60, '2102DS'),
('CM-1', 'DAMAS', 'cosmetiqueras', 'Accesorios', 'Medidas 16 cm de alto por 18 cm de ancho en la parte inferior y 22 cm en la parte superior.', 61, '2208DS'),
('CM-3', 'DAMAS', 'cosmetiqueras', 'Accesorios', 'Cosmetiquera en piel y Diseño Perforado
20 cm de ancho por 12 cm de alto.', 62, '2105D'),
('CM-4', 'DAMAS', 'cosmetiqueras', 'Accesorios', 'Medidas, 22 cm de ancho por 17cm de alto y 5 cm de fondo.', 64, '2209'),
('CM-5', 'DAMAS', 'cosmetiqueras', 'Accesorios', NULL, 65, '2207'),
('CM-6', 'DAMAS', 'cosmetiqueras', 'Accesorios', 'Cosmetiquera en cuero negro.', 66, '2104C'),
('MO-2', 'DAMAS', 'monederos', 'Accesorios', 'Monedero de Dama minimalista con un compratimento en cuero genuino', 67, '2701'),
('MO-3', 'DAMAS', 'monederos', 'Accesorios', 'monedero compacto elaborado en cuero.
Interior: Tela. Exterior: Piel.', 68, '2713'),
('MO-4', 'DAMAS', 'monederos', 'Accesorios', NULL, 69, '2704'),
('MO-5', 'DAMAS', 'monederos', 'Accesorios', NULL, 70, '2705'),
('MO-6', 'DAMAS', 'monederos', 'Accesorios', 'Útil, práctico y espacioso monedero, elaborado en cuero, con diseño elegante y clásico.
Frente: Compartimento asegurado con broche. Reverso: Compartimento con cubierta plástica transparente
Extras: Colgador de mano.', 71, '2702'),
('LL-6', 'DAMAS', 'monederos', 'Accesorios', NULL, 73, '3505'),
('MO-8', 'DAMAS', 'monederos', 'Accesorios', 'Espacioso monedero para dama, elaborado en 100% cuero.', 74, '2708P'),
('MF-1', 'DAMAS', 'maletines', 'Formal', 'Elegante atache para caballero elaborado en 100% cuero. Cuenta con multiples espacios interiores para documentos y dos espacios exteriores. Correa desmontable.
Medidas: 39 cm de ancho por 29 cm de ancho y 8 cm de fuelle.', 75, '3207'),
('MF-3', 'DAMAS', 'maletines', 'Formal', 'Medidas: 29 cm de alto, 38 cm de ancho y 7 cm de fondo. Cuenta con 2 compartimentos', 76, '4220P'),
('ML-10', 'DAMAS', 'maletines', 'Formal', 'Mochila Elaborada en 100% cuero. Color Negro Cuenta con dos compartimientos internos y uno externo
Medidas: 40 cm de Ancho por 42 cm de Alto y 11.5 cm de profundidad.', 77, '2021MOCH'),
('MF-2', 'DAMAS', 'maletines', 'Formal', 'Maletin Ejecutivo 100% cuero. Color negro
Medidas: 28.5cm de alto por 37cm de ancho y 9cm de fondo. Con 2 compartimentos externos y 4 internos.', 78, '4219'),
('LL-1', 'DAMAS', 'accesorios', 'Accesorios', 'Llavero Multifuncion elaborado en 100% cuero.', 79, '1821'),
('LL-3', 'DAMAS', 'accesorios', 'Accesorios', NULL, 80, '1817'),
('LL-5', 'DAMAS', 'accesorios', 'Accesorios', 'Llavero Multifuncion elaborado en 100% cuero.', 81, '1820'),
('LL-11', 'DAMAS', 'accesorios', 'Llaveros', 'Llavero para dama elaborado en piel con detalle floral.', 84, '1822'),
('LL-7', 'DAMAS', 'accesorios', 'Llaveros', NULL, 85, '1811'),
('PL-2', 'DAMAS', 'accesorios', 'Pulseras', 'Pulsera Negra de 100% Cuero Genuino', 86, '3605'),
('PL-3', 'DAMAS', 'accesorios', 'Pulseras', 'Pulsera Negra de 100% Cuero Genuino', 87, '3604'),
('PL-1', 'DAMAS', 'accesorios', 'Pulseras', 'Pulsera en cuero negro con Diseño de flor, adaptable para dos Tamaños', 88, '3608'),
('PL-4', 'DAMAS', 'accesorios', 'Pulseras', 'Pulsera Café de 100% Cuero Genuino estilo moderno', 89, '3606'),
('AC-3', 'DAMAS', 'accesorios', 'Varios', 'Cangurera elaborada en 100% cuero, para utilizar en la cintura o cruzada. Cuenta con 3 compartimientos.
Medidas 17 cm de ancho por 12 cm de alto.', 90, 'aramis'),
('AC-4', 'DAMAS', 'accesorios', 'Varios', 'Nueva Cangurera Della 100% cuero.
Medidas: 21 cm de Ancho por 12 cm de Alto.', 91, 'della'),
('AC-2', 'DAMAS', 'accesorios', 'Varios', 'Cuenta con dos bolsillos frontales de rápido acceso, dos compartimentos asegurados con cremallera y bolsa en la parte de atrás. Cinturón ajustable.
Útil cangurera de gran capacidad, ideal para viaje. Alto: 15 cm, Ancho: 25 cm, Grosor: 11 cm.', 92, '3520D'),
('AC-1', 'DAMAS', 'accesorios', 'Varios', NULL, 93, '3508D'),
('AC-5', 'DAMAS', 'accesorios', 'Varios', 'Estuche de viaje, ideal para guardar Articulos personales.
Medidas: 24 cm de ancho por 14 cm de alto y con 12 cm de fuelle.', 94, '3202'),
('AC-16', 'DAMAS', 'accesorios', 'Varios', 'Medidas 25 cm de ancho por 15 cm de alto con 10 cm de fondo.', 95, 'nahomi'),
('AC-6', 'DAMAS', 'accesorios', 'Varios', 'Medidas 25 cm de ancho por 15 cm de alto con 10 cm de fondo.', 96, '3206'),
('AC-13', 'DAMAS', 'accesorios', 'Varios', 'Gabacha elaborada en 100% cuero. Color Negro
Medidas: 80 cm de Alto por 70 cm de Ancho', 97, '2021GAB'),
('AC-11', 'DAMAS', 'accesorios', 'Varios', 'Medidas 23 ancho por 14 cm alto', 98, '3507P'),
('AC-10', 'DAMAS', 'accesorios', 'Varios', 'Piernera elaborada en 100% cuero. Ideal para motoristas que desean llevar todos sus accesorios de manera comoda
Medidas: 17 cm de Ancho por 22cm de Alto.', 99, '2021PIER'),
('AC-9', 'DAMAS', 'accesorios', 'Viaje', 'Porta pasaporte elaborado en cuero, interior con divisiones para tarjetas.', 100, '3503'),
('FOSS-19', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho para caballero Color Cafe 100% cuero.', 101, '0320'),
('FOSS-40', 'CABALLEROS', 'cinchos', 'Casual', NULL, 102, '3111'),
('FOSS-4', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho elaborado en 100% cuero.
Tallas 32-42', 103, 'FOS04'),
('FOSS-30', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho Casual Color Cafe 100% cuero.
Tallas 32 a la 42', 106, '3231'),
('FOSS-23', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho elaborado en 100% cuero.
Tallas 32-42', 107, 'FOS23'),
('FOSS-20', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho elaborado en 100% cuero.
Tallas 32-42', 108, 'FOS20'),
('FOSS-5', 'CABALLEROS', 'cinchos', 'Casual', NULL, 109, 'FOS05'),
('FOSS-3', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho elaborado en 100% cuero.
Tallas 32-42', 110, 'FOS03'),
('FOSS-22', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho elaborado en 100% cuero.
Tallas 32-42', 111, 'FOS22'),
('353', 'CABALLEROS', 'cinchos', 'Casual', NULL, 113, '5081'),
('FOSS-21', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho elaborado en 100% cuero.
Tallas 32-42', 114, 'FOS21'),
('FOSS-28', 'CABALLEROS', 'cinchos', 'Casual', 'Cincho casual para caballero.', 115, '3171'),
('FOSS-15', 'CABALLEROS', 'cinchos', 'Reversible', 'Cincho con hebilla reversible, estilo elegante y formal perfecto para ocasiones especiales y el trabajo.
Cuero y metal cromado.', 116, '1181'),
('FOSS-6', 'CABALLEROS', 'cinchos', 'Reversible', NULL, 117, '0122'),
('FOSS-7', 'CABALLEROS', 'cinchos', 'Reversible', NULL, 118, '0123'),
('FOSS-18', 'CABALLEROS', 'cinchos', 'Reversible', 'Cincho elaborado en 100% cuero. Hebilla reversible en color negro/cafe', 119, '0121'),
('FOSS-9', 'CABALLEROS', 'cinchos', 'Reversible', 'Cincho con hebilla reversible, estilo elegante y formal perfecto para ocasiones especiales y el trabajo.', 120, '1161'),
('AM-4', 'CABALLEROS', 'billeteras', NULL, 'Billetera Estilo Minimalista elaborada en 100% cuero. Color Negro', 123, '202001'),
('AM-6', 'CABALLEROS', 'billeteras', NULL, 'Billetera Estilo Minimalista elaborada en 100% cuero.', 124, '202002'),
('AM-1', 'CABALLEROS', 'billeteras', NULL, 'Billetera minimalista tarjetero color Negro
Elaborados en 100% cuero', 125, 'CB-01'),
('B-62H', 'CABALLEROS', 'billeteras', NULL, 'Billetera de caballero 100% cuero Genuino.
Medidias 8.5 cm ancho x 9.5 cm alto (cerrado)', 126, 'slide'),
('B-27', 'CABALLEROS', 'billeteras', 'Casual', 'Billetera triple, cierre con broche de seguridad, capacidad para 7 tarjetas, porta-retrato, billetera y compartimento con cierre de zipper interno. Color Coñac
Medidas: 11.5cm de Ancho por 9.5cm de Alto.', 127, '0918'),
('B-47', 'CABALLEROS', 'billeteras', 'Casual', 'Billetera 100% cuero, color Negro. Cuenta con 5 compartimientos para tarjetas, 1 porta retrato, 2 compartimientos para billetes, y porta celular con ventana para visualizaci
Medidas: 10 cm de ancho por 21 cm de alto.', 128, '2021FRAN'),
('B-30', 'CABALLEROS', 'billeteras', 'Casual', 'Billetera para caballero triple, cierre con broche de seguridad, capacidad para 15 tarjetas, 2 porta-carnét, 1 porta-retrato y 4 espacios para billetes. Color Negro
Medidas: 19 cm alto por 10 cm ancho.', 129, '0917'),
('B-1', 'CABALLEROS', 'billeteras', 'Casual', 'Elaborada 100% en cuero. Medidas: 9 cm de ancho po 19 cm de alto (cerrada).', 130, '0090102'),
('B-55-C', 'CABALLEROS', 'billeteras', 'Casual', 'Medidas 10.5 cm ancho x 9.5 cm alto
Medidas 10.5 cm ancho x 9.5 cm alto', 133, 'maverik'),
('B-37', 'CABALLEROS', 'billeteras', 'Casual', '100% Cuero color Negro. Cuenta con área para documento de identificación, tarjetas y billetes
Medidas: 12cm de ancho por 9 cm alto.', 134, '1210'),
('B-38', 'CABALLEROS', 'billeteras', 'Casual', '100% Cuero color Negro. Cuenta con área para documento de identificación, tarjetas y billetes."
Medidas: 9cm de ancho por 12 cm alto.', 135, '1211'),
('B-61', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera de caballero 100% cuero.
Medidas 9cm ancho x 11.5 cm alto.', 136, 'Agello'),
('B-7', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color tostado.
Medidas: 11 cm de ancho por 9 cm de alto.', 137, '0914P'),
('B-7-D', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color Cafe
Medidas: 11 cm de ancho por 9 cm de alto.', 138, '0914D'),
('B-22', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color Negro. Cuanta con tarjetero
Billetera Medidas: 12 cm de ancho por 9 cm de alto. Tarjetero Medidas: 10 cm de ancho por 8 cm de alto.', 139, '0916'),
('B-42', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera Trifold elaborada en 100% cuero. Color Negro.
Medidas: 9 cm de ancho por 10.5 cm de alto. 24 cm ancho (abierta)', 140, '2021ERI'),
('B-2', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color Negro Cuenta con tarjetero
Medidas: 12 cm de ancho por 9 cm de alto.', 141, '0913'),
('B-41', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color Negro
Medidas: 11.5 cm de ancho por 9 cm de alto.', 142, '2021GER'),
('B-56', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera para caballero elaborada en cuero.
Medidas: 11.5 cm por 8.5 cm alto.', 143, 'giorgio'),
('B-10', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% Cuero. Color Cafe.
Medidas: 11 cm de ancho por 9 cm de alto.', 144, '9090'),
('B-43', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera Trifold elaborada en 100% cuero. Color Negro.
Medidas: 9 cm de ancho por 10.5 cm de alto. 24 cm ancho (abierta)', 146, 'IVAN'),
('B-40', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color Whisky
Medidas: 9 cm de ancho por 11 cm de alto.', 147, '0924'),
('B-5', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera Trifold elaborada en 100% cuero. Color Café
Medidas: 8 cm de ancho por 11 cm de alto.', 148, '0912'),
('B-44', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera Elaborada en 100% cuero, con doble compartimiento para billetes y ziper extra. Tarjetero extraible.
Medidas: 11.5 cm de ancho por 10 cm de alto.', 149, '2021PER'),
('B-63', 'CABALLEROS', 'billeteras', 'Formal', 'Presentamos la Billetera Pietro, diseñada para el caballero moderno que busca estilo y funcionalidad en un solo accesorio. 100% cuero auténtico
Medidas: 9 cm de ancho x 11 cm de alto.', 150, 'pietro'),
('B-14', 'CABALLEROS', 'billeteras', 'Formal', 'Billetera elaborada en 100% cuero. Color Café Cuenta con tarjetero extraible
Medidas 11.5 cm de Ancho por 9 cm de alto.', 151, '0910P'),
('B-53', 'CABALLEROS', 'billeteras', 'Multifunción', 'Billetera para caballero con espacio para celular, tarjetas, porta lapicero, billetes y monedas.
Medidas: 21 cm de alto por 12 cm de ancho.', 152, 'jeff'),
('AM-3', 'CABALLEROS', 'portachequeras', NULL, 'Combo de Portachequera más tarjetero color Negro. Elaborados en 100% cuero.', 153, '202003'),
('AM-2', 'CABALLEROS', 'portachequeras', NULL, 'Portachequera más tarjetero color Café Elaborados en 100% Cuero.', 154, 'CP202001'),
('P-4', 'CABALLEROS', 'portachequeras', 'Formal', 'Elaborada completamente en cuero, cierre de cincho con broche Interior: 8 tarjeteros, doble portachequera, portadocumentos con zipper, billetera y portapluma.
Medidas: 22 cm de ancho por 9 cm de alto.', 155, '1402P'),
('P-1', 'CABALLEROS', 'portachequeras', 'Formal', 'Porta chequera para caballero, elaborada en 100% cuero. Cuenta con espacio para billetes, monedas tarjetas, una chequera y porta lapicero. Color Negro
Medidas: 22 cm de alto por 9 cm de alto.', 156, '1401'),
('P-5', 'CABALLEROS', 'portachequeras', 'Formal', 'Portachequera elaborada en 100% cuero. Color Cafe Capacidad para 2 Chequeras, 8 Tarjetas, Billetes y Lapicero.
Medidas: 23 cm de ancho por 11.5 cm de alto.', 157, '1403'),
('MR-4', 'CABALLEROS', 'portachequeras', 'Mariconera', 'Mariconera Multiple elaborada en 100% cuero color negro, cuenta con 3 compartimientos externos con espacio para 4 portachequera , tarjetas y portalapicero.
Medidas: 26cm de Ancho por 15cm de Alto por 30cm de profundidad.', 158, '2021MULT'),
('AC-12', 'CABALLEROS', 'portachequeras', 'Mariconera', 'Mariconera Porta Arma elaborada en 100% cuero color negro, cuenta con 3 compartimientos externos con espacio para portachequera y tarjetas.
Medidas: 26cm de Ancho por 15cm de Alto por 30cm de profundidad.', 159, '2405P'),
('MR-5', 'CABALLEROS', 'portachequeras', 'Mariconera', 'Mariconera Multifuncional color Negro 100% cuero. Cuanta con 5 compartimientos externos y uno interno.
Medidas: 29 cm de Ancho por 17.5 cm de alto y 6 cm de fuelle.', 160, '2021OLB'),
('MR-6', 'CABALLEROS', 'portachequeras', 'Mariconera', 'Cuenta con espacio para dos chequeras, siete tarjetas, monedero y billetera. Medidas: 24 cm de ancho por 10 cm de alto y 2.5 cm de fuelle.', 161, '2406'),
('MR-3', 'CABALLEROS', 'portachequeras', 'Mariconera', 'Elaborada en cuero de la más alta calidad. Cuenta con espacio para tres chequeras, cierre con zipper, colgador de mano, portapluma, tarjeteros, monedero y billetera.
Medidas: 27 cm de ancho por 12 cm de alto y 3 cm de fuelle.', 162, '2407T'),
('MR-2', 'CABALLEROS', 'portachequeras', 'Mariconera', 'Mariconera elaborada en 100% cuero, cuenta con dos compartimientos externos y uno interno.
Medidas: 24 cm de ancho por 14 cm de alto y 5.5 cm de fuelle.', 163, '2404'),
('TT-2', 'CABALLEROS', 'tarjeteros', 'Accesorios', NULL, 164, '1501'),
('TT-5', 'CABALLEROS', 'tarjeteros', 'Accesorios', NULL, 165, '1503'),
('TT-1', 'CABALLEROS', 'tarjeteros', 'Multifunción', 'Tarjetero multifuncion, con compartimientos para tarjetas, identificacion y dinero.
Medidas: 8 cm de ancho por 10 cm de alto', 166, '1603'),
('TT-3', 'CABALLEROS', 'tarjeteros', 'Multifunción', 'Tarjetero Elaborado en 100% cuero Color Negro Capacidad para 6 a 8 tajetas, y epacio para billete (doblado)
8.5 cm de Ancho por 12 cm de Alto', 167, '2021ian'),
('TT-6', 'CABALLEROS', 'tarjeteros', 'Multifunción', 'Tarjetero elaborado en cuero de la más alta calidad. Con espacio para dos tarjetas en la parte frontal, dos en la parte posterior y varias en su interior.', 168, '1504'),
('ML-1', 'CABALLEROS', 'maletines', 'Manos Libres', 'Maletín para caballero elaborado en cuero de la más alta calidad. Cuenta dos compartimientos internos y dos externos.
Medidas: 32 cm de ancho por 20 m de alto y 6 cm de fuelle.', 173, '4211'),
('ML-2', 'CABALLEROS', 'maletines', 'Manos Libres', 'Medidas: 27 cm de alto por 24 cm de ancho y 6 cm de fondo.', 174, '4201C'),
('ML-3', 'CABALLEROS', 'maletines', 'Manos Libres', 'Medidas: 29.5cm de alto por 30cm de ancho y 6.5cm de fondo. Con 2 compartimentos externos y 1 interno.', 176, '4218P'),
('ML-4', 'CABALLEROS', 'maletines', 'Manos Libres', 'Maletín para caballero elaborado en 100% cuero. Cuenta con 1 compartimiento externo y 5 internos.
Medidas: 26cm de alto por 32cm de ancho y 6cm de fondo.', 177, '4232'),
('ML-5', 'CABALLEROS', 'maletines', 'Manos Libres', 'Manos Libres Color Tostado 100% cuero
Medidas: 23cm de alto por 17cm de ancho y 6.5cm de fondo. Con 1 compartimento externo y 2 internos.', 178, '4228P'),
('ML-6', 'CABALLEROS', 'maletines', 'Manos Libres', 'Medidas: 28cm de alto por 26cm de ancho y 4.5cm de fondo. Con 2 compartimentos externos y 2 internos.', 179, '4231'),
('ML-7', 'CABALLEROS', 'maletines', 'Manos Libres', 'Medidas: 25cm de alto por 18cm de ancho y 6cm de fondo. Con 1 compartimento externo y 2 internos.', 180, '4229D'),
('MF-4', 'CABALLEROS', 'maletines', 'Manos Libres', 'Maletín ARMY, elaborado en cuero con compartimentos multiples, division interna, ideal para transporte de computadora portatil
Medidas: 35cm ancho x 25cm alto.', 181, '4227'),
('ML-8', 'CABALLEROS', 'maletines', 'Manos Libres', NULL, 182, '4221D'),
('ML-9', 'CABALLEROS', 'maletines', 'Manos Libres', 'Porta Arma manos libres, elaborado en 100% cuero, con correas en reata de algodon . Dos divisiones internas y tres divisiones externas.
Medidas: 22 cm de ancho por 26 cm de alto y 10 cm de fuelle.', 183, '4233'),
('BT-6', 'NINOS', 'bolsos', 'Casual', 'Bolso para dama elaborado en 100% cuero con tirantes desmontables.
Las medidas son 25 cm de alto por 23cm de ancho 10cm de fondo con dos compartimientos.', 210, '2075'),
('BT-7', 'NINOS', 'bolsos', 'Casual', 'Mochila pequeña con correas ajustables. Medidas: 19cm de alto por 17cm de ancho y 6.5cm de fondo con dos compartimientos.', 211, '2076'),
('FOSS-2', 'NINOS', 'cinchos', 'Ellos', NULL, 212, '7011'),
('FOSS-01', 'NINOS', 'cinchos', 'Reversible', 'Cincho Reversible', 213, 'CINREVNI');

INSERT INTO product_web (product_id, published, department, section, web_group, description, sort_order, legacy_code, created_at, updated_at)
SELECT p.id, FALSE, t.departamento, t.seccion, t.grupo, t.descripcion, t.orden, t.codigo_viejo, NOW(), NOW()
FROM tmp_ficha t
JOIN product p ON p.code = t.codigo
ON CONFLICT (product_id) DO NOTHING;

-- Revisión: fichas debe dar 169 y codigos_sin_producto 0.
SELECT (SELECT COUNT(*) FROM product_web w JOIN product p ON p.id = w.product_id JOIN tmp_ficha t ON t.codigo = p.code) AS fichas,
       (SELECT COUNT(*) FROM tmp_ficha t LEFT JOIN product p ON p.code = t.codigo WHERE p.id IS NULL) AS codigos_sin_producto;

COMMIT;
