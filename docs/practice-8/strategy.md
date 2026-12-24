# Финальная тестовая стратегия СМП

**Никита Змиевец · практика 8 · ветка `practice-8`**

Функциональный регресс пяти платёжных сценариев на обычной сборке прошёл. В сборке с внедрёнными дефектами три сценария выявили четыре нарушения. [Нагрузочный smoke](load-report.md) прошёл для 5 TPS. На третьей минуте был краткий всплеск задержки. Успешный HTTP-ответ сам по себе целостность денег и доставку в журнал не подтверждает.

## 1. Что изменилось с практики 2

[Исходная стратегия](../practice-2/test-strategy.md) требовала связать решение, единственное изменение денег и публикацию в журнал. Теперь SC-001 проверяет все три звена для 00, SC-002 и SC-003 проверяют отсутствие списания для 51 и 61, SC-004 проверяет повтор возврата, SC-005 моделирует отказ Authorization (05). Основание — [протокол и SQL](../practice-7/e2e-report.md) и [результаты полного набора](../practice-7/evidence/full-suite.txt).

Для 14 и 54 есть [проверки API][AuthorizationOutcomeApiTest], для ошибки публикации — [проверка компенсации][RouteServiceTest]. Равную глубину проверки для каждого кода и полную трассировку всех пунктов ТЗ-04/05 подтвердить нельзя. Приоритет при регрессе — баланс, лимиты и доставка события. Изменения маршрутизации требуют повторить отказные сценарии, изменения схемы данных — проверки на реальной БД.

## 2. Карта покрытия

Ссылки обозначают существующие проверки. Прочерк означает отсутствие подтверждённого артефакта на этом уровне. Ссылки на нагрузку относятся только к штатной покупке NORMAL. Отказы, возвраты и лимиты под нагрузкой не проверялись.

