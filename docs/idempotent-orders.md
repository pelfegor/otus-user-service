# ДЗ: идемпотентное создание заказа

## Паттерн и контракт

Использован **Idempotency Key + сохранение результата в PostgreSQL**, совместно с существующим **Transactional Outbox**. Это реализация варианта 1 задания из занятия 34.

```http
POST /orders/idempotent
Authorization: Bearer <JWT>
Idempotency-Key: 8f8c4ed0-4580-44df-a260-6aee38753bf5
Content-Type: application/json

{"price": 50.00}
```

Первый успешный запрос сохраняет заказ и возвращает `202 Accepted` с JSON заказа. Например:

```json
{"id":1,"sku":"legacy","quantity":1,"deliverySlot":"legacy","courierId":null,"price":50.00,"status":"PENDING"}
```

Дальше Billing обрабатывает `orders.created` из Kafka. Владелец может узнать актуальный статус (`PENDING`, `PAID` или `PAYMENT_FAILED`) через `GET /orders/{id}`.

- Повтор с тем же ключом и суммой возвращает `202 Accepted` и то же тело JSON побайтно, даже после изменения статуса заказа.
- Передавайте `price` как положительное JSON-число с максимум 17 цифрами в целой части и двумя знаками после запятой. Суммы `50`, `50.0` и `50.00` эквивалентны, форматирование JSON на сравнение не влияет.
- Тот же ключ с другой допустимой суммой возвращает `409 Conflict` с телом `{"error":"Idempotency-Key was already used with another price"}`. Новый заказ при этом не создаётся.
- Другой ключ создаёт новый заказ. Область действия ключа определяется `userId` из JWT, поэтому разные пользователи могут использовать одинаковые ключи.
- Допустимый ключ содержит от 1 до 128 символов из `[A-Za-z0-9._:-]`. Пропущенный или некорректный ключ, некорректный JSON или сумма дают `400 Bad Request`. Для создания заказа JWT должен содержать `email`, иначе сервис также возвращает `400`. Запрос без действительного JWT получает `401 Unauthorized`.
- В операции участвует только `price`. Для идемпотентного создания используйте `/orders/idempotent`. Маршрут `/orders` по-прежнему поддерживает асинхронное создание и синхронную Saga.

Формальная схема запроса и ответа находится в [OpenAPI](openapi.yaml).

Уникальный PK `(user_id, request_key)` таблицы `order_idempotency` и `INSERT ... ON CONFLICT DO NOTHING` сериализуют конкурентные повторы между репликами сервиса. При READ COMMITTED конфликтующая вставка ждёт завершения первой транзакции; следующий SELECT читает её результат. Запись ключа, создание заказа, событие Outbox и сохранение ответа выполняются в одной транзакции. При ошибке всё откатывается: повтор может выполнить операцию заново. После commit и потери HTTP-ответа повтор безопасно читает сохранённый результат. Защита сохраняется после перезапуска приложения.

Ключи хранятся бессрочно: автоматической очистки нет. Удаление ключа разрешит повторное создание заказа; при введении TTL необходимо явно ограничить окно гарантии для клиентов. Ожидающие конкурентные запросы могут получить транспортный таймаут и должны повторяться с прежним ключом.

Доставка событий Kafka остаётся at-least-once. Billing дедуплицирует списания по ID заказа, а Order и Notification обрабатывают повторные события по `eventId`. При перестановке запросов с разными ключами количество заказов и их суммы сохраняются, а идентификаторы, время создания и результат оплаты при ограниченном балансе могут зависеть от порядка обработки.

## Установка

Для чистой установки в namespace `m` соберите [четыре образа](../README.md#docker-build) и выполните [инструкцию по развёртыванию Kubernetes](../README.md#развёртывание-kubernetes). Она включает PostgreSQL, Kafka, секреты, Ingress и сервисы User, Billing, Order и Notification.

Для существующей установки из предыдущего ДЗ обновите Order Service следующими командами из корня репозитория:

```bash
eval "$(minikube docker-env)"
docker build -t order-service:idempotency-fix1 --build-arg SERVICE=order-service --build-arg HTTP_PORT=8002 .
kubectl set image deployment/order-service order-service=order-service:idempotency-fix1 --namespace m
kubectl rollout status deployment/order-service --namespace m --timeout=300s
kubectl apply -f k8s/14-stream-ingress.yaml --namespace m
```

Тег `order-service:idempotency-fix1` совпадает с тегом в `k8s/12-stream-services.yaml`. Если Deployment уже использует этот тег, после пересборки выполните `kubectl rollout restart deployment/order-service -n m` и дождитесь завершения rollout. Liquibase создаёт таблицу `order_idempotency` при запуске Order Service миграцией `004-idempotency.sql`. Ingress направляет новый маршрут по существующему префиксу `/orders`.

Домен `arch.homework` должен указывать на Ingress. Для Minikube с Docker на macOS добавьте `127.0.0.1 arch.homework` в `/etc/hosts` и держите `minikube tunnel` запущенным в отдельном терминале.

## Postman

Импортируйте [коллекцию](../postman/idempotent-orders.postman_collection.json) и [окружение](../postman/idempotent-orders.postman_environment.json). Начальный `baseUrl` в обоих файлах — `http://arch.homework`. Запускайте всю коллекцию через Collection Runner. Она зарегистрирует нового пользователя и получит JWT. Из корня репозитория тот же сценарий запускается через Newman.

```bash
npx newman run postman/idempotent-orders.postman_collection.json \
  -e postman/idempotent-orders.postman_environment.json
```

Проверяются точный повтор ответа, эквивалентная сумма, конфликт ключа, новый ключ, отсутствие/невалидность ключа, валидация без расходования ключа и восемь параллельных HTTP-запросов с одним ключом.

## Автоматические проверки

```bash
./gradlew :order-service:test
```

HTTP-тесты проверяют JSON и статусы `202`, `400` и `409`. Интеграционные тесты на PostgreSQL проверяют, что восемь конкурентных вызовов создают один заказ и одно событие Outbox. Они также проверяют повтор после оплаты, конфликт суммы, изоляцию ключей по пользователю и повтор после отката транзакции. Для этих тестов нужен запущенный Docker. При недоступности Docker Testcontainers пропускает их.
