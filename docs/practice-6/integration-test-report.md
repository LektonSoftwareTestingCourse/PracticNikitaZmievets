# Практика 6. Интеграционное тестирование СМП

## 1. Граница между unit- и интеграционными тестами

В практике 4 [AuthServiceImplTest](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) проверяет решения сервиса при разных статусах карты, балансе и результате проверки лимитов. Mockito задаёт результат `upsertLimitUsage` через `thenReturn(updatedRows)`. Этот тест показывает, как сервис интерпретирует 0 или 1. Правильность самого SQL при этом остаётся открытым вопросом.

В практике 6 [LimitUsageRepositoryIT](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) выполняет нативный запрос в PostgreSQL 16 и после фиксации проверяет число строк, идентификатор, дату и обе суммы. [TransactionFlowIT](../../services/integration-tests/src/test/java/com/processing/integration/TransactionFlowIT.java) связывает ответ Switch с изменениями в трёх БД и отдельно проверяет обработку сообщений RabbitMQ.

### Почему H2 это не поймал бы

Локально запустил три проверки [CardRepositoryIT](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) на H2 2.3.232 во временной копии модуля. Отключил Flyway, включил `H2Dialect` и `ddl-auto=create-drop`, для очистки использовал `TRUNCATE TABLE cards RESTART IDENTITY`. Hibernate создал столбец `pan ... not null unique` по аннотациям сущности.

| Проверка | PostgreSQL с Flyway | H2 со схемой Hibernate |
|---|---|---|
| Чтение всех полей после записи | Прошла | Прошла |
| Две активные карты с одним PAN | Вторая отклонена | Вторая отклонена |
| Новый выпуск после DELETED | Сохранены обе строки, видна активная | Ошибка PanCollisionException |

На H2 прошли две проверки из трёх. При отдельном выполнении `CREATE UNIQUE INDEX uk_cards_pan ON cards (pan) WHERE cards.status != 'DELETED'` H2 вернула ошибку 42000-232 на `WHERE`. Первые две проверки проходят даже с безусловной уникальностью. Только повторное использование PAN отличает её от правила V5.8. H2 в зависимости проекта не добавлена.

## 2. Проверки персистентности

| Свойство | Проверка |
|---|---|
| Round-trip | CardRepositoryIT сохраняет карту через адаптер и сверяет все поля записи Card, включая UUID, срок действия, лимиты, баланс и время создания. |
| Целостность | Дубликат вызывает PanCollisionException, исходная карта сохранена. После повторного выпуска прямой SQL видит DELETED и ACTIVE, репозиторий возвращает новую карту. |
| Чистая схема | При старте CardRepositoryIT Flyway применил все восемь миграций V5.1–V5.8. Hibernate проверяет схему с ddl-auto=validate. |
| Диалект PostgreSQL | LimitUsageRepositoryIT проверяет INSERT, ON CONFLICT и условие UPDATE. При дневном лимите 1000 операции 350 + 650 проходят, 350 + 651 дают 0 обновлённых строк на второй операции. Сохраняются UUID и обе суммы 350. |
| Транзакции | В JPA-срезах отключена общая тестовая транзакция. TransactionTemplate разделяет запись, повторную операцию и чтение. Проверка после ошибки выполняется в новой транзакции. |

В Authorization Hibernate создаёт таблицу `limit_usage` и уникальное ограничение на `(pan, usage_date)` через `ddl-auto=update`. Flyway управляет только последовательностью `rrn_seq`. Проверка upsert охватывает совместимость entity и SQL с PostgreSQL.

## 3. Изоляция

Статические поля `@Container` принадлежат тестовому классу. У каждого JPA-среза свой чистый PostgreSQL. Оба метода TransactionFlowIT используют одну изолированную сеть, три отдельные базы в PostgreSQL, RabbitMQ, WireMock и четыре сервиса. Testcontainers назначает порты на хосте. Каждый сервис запускается из JAR текущей сборки.

Перед каждым методом `@BeforeEach` очищает рабочие таблицы через `TRUNCATE ... RESTART IDENTITY CASCADE`. В TransactionFlowIT дополнительно очищаются обе очереди. Справочник BIN из миграций сохраняется. Тесты генерируют PAN, для сообщений также STAN и RRN. В сценарии авторизации тест задаёт случайное начало блока в rrn_seq и берёт фактический RRN из ответа.

Асинхронные проверки используют Awaitility с интервалом 100 мс и пределом 5 с. Каждая проверка журнала читает зафиксированные данные через отдельное JDBC-подключение.

## 4. Цепочка одобренной операции

```mermaid
flowchart LR
    T[TransactionFlowIT] -->|POST /api/internal/route| S[Switch]
    S -->|POST /api/internal/authorize| A[Authorization]
    A -->|карта и резерв| C[Card Management]
    A --> B[BIN Lookup · unmanaged · WireMock]
    S --> M[Merchant Acquirer · unmanaged · WireMock]
    A --> D[(auth · managed)]
    C --> P[(cards · managed)]
    S -->|transaction.log| Q[RabbitMQ · managed]
    Q --> L[Transaction Logger]
    L --> J[(journal · managed)]
```

В этой версии проекта вход Switch определён в [RouteController](../../services/switch/src/main/java/com/processing/controller/RouteController.java). Поле RRN отсутствует в AuthorizationRequest, его выдаёт Authorization. Тест создаёт активную карту с балансом 12000, проводит покупку на 1200 и проверяет APPROVED, STAN и формат RRN. В auth обе суммы равны 1200, в cards есть резерв RESERVED с тем же PAN и RRN. В journal проверяются RRN, STAN, PAN, статус, сумма и комиссия 12 из WireMock. Вызов BIN Lookup подтверждает журнал запросов WireMock.

### Ошибка доставки и восстановление

Switch объявляет DLX и DLQ с TTL 60 с. Тест публикует битый JSON в `smp.transactions` с ключом `transaction.log`, сразу читает `transaction-log-dlq`, сверяет байты и заголовок `x-death` (очередь transaction-log, причина rejected, count 1). Проверяет пустую основную очередь и сохранение следующего корректного сообщения в PostgreSQL.

В проекте Switch отправляет сериализованный Java-объект TransactionRequest. Битый JSON отклоняется при преобразовании сообщения в аргумент слушателя. Проверка демонстрирует отказ конвертации и маршрутизацию в DLQ. Для корректной доставки Logger настроен так же, как в docker-compose.yaml, внутри отдельной тестовой сети.

## 5. Воспроизведение

Локально 11 декабря 2026 года на JDK 21 и Maven 3.9.16 два последовательных запуска на одной машине завершились успешно. Первый занял 2 мин 55 с, второй — 2 мин 30 с. В каждом прошли все 8 интеграционных тестов без ошибок и пропусков (3 проверки карт, 3 проверки лимитов, авторизация и DLQ).

Нужны JDK 21, Maven и запущенный Docker с Linux-контейнерами. Команда для запуска из корня репозитория

```shell
mvn -B -ntp -f services/pom.xml -Pintegration-tests verify -Dcheckstyle.skip=true
```

[Job integration-tests](../../.github/workflows/integration-tests.yml) выполняет команду дважды на одном runner. Surefire запускает unit-тесты, Failsafe запускает классы *IT и проверяет результат на фазе verify. XML-отчёты находятся в `services/{модуль}/target/failsafe-reports/`.