| Требование | Unit | API | Интеграция | E2E | Нагрузка |
|---|---|---|---|---|---|
| ТЗ-02. Валидация, маршруты и 429 | [Валидатор][TransactionRequestValidatorTest], [лимитер][InMemoryRateLimiterTest] | [Маршруты][GatewayApiTest], [запрос][TransactionValidationApiTest] | — | [Покупка через Gateway][PaymentE2eTest] | [Покупка NORMAL](load-report.md#результаты) |
| ТЗ-03. BIN и решение Switch | [Решение][RouteServiceTest] | [BIN][SwitchRouteApiTest] | [Покупка][TransactionFlowIT] | [BIN][BinLookupE2eTest], [SC-005][PaymentE2eTest] | [Покупка NORMAL](load-report.md#результаты) |
| ТЗ-04. Авторизация и лимиты | [Авторизация][AuthServiceImplTest] | [Коды][AuthorizationOutcomeApiTest] | [Лимиты][LimitUsageRepositoryIT] | [SC-001–003][PaymentE2eTest] | [Покупка NORMAL](load-report.md#результаты) |
| ТЗ-05. Состояние карты, резерв и возврат | [Карты][CardServiceImplTest], [Luhn][LuhnValidatorTest] | [Резерв][CardReservationApiTest], [создание][CardCreateApiTest] | [PAN][CardRepositoryIT], [резерв][TransactionFlowIT] | [SC-004][PaymentE2eTest] | [Покупка NORMAL](load-report.md#результаты) |
| ТЗ-06. Генератор терминала | [STAN терминала](../../services/terminal-simulator/src/test/java/com/processing/terminalsimulator/util/StanGeneratorTest.java) | [Режимы][SimulatorApiTest] | — | — | [Покупка NORMAL](load-report.md#результаты) |
| ТЗ-07. Merchant Acquirer | [STAN мерчанта](../../services/merchant-acquirer/src/test/java/com/processing/merchantacquirer/domain/service/StanGeneratorTest.java) | [MCC и комиссии][SimulatorApiTest] | — | — | — |
| ТЗ-08. Доставка и повтор сообщения | [Публикация][RouteServiceTest], [даты поиска](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/specification/DateRangeValidatorTest.java) | [Повтор][LoggerRedeliveryApiTest], [поиск][TransactionJournalApiTest] | [Повреждённое сообщение][TransactionFlowIT] | [Очередь][RabbitMQAsyncE2eTest], [outbox][NotificationServiceE2eTest] | [Сверка журнала](load-report.md#интерпретация) |
| ТЗ-09. Агрегаты Dashboard | — | [Статистика][DashboardApiTest] | — | — | — |

## 3. Карта рисков

Вероятность оцениваю по условиям возникновения, влияние — по последствиям одной ошибки. Приоритет P1 у денежных потерь и утраты аудита. Воспроизведение на учебной сборке показывает чувствительность теста, частоту отказа в эксплуатации из него вывести нельзя.

| Приоритет и событие → последствие | Вероятность | Влияние | Обоснование | Контроль и остаточный риск |
|---|---|---|---|---|
| P1. После 51 создан резерв → клиент не может использовать средства | Средняя | Критическое | Отказ и резерв проходят через разные сервисы, расхождение воспроизведено в BR-001 | [SC-002][PaymentE2eTest], [резерв][CardReservationApiTest]. Нет гонки двух покупок |
| P1. Повтор rollback → лишнее зачисление | Средняя | Критическое | После потери ответа клиент может повторить уже исполненный запрос | [SC-004][PaymentE2eTest]. Одновременные повторы не закрыты |
| P1. Сообщение об отказе потеряно → аудит неполон | Средняя | Высокое | При 61 клиент получил правильный ответ даже при пропуске записи | [SC-003][PaymentE2eTest], [журнал][TransactionJournalApiTest]. Долгая недоступность БД не закрыта |
| P1. Брокер недоступен после резерва → деньги заблокированы без подтверждения | Низкая | Критическое | Нужен сбой между операциями, но компенсация тоже зависит от сети | [Компенсация][RouteServiceTest]. [TC-23][RabbitMQAsyncE2eTest] допускает обычный ответ при доступном брокере. Сквозная проверка отката при отключении не подтверждена |
| P2. Отказ расходует лимит → следующая покупка отклонена | Средняя | Высокое | Один ошибочный UPDATE портит сразу два счётчика | [Граница][LimitUsageRepositoryIT], [SC-003][PaymentE2eTest]. Смена месяца не проверена сквозным тестом |
| P2. Повтор сообщения → двойной учёт в отчётах | Средняя | Высокое | Потеря подтверждения может вызвать повтор доставки | [Дедупликация][LoggerRedeliveryApiTest], [агрегаты][DashboardApiTest]. Сбой прямо перед ACK не моделируется |
| P2. Насыщение пула → рост p95 и очереди | Средняя | Высокое | Каждая покупка обращается к БД и порождает асинхронную запись | [Smoke](load-report.md). При 5 TPS ожидания Hikari не зафиксированы. Поведение при пике остаётся открытым |

## 4. Дефекты практики 7

[Баг-репорты](../practice-7/e2e-report.md#4-баг-репорты) · [первый прогон](../practice-7/evidence/bugs71.txt) · [повтор](../practice-7/evidence/bugs72.txt) · [данные](../practice-7/evidence/database.txt).

| Severity | Дефект | Ответ | Данные | Асинхронный след |
|---|---|---|---|---|
| Критическая | BR-001, SC-002 | 51 корректен | Резерв 11 000, остаток −1 000 | Лишнее уведомление резерва |
| Критическая | BR-004, SC-004 | 200 вместо 409 | 11 500 вместо 10 000 | Два уведомления возврата |
| Высокая | BR-002, SC-003 | 61 корректен | По 1 500 в дневном и месячном расходе вместо нуля | См. отдельный BR-003 |
| Высокая | BR-003, SC-003 | 61 корректен | См. отдельный BR-002 | Нет DECLINED в Logger |

Итого два критических и два высоких. По звеньям одно нарушение ответа, три нарушения данных, три нарушения асинхронного следа. Один дефект может затронуть несколько звеньев. Только проверка ответа выявила бы BR-004 и пропустила три остальных. Все четыре воспроизвелись дважды на practice-7-bugs. На [обычной сборке](../practice-7/evidence/normal73.txt) все пять сценариев прошли.

## 5. Метрики и решение о выпуске

[CI ветки](https://github.com/LektonSoftwareTestingCourse/PracticNikitaZmievets/actions/workflows/ci.yml?query=branch%3Apractice-8) · [настройка отчёта](../../.github/workflows/ci.yml) · [предыдущий E2E практики 7](https://github.com/LektonSoftwareTestingCourse/PracticNikitaZmievets/actions/runs/50169290767/job/154712691562).

В reporting объединяются JUnit 5 и TestNG. Артефакт `allure-report` содержит HTML и history, `coverage-trend` — таблицу с прямыми ссылками на прогоны и отчёты. История зависит от сохранности кеша ветки. Для Trend нужны два завершённых запуска, для покрытия — три отдельных запуска CI подряд. Повтор задания внутри одного run не образует новую строку. После третьего запуска артефакт `strategy-with-ci` содержит версию этого документа с таблицей и ссылками на каждый отчёт.

В двух локальных прогонах Maven прошли по 200 unit-тестов и 13 E2E без пропусков. В обоих случаях SC-005 останавливал контейнер Authorization на стенде smp8 и дожидался восстановления. [Экран Allure](img/allure-local.png) и [данные Trend](allure-local-trend.json) подтверждают перенос локальной истории. Публикация в Actions проверяется отдельно.

### Покрытие ветвей

В двух локальных сборках `clean verify` значения в XML из target/site/jacoco совпали для всех семи сервисов. Для оценки динамики нужны три запуска GitHub Actions.

| Источник | Gateway | Switch | Authorization | Card Management | Terminal | Merchant | Logger |
|---|---|---|---|---|---|---|---|
| Локальный JaCoCo | 17,47% (29/166) | 98,61% (71/72) | 17,59% (19/108) | 26,94% (59/219) | 0,94% (1/106) | 1,79% (1/56) | 5,45% (6/110) |

Набор проверок и исходный код между сборками не менялись. Повторяемость результата не показывает, как меняется покрытие при доработке сервисов. В Switch осталась одна непокрытая ветвь, а в Card Management — 160. Новые unit-тесты симуляторов проверяют независимость и конкурентную выдачу STAN, в Logger проверены границы дат. Это малая часть ветвей трёх модулей. Приоритет для новых проверок — состояние после отказа и повторная компенсация. Даже высокое покрытие Switch не доказывает, что другой сервис записал отказ в БД, как показал BR-003.

### Нагрузка

[За 300 с](load-report.md) получено 1493 уникальных STAN, 0 ошибок, 1493 одиночные записи в журнале. Клиент и Gateway показали 4,977 и 4,976 TPS, p95 составил 132 и 129 мс. Очереди опустели. Профиль 5 TPS допустим с точностью 0,1 TPS. Для 11 запросов дольше 2 с нужна трассировка, прежде чем обещать верхнюю границу задержки.

## 6. Что осталось непроверенным

| Пробел | Почему остался | Последствие |
|---|---|---|
| Конкурентный возврат и две покупки на остаток одной карты | SC-004 повторяет запрос последовательно | Двойное зачисление или перерасход |
| Уникальность RRN после рестарта нескольких экземпляров | SC-001 проверяет формат единичного значения | Ошибочная привязка возврата |
| Выход из строя Logger на длительный период | Короткое ожидание записи не проверяет восстановление большого backlog | Потеря событий или чрезмерное время восстановления |
| Отображение статистики в браузере | API проверяет агрегаты до отрисовки | Пользователь увидит неверную шкалу или дату |
| Длительная работа, предел пропускной способности | Пятиминутный smoke ограничен одним профилем NORMAL | Утечка памяти или деградация при пике останется незамеченной |

## 7. Рекомендации

1. **Повтор возврата.** Запустить два rollback одного RRN через общий барьер и сверить одну прибавку к балансу и одно уведомление. Это выявит гонку до выпуска.
2. **Идентификаторы.** Собрать RRN от двух экземпляров до и после перезапуска, сверить уникальность и адресность возврата. Это исключит незаметную подмену покупки в проверяемой выборке.
3. **Восстановление журнала.** Остановить Logger на выделенном стенде, накопить фиксированную пачку, вернуть потребителя и сверить множество ключей и время осушения очереди. Это отделит задержку от потери и дублей.
4. **Лимиты.** Зафиксировать часы на границе месяца и повторить 61 с последующей допустимой покупкой. Сравнить оба счётчика и журнал, чтобы обнаружить ложную блокировку следующего периода.
5. **Dashboard.** Сопоставить график в браузере с двумя известными операциями по разные стороны полуночи. Так обнаружится сдвиг часового пояса, невидимый на уровне API.

[AuthServiceImplTest]: ../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java
[AuthorizationOutcomeApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/AuthorizationOutcomeApiTest.java
[BinLookupE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BinLookupE2eTest.java
[CardCreateApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardCreateApiTest.java
[CardRepositoryIT]: ../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java
[CardReservationApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardReservationApiTest.java
[CardServiceImplTest]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java
[DashboardApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/dashboard/DashboardApiTest.java
[GatewayApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/gateway/GatewayApiTest.java
[InMemoryRateLimiterTest]: ../../services/gateway/src/test/java/com/processing/gateway/ratelimit/InMemoryRateLimiterTest.java
[LimitUsageRepositoryIT]: ../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java
[LoggerRedeliveryApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/LoggerRedeliveryApiTest.java
[LuhnValidatorTest]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java
[NotificationServiceE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/NotificationServiceE2eTest.java
[PaymentE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/PaymentE2eTest.java
[RabbitMQAsyncE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/RabbitMQAsyncE2eTest.java
[RouteServiceTest]: ../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java
[SimulatorApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/simulator/SimulatorApiTest.java
[SwitchRouteApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/SwitchRouteApiTest.java
[TransactionFlowIT]: ../../services/integration-tests/src/test/java/com/processing/integration/TransactionFlowIT.java
[TransactionJournalApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionJournalApiTest.java
[TransactionRequestValidatorTest]: ../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java
[TransactionValidationApiTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionValidationApiTest.java
