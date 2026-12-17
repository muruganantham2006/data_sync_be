# DB Switch POC v2 - Backend (Spring Boot, MySQL + MongoDB, 13 tables)

Production A = MySQL, Production B = MongoDB. Same data model in both.

## How switching works (changed rows only)
Every add / edit / delete / stock change made in the live database is noted in a change log
(table `sync_changes` in MySQL, collection `sync_changes` in MongoDB). When you switch:
1. writes are paused,
2. ONLY the rows in the change log are read from the live database,
3. they are upserted (or deleted) in the other database, untouched rows are never rewritten,
4. each copied row is verified and the row count of every table is compared,
5. traffic moves to the other database and the change log of the old one is cleared.
If validation fails (for example someone edited the target by hand), the old database stays live and the
change log is kept. Use `POST /api/switch?full=true` ("Full copy and switch" button) to copy every table and repair it.

Tables / collections: categories, brands, suppliers, products, customers, addresses, coupons, orders,
order_items, payments, shipments, reviews, inventory_movements (plus app_state: remembers which DB is live).

## How orders are stored in MongoDB
MySQL keeps orders in three tables (orders, order_items, payments). MongoDB keeps ONE document per order in the
`orders` collection, with the customer, items and payment inside it:
```
{
  "_id": 1, "orderId": 1,
  "customerId": 1, "customerName": "Murugan", "email": "murugan@gmail.com",
  "items": [
    { "itemId": 1, "productId": 1, "productName": "Laptop", "quantity": 1, "price": 45000.00, "subtotal": 45000.00 },
    { "itemId": 2, "productId": 2, "productName": "Mouse",  "quantity": 2, "price": 500.00,   "subtotal": 1000.00 }
  ],
  "totalAmount": 46000.00,
  "orderStatus": "PLACED", "createdAt": "2026-11-30T13:42:00",
  "paymentId": 1, "paymentMethod": "UPI", "paymentAmount": 46000.00, "paymentStatus": "PENDING"
}
```
`customerId`, `itemId`, `paymentId`, `paymentAmount` (and `couponId`, `paidAt` when present) are extra ids that let the
switch copy every row back to MySQL exactly. The customer name, email and product names are a snapshot taken when the
order is placed (later renames do not change old orders). An order has one payment. A new order starts as
PLACED with a PENDING payment; edit the payment on the Payments page to mark it PAID.
The switch converts between the two shapes automatically (code: `OrderDocs.java`, `MongoDataStore.java`).
If MongoDB already has orders in the old one-row-per-collection format, the app stops with a message: run
`db.dropDatabase()` on prod_b and start again.

## Product pictures
Products have an optional `image_url` column. The React app finds the picture by itself from the product name.
If your MySQL `products` table was created before this column existed, the app adds the column on start (no data is lost).

## Run
1. Java 17+, Maven 3.9+, MySQL 8 (localhost:3306), MongoDB 6/7 (localhost:27017) running.
2. src/main/resources/application.properties: MySQL username/password (or env DB_USERNAME, DB_PASSWORD),
   MongoDB address (or env MONGO_URI). prod_a (MySQL) and prod_b (MongoDB) are created automatically
   and start EMPTY. Add your own data through the website or the REST API.
3. mvn spring-boot:run   (http://localhost:8080)

To remove data that is already there (for example the demo data of an earlier version) and start clean, drop both databases:
MySQL:  DROP DATABASE prod_a;     MongoDB: use prod_b; db.dropDatabase()

## Check data
MySQL:   SELECT * FROM prod_a.products;
MongoDB: mongosh -> use prod_b -> db.products.find()

## REST API (base http://localhost:8080/api)
| Method | Path | Purpose |
|--------|------|---------|
| GET | /meta | all tables and fields |
| GET | /status | live DB, row count per table in A and B, pendingChanges (rows waiting to sync) |
| GET | /data/{table}?db=A\|B | rows (live DB if db is omitted) |
| GET | /data/{table}/{id} | one row |
| POST | /data/{table} | create (live DB) |
| PUT | /data/{table}/{id} | update (live DB, partial body is fine) |
| DELETE | /data/{table}/{id} | delete (blocked if other rows use it) |
| POST | /orders/place | `{customer_id, coupon_code, payment_method, items:[{product_id, quantity}]}` |
| POST | /switch | copy changed rows live -> other, validate, switch. `?full=true` copies every table |
| GET | /switch/history | last 20 switches |

Errors: `{ "error": "message" }` with 400 / 404 / 409 / 503 / 500.
