package com.example.dbswitch.store;

import com.example.dbswitch.model.Change;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.DbState;
import com.example.dbswitch.model.Entities;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.Field;
import com.example.dbswitch.model.FieldType;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * MongoDB implementation. Every user collection stores ObjectId _id values and
 * ObjectId foreign-key
 * references (alongside human-readable names like categoryName, brandName,
 * supplierName, customerName,
 * productName). Numeric relational ids needed for MySQL <-> MongoDB sync and
 * REST endpoints are mapped
 * internally in `id_refs` and `order_refs`.
 */
@Component
public class MongoDataStore implements DataStore {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final MongoDatabase db;
    private final MongoCollection<Document> state;
    private final MongoCollection<Document> counters;
    private final MongoCollection<Document> changes;
    private final MongoCollection<Document> idRefs;
    private final MongoCollection<Document> orderRefs;

    public MongoDataStore(MongoClient client, @Value("${app.mongo.database:prod_b}") String databaseName) {
        this.db = client.getDatabase(databaseName);
        this.state = db.getCollection("app_state");
        this.counters = db.getCollection("counters");
        this.changes = db.getCollection("sync_changes");
        this.idRefs = db.getCollection("id_refs");
        this.orderRefs = db.getCollection("order_refs");
    }

    private MongoCollection<Document> col(EntityDef def) {
        return db.getCollection(def.name());
    }

    private MongoCollection<Document> orders() {
        return db.getCollection("orders");
    }

    private static boolean virtual(EntityDef def) {
        return OrderDocs.VIRTUAL.contains(def.name());
    }

    // ---------- id_refs mapping (numeric MySQL/API id <-> MongoDB ObjectId)
    // ----------
    private static String refKey(String entity, long rowId) {
        return entity + ":" + rowId;
    }

    private ObjectId oidFor(String entity, long rowId) {
        Document d = idRefs.find(Filters.eq("_id", refKey(entity, rowId))).first();
        return d == null ? null : d.getObjectId("oid");
    }

    private ObjectId getOrCreateOid(String entity, long rowId) {
        String key = refKey(entity, rowId);
        Document existing = idRefs.find(Filters.eq("_id", key)).first();
        if (existing != null && existing.getObjectId("oid") != null) {
            return existing.getObjectId("oid");
        }
        ObjectId oid = new ObjectId();
        saveIdRef(entity, rowId, oid);
        return oid;
    }

    private void saveIdRef(String entity, long rowId, ObjectId oid) {
        String key = refKey(entity, rowId);
        idRefs.replaceOne(Filters.eq("_id", key),
                new Document("_id", key)
                        .append("entity", entity)
                        .append("rowId", OrderDocs.mongoInt(rowId))
                        .append("oid", oid),
                new ReplaceOptions().upsert(true));
    }

    private void deleteIdRef(String entity, long rowId) {
        idRefs.deleteOne(Filters.eq("_id", refKey(entity, rowId)));
    }

    private void deleteIdRefs(String entity, Collection<Long> rowIds) {
        List<String> keys = new ArrayList<>(rowIds.size());
        for (Long id : rowIds) {
            keys.add(refKey(entity, id));
        }
        idRefs.deleteMany(Filters.in("_id", keys));
    }

    private Long rowIdFor(String entity, Object rawId) {
        if (rawId instanceof Number n) {
            return n.longValue();
        }
        if (rawId instanceof ObjectId oid) {
            Document d = idRefs.find(Filters.and(Filters.eq("entity", entity), Filters.eq("oid", oid))).first();
            return d == null ? null : ((Number) d.get("rowId")).longValue();
        }
        return null;
    }

    private Map<ObjectId, Long> oidToRowIdMap(String entity) {
        Map<ObjectId, Long> map = new LinkedHashMap<>();
        for (Document d : idRefs.find(Filters.eq("entity", entity))) {
            ObjectId oid = d.getObjectId("oid");
            Number rowId = (Number) d.get("rowId");
            if (oid != null && rowId != null) {
                map.put(oid, rowId.longValue());
            }
        }
        return map;
    }

    private Map<Long, ObjectId> rowIdToOidMap(String entity) {
        Map<Long, ObjectId> map = new LinkedHashMap<>();
        for (Document d : idRefs.find(Filters.eq("entity", entity))) {
            ObjectId oid = d.getObjectId("oid");
            Number rowId = (Number) d.get("rowId");
            if (oid != null && rowId != null) {
                map.put(rowId.longValue(), oid);
            }
        }
        return map;
    }

    private Document findDocByNumericId(String collection, Object rawId) {
        if (!(rawId instanceof Number n)) {
            return null;
        }
        long id = n.longValue();
        ObjectId oid = oidFor(collection, id);
        if (oid != null) {
            Document d = db.getCollection(collection).find(Filters.eq("_id", oid)).first();
            if (d != null) {
                return d;
            }
        }
        return db.getCollection(collection).find(Filters.eq("_id", OrderDocs.mongoInt(id))).first();
    }

    // ---------- value conversion ----------
    private Object toMongo(Field f, Object v) {
        if (v == null) {
            return null;
        }
        switch (f.type()) {
            case LONG:
                long num = ((Number) v).longValue();
                if (f.ref() != null) {
                    ObjectId refOid = oidFor(f.ref(), num);
                    return refOid != null ? refOid : OrderDocs.mongoInt(num);
                }
                return OrderDocs.mongoInt(num);
            case DECIMAL:
                return new Decimal128(((BigDecimal) v).setScale(2, RoundingMode.HALF_UP));
            case DATETIME:
                return ISO.format((LocalDateTime) v);
            default:
                return v;
        }
    }

    private Object fromMongo(Field f, Object v, Map<String, Map<ObjectId, Long>> refCache) {
        if (v == null) {
            return null;
        }
        switch (f.type()) {
            case LONG:
                if (v instanceof ObjectId oid && f.ref() != null) {
                    if (refCache != null) {
                        return refCache.computeIfAbsent(f.ref(), this::oidToRowIdMap).get(oid);
                    }
                    return rowIdFor(f.ref(), oid);
                }
                return ((Number) v).longValue();
            case INT:
                return ((Number) v).intValue();
            case DECIMAL:
                BigDecimal bd = v instanceof Decimal128 d ? d.bigDecimalValue() : new BigDecimal(v.toString());
                return bd.setScale(2, RoundingMode.HALF_UP);
            case BOOL:
                return v instanceof Number n ? Boolean.valueOf(n.intValue() != 0) : (Boolean) v;
            case DATETIME:
                return LocalDateTime.parse(v.toString());
            default:
                return v.toString();
        }
    }

    private Document toDoc(EntityDef def, ObjectId oid, Map<String, Object> row) {
        Document d = new Document("_id", oid);
        for (Field f : def.fields()) {
            Object v = row.get(f.name());
            if (v != null) {
                d.append(f.name(), toMongo(f, v));
            }
        }
        appendEnrichedNames(def, row, d);
        return d;
    }

    private void appendEnrichedNames(EntityDef def, Map<String, Object> row, Document d) {
        switch (def.name()) {
            case "products": {
                putIfNotNull(d, "categoryName", lookupName("categories", row.get("category_id")));
                putIfNotNull(d, "brandName", lookupName("brands", row.get("brand_id")));
                putIfNotNull(d, "supplierName", lookupName("suppliers", row.get("supplier_id")));
                break;
            }
            case "addresses": {
                putIfNotNull(d, "customerName", lookupName("customers", row.get("customer_id")));
                break;
            }
            case "reviews": {
                putIfNotNull(d, "productName", lookupName("products", row.get("product_id")));
                putIfNotNull(d, "customerName", lookupName("customers", row.get("customer_id")));
                break;
            }
            case "inventory_movements": {
                putIfNotNull(d, "productName", lookupName("products", row.get("product_id")));
                break;
            }
            case "shipments": {
                Object orderId = row.get("order_id");
                if (orderId instanceof Number n) {
                    Map<String, Object> orderDoc = loadOrder(n.longValue());
                    if (orderDoc != null) {
                        putIfNotNull(d, "customerName", orderDoc.get("customerName"));
                        putIfNotNull(d, "email", orderDoc.get("email"));
                        List<String> productNames = new ArrayList<>();
                        for (Map<String, Object> item : OrderDocs.items(orderDoc)) {
                            Object pn = item.get("productName");
                            if (pn != null) {
                                productNames.add(pn.toString());
                            }
                        }
                        if (!productNames.isEmpty()) {
                            d.append("productNames", productNames);
                        }
                    }
                }
                break;
            }
            default:
                break;
        }
    }

    private static void putIfNotNull(Document d, String key, Object value) {
        if (value != null) {
            d.append(key, value);
        }
    }

    private String lookupName(String collection, Object id) {
        Document doc = findDocByNumericId(collection, id);
        return doc == null ? null : doc.getString("name");
    }

    private Map<String, Object> fromDoc(EntityDef def, Document d, Long knownRowId,
            Map<String, Map<ObjectId, Long>> refCache) {
        Long id = knownRowId;
        if (id == null) {
            Object rawId = d.get("_id");
            if (rawId instanceof ObjectId oid) {
                id = refCache != null
                        ? refCache.computeIfAbsent(def.name(), this::oidToRowIdMap).get(oid)
                        : rowIdFor(def.name(), oid);
            } else if (rawId instanceof Number n) {
                id = n.longValue();
            }
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        for (Field f : def.fields()) {
            row.put(f.name(), fromMongo(f, d.get(f.name()), refCache));
        }
        return row;
    }

    /**
     * Java values (BigDecimal, LocalDateTime, Long) to what MongoDB stores, also
     * inside nested maps and lists.
     */
    private static Object encode(Object v) {
        if (v instanceof Long l) {
            return OrderDocs.mongoInt(l);
        }
        if (v instanceof BigDecimal b) {
            return new Decimal128(b.setScale(2, RoundingMode.HALF_UP));
        }
        if (v instanceof LocalDateTime t) {
            return ISO.format(t);
        }
        if (v instanceof Map<?, ?> m) {
            Document d = new Document();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                d.append((String) e.getKey(), encode(e.getValue()));
            }
            return d;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object o : l) {
                out.add(encode(o));
            }
            return out;
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private static Object decode(Object v) {
        if (v instanceof Decimal128 d) {
            return d.bigDecimalValue();
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put((String) e.getKey(), decode(e.getValue()));
            }
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object o : l) {
                out.add(decode(o));
            }
            return out;
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Document d) {
        return d == null ? null : (Map<String, Object>) decode(d);
    }

    // ---------- ids ----------
    private long nextId(String counter) {
        Document c = counters.findOneAndUpdate(Filters.eq("_id", counter), Updates.inc("seq", 1),
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
        return ((Number) c.get("seq")).longValue();
    }

    private void bumpCounter(String counter, long atLeast) {
        counters.updateOne(Filters.eq("_id", counter), Updates.max("seq", OrderDocs.mongoInt(atLeast)),
                new UpdateOptions().upsert(true));
    }

    // ---------- schema & migration ----------
    @Override
    public void init(List<EntityDef> defs) {
        for (EntityDef def : defs) {
            if (virtual(def)) {
                continue;
            }
            for (Field f : def.fields()) {
                if (f.ref() != null) {
                    col(def).createIndex(Indexes.ascending(f.name()));
                }
            }
        }
        orders().createIndex(Indexes.ascending("customerName"));
        orders().createIndex(Indexes.ascending("email"));
        orders().createIndex(Indexes.ascending("orderStatus"));
        idRefs.createIndex(Indexes.compoundIndex(Indexes.ascending("entity"), Indexes.ascending("rowId")));
        idRefs.createIndex(Indexes.compoundIndex(Indexes.ascending("entity"), Indexes.ascending("oid")));
        orderRefs.createIndex(Indexes.ascending("orderOid"));
        orderRefs.createIndex(Indexes.ascending("customerId"));
        orderRefs.createIndex(Indexes.ascending("items.itemId"));
        orderRefs.createIndex(Indexes.ascending("paymentId"));

        Document oldProduct = db.getCollection("products").find().first();
        if (oldProduct != null && !oldProduct.containsKey("category_id")) {
            throw new IllegalStateException("MongoDB database '" + db.getName() + "' still has OLD data from an "
                    + "earlier version (products without category_id). In mongosh run:  use " + db.getName()
                    + "  then  db.dropDatabase()  and start the app again.");
        }
        Document oldOrder = orders().find().first();
        if (oldOrder != null && oldOrder.containsKey("customer_id") && !oldOrder.containsKey("items")) {
            throw new IllegalStateException("MongoDB database '" + db.getName() + "' has orders in the OLD format. "
                    + "Orders are now stored as one document with items inside. In mongosh run:  use " + db.getName()
                    + "  then  db.dropDatabase()  and start the app again.");
        }

        // Migrate all collections in topological Entities.ALL order to ObjectId _id &
        // ObjectId refs
        for (EntityDef def : defs) {
            if (def.name().equals("orders")) {
                migrateOrders();
            } else if (!virtual(def)) {
                migrateCollection(def);
            }
        }
    }

    private void migrateCollection(EntityDef def) {
        MongoCollection<Document> c = col(def);
        List<Document> existingDocs = new ArrayList<>();
        for (Document d : c.find()) {
            existingDocs.add(d);
        }
        long maxId = 0;
        for (Document d : existingDocs) {
            Object rawId = d.get("_id");
            long id;
            ObjectId oid;
            if (rawId instanceof ObjectId existingOid) {
                Long mapped = rowIdFor(def.name(), existingOid);
                id = mapped != null ? mapped : nextId(def.name());
                oid = existingOid;
                saveIdRef(def.name(), id, oid);
            } else {
                id = ((Number) rawId).longValue();
                oid = getOrCreateOid(def.name(), id);
            }
            maxId = Math.max(maxId, id);

            Map<String, Object> row = fromDoc(def, d, id, null);
            Document target = toDoc(def, oid, row);
            if (!d.equals(target)) {
                saveDoc(c, d, target);
            }
        }
        if (maxId > 0) {
            bumpCounter(def.name(), maxId);
        }
    }

    private void migrateOrders() {
        List<Document> existingOrders = new ArrayList<>();
        for (Document d : orders().find()) {
            existingOrders.add(d);
        }
        long maxId = 0;
        for (Document d : existingOrders) {
            Map<String, Object> doc = asMap(d);
            Object rawId = doc.get("_id");
            long orderId;
            ObjectId oid;
            Map<String, Object> existingRef;

            if (rawId instanceof ObjectId existingOid) {
                oid = existingOid;
                existingRef = asMap(orderRefs.find(Filters.eq("orderOid", existingOid)).first());
                if (existingRef != null && existingRef.get("_id") != null) {
                    orderId = OrderDocs.lng(existingRef.get("_id"));
                } else {
                    Long mapped = rowIdFor("orders", existingOid);
                    orderId = mapped != null ? mapped : nextId("orders");
                }
                saveIdRef("orders", orderId, oid);
            } else {
                orderId = OrderDocs.lng(rawId);
                existingRef = loadOrderRef(orderId);
                oid = existingRef != null && existingRef.get("orderOid") instanceof ObjectId existingOid
                        ? existingOid
                        : getOrCreateOid("orders", orderId);
                saveIdRef("orders", orderId, oid);
            }
            maxId = Math.max(maxId, orderId);

            if (OrderDocs.needsMigration(doc, existingRef)) {
                OrderDocs.MigrationPair pair = OrderDocs.migrateOrder(
                        orderId,
                        oid,
                        doc,
                        existingRef,
                        this::fallbackCustomerRow,
                        this::couponCode,
                        this::productIdByName,
                        this::productDetails);
                Document existingRefDoc = orderRefs.find(Filters.eq("_id", OrderDocs.mongoInt(orderId))).first();
                saveDoc(orderRefs, existingRefDoc, (Document) encode(pair.ref()));
                saveDoc(orders(), d, (Document) encode(pair.doc()));
            }
        }
        if (maxId > 0) {
            bumpCounter("orders", maxId);
        }
    }

    private static void saveDoc(MongoCollection<Document> col, Document existing, Document replacement) {
        Object oldId = existing == null ? null : existing.get("_id");
        Object newId = replacement.get("_id");
        if (oldId != null && !oldId.getClass().equals(newId.getClass())) {
            col.deleteOne(Filters.eq("_id", oldId));
            col.insertOne(replacement);
        } else {
            col.replaceOne(Filters.eq("_id", newId), replacement, new ReplaceOptions().upsert(true));
        }
    }

    // ---------- reads ----------
    @Override
    public List<Map<String, Object>> findAll(EntityDef def) {
        if (virtual(def)) {
            return virtualAll(def);
        }
        Map<String, Map<ObjectId, Long>> refCache = new LinkedHashMap<>();
        refCache.put(def.name(), oidToRowIdMap(def.name()));
        for (Field f : def.fields()) {
            if (f.ref() != null && !refCache.containsKey(f.ref())) {
                refCache.put(f.ref(), oidToRowIdMap(f.ref()));
            }
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document d : col(def).find()) {
            Map<String, Object> row = fromDoc(def, d, null, refCache);
            if (row.get("id") != null) {
                list.add(row);
            }
        }
        list.sort(Comparator.comparingLong(r -> (Long) r.get("id")));
        return list;
    }

    @Override
    public Optional<Map<String, Object>> findById(EntityDef def, long id) {
        if (virtual(def)) {
            return virtualById(def, id);
        }
        Document d = findDocByNumericId(def.name(), id);
        return d == null ? Optional.empty() : Optional.of(fromDoc(def, d, id, null));
    }

    @Override
    public List<Map<String, Object>> findWhere(EntityDef def, String field, Object value) {
        if (!field.equals("id") && def.field(field) == null) {
            throw new IllegalArgumentException("Unknown field " + field);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        if (virtual(def)) {
            for (Map<String, Object> row : virtualAll(def)) {
                if (sameValue(row.get(field), value)) {
                    list.add(row);
                }
            }
            return list;
        }
        Bson filter;
        if (field.equals("id")) {
            if (!(value instanceof Number n)) {
                return list;
            }
            ObjectId oid = oidFor(def.name(), n.longValue());
            filter = oid != null ? Filters.eq("_id", oid) : Filters.eq("_id", OrderDocs.mongoInt(n));
        } else {
            Field f = def.field(field);
            if (f.ref() != null && value instanceof Number n) {
                ObjectId targetOid = oidFor(f.ref(), n.longValue());
                if (targetOid == null) {
                    return list;
                }
                filter = Filters.eq(field, targetOid);
            } else {
                filter = Filters.eq(field, toMongo(f, value));
            }
        }
        for (Document d : col(def).find(filter)) {
            Map<String, Object> row = fromDoc(def, d, null, null);
            if (row.get("id") != null) {
                list.add(row);
            }
        }
        list.sort(Comparator.comparingLong(r -> (Long) r.get("id")));
        return list;
    }

    private static boolean sameValue(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            return x.longValue() == y.longValue();
        }
        return Objects.equals(a, b);
    }

    @Override
    public int count(EntityDef def) {
        if (def.name().equals("orders")) {
            return (int) orders().countDocuments();
        }
        return virtual(def) ? virtualAll(def).size() : (int) col(def).countDocuments();
    }

    // ---------- writes ----------
    @Override
    public long insert(EntityDef def, Map<String, Object> values) {
        long id = nextId(def.name());
        if (virtual(def)) {
            virtualInsert(def, id, values);
        } else {
            ObjectId oid = getOrCreateOid(def.name(), id);
            col(def).insertOne(toDoc(def, oid, values));
        }
        record(def.name(), id, false);
        return id;
    }

    @Override
    public void update(EntityDef def, long id, Map<String, Object> values) {
        if (virtual(def)) {
            virtualUpdate(def, id, values);
        } else {
            ObjectId oid = getOrCreateOid(def.name(), id);
            Document existing = findDocByNumericId(def.name(), id);
            saveDoc(col(def), existing, toDoc(def, oid, values));
        }
        record(def.name(), id, false);
    }

    @Override
    public void delete(EntityDef def, long id) {
        if (virtual(def)) {
            virtualDelete(def, id);
        } else {
            ObjectId oid = oidFor(def.name(), id);
            if (oid != null) {
                col(def).deleteOne(Filters.eq("_id", oid));
            }
            col(def).deleteOne(Filters.eq("_id", OrderDocs.mongoInt(id)));
            deleteIdRef(def.name(), id);
        }
        record(def.name(), id, true);
    }

    @Override
    public boolean adjustStock(long productId, int delta, LocalDateTime now) {
        ObjectId oid = oidFor("products", productId);
        Object targetId = oid != null ? oid : OrderDocs.mongoInt(productId);
        Bson filter = delta < 0
                ? Filters.and(Filters.eq("_id", targetId), Filters.gte("stock", -delta))
                : Filters.eq("_id", targetId);
        boolean changed = db.getCollection("products").updateOne(filter,
                Updates.combine(Updates.inc("stock", delta), Updates.set("updated_at", ISO.format(now))))
                .getModifiedCount() == 1;
        if (changed) {
            record("products", productId, false);
        }
        return changed;
    }

    // ---------- order documents ----------
    private Map<String, Object> loadOrderRef(long orderId) {
        return asMap(orderRefs.find(Filters.eq("_id", OrderDocs.mongoInt(orderId))).first());
    }

    private Map<String, Object> loadOrder(long orderId) {
        Map<String, Object> ref = loadOrderRef(orderId);
        if (ref != null && ref.get("orderOid") instanceof ObjectId oid) {
            Map<String, Object> doc = asMap(orders().find(Filters.eq("_id", oid)).first());
            if (doc != null) {
                return doc;
            }
        }
        ObjectId mapped = oidFor("orders", orderId);
        if (mapped != null) {
            Map<String, Object> doc = asMap(orders().find(Filters.eq("_id", mapped)).first());
            if (doc != null) {
                return doc;
            }
        }
        return asMap(orders().find(Filters.eq("_id", OrderDocs.mongoInt(orderId))).first());
    }

    private OrderBundle loadBundle(long orderId) {
        Map<String, Object> ref = loadOrderRef(orderId);
        Map<String, Object> doc = null;
        if (ref != null && ref.get("orderOid") instanceof ObjectId oid) {
            doc = asMap(orders().find(Filters.eq("_id", oid)).first());
        }
        if (doc == null) {
            ObjectId mapped = oidFor("orders", orderId);
            if (mapped != null) {
                doc = asMap(orders().find(Filters.eq("_id", mapped)).first());
            }
        }
        if (doc == null) {
            doc = asMap(orders().find(Filters.eq("_id", OrderDocs.mongoInt(orderId))).first());
        }
        if (doc == null) {
            return null;
        }
        if (ref == null) {
            ObjectId oid = doc.get("_id") instanceof ObjectId o ? o : getOrCreateOid("orders", orderId);
            ref = OrderDocs.stubRef(orderId, oid);
        }
        return new OrderBundle(orderId, doc, ref);
    }

    private OrderBundle requireOrder(Object orderId) {
        if (orderId == null) {
            throw new IllegalArgumentException("Order null does not exist");
        }
        long id = ((Number) orderId).longValue();
        OrderBundle bundle = loadBundle(id);
        if (bundle == null) {
            throw new IllegalArgumentException("Order " + orderId + " does not exist");
        }
        return bundle;
    }

    private void saveOrderPair(long orderId, Map<String, Object> doc, Map<String, Object> ref) {
        ObjectId oid = doc.get("_id") instanceof ObjectId o ? o
                : (ref.get("orderOid") instanceof ObjectId ro ? ro : getOrCreateOid("orders", orderId));
        doc.put("_id", oid);
        ref.put("_id", OrderDocs.mongoInt(orderId));
        ref.put("orderOid", oid);
        saveIdRef("orders", orderId, oid);

        Document existingOrder = orders().find(Filters.eq("_id", oid)).first();
        if (existingOrder == null) {
            existingOrder = orders().find(Filters.eq("_id", OrderDocs.mongoInt(orderId))).first();
        }
        Document existingRef = orderRefs.find(Filters.eq("_id", OrderDocs.mongoInt(orderId))).first();
        saveDoc(orders(), existingOrder, (Document) encode(doc));
        saveDoc(orderRefs, existingRef, (Document) encode(ref));
    }

    private Map<String, Object> customerRow(Object customerId) {
        return customerId == null ? null
                : findById(Entities.get("customers"), ((Number) customerId).longValue()).orElse(null);
    }

    private String couponCode(Object couponId) {
        if (couponId == null) {
            return null;
        }
        return findById(Entities.get("coupons"), ((Number) couponId).longValue())
                .map(r -> (String) r.get("code")).orElse(null);
    }

    private Map<String, Object> productDetails(Object productId) {
        Document d = findDocByNumericId("products", productId);
        if (d == null) {
            return null;
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sku", d.getString("sku"));
        details.put("name", d.getString("name"));
        details.put("image_url", d.getString("image_url"));
        details.put("description", d.getString("description"));
        details.put("stock", d.get("stock"));
        details.put("active", d.get("active"));
        details.put("updated_at", d.get("updated_at"));
        details.put("categoryName", d.getString("categoryName") != null
                ? d.getString("categoryName")
                : refFieldName("categories", d.get("category_id")));
        details.put("brandName", d.getString("brandName") != null
                ? d.getString("brandName")
                : refFieldName("brands", d.get("brand_id")));
        details.put("supplierName", d.getString("supplierName") != null
                ? d.getString("supplierName")
                : refFieldName("suppliers", d.get("supplier_id")));
        return details;
    }

    private String refFieldName(String collection, Object rawId) {
        if (rawId instanceof ObjectId oid) {
            Document d = db.getCollection(collection).find(Filters.eq("_id", oid)).first();
            return d == null ? null : d.getString("name");
        }
        return lookupName(collection, rawId);
    }

    private Map<String, Object> fallbackCustomerRow(Map<String, Object> orderDoc) {
        Object email = orderDoc.get("email");
        if (email != null) {
            Document d = db.getCollection("customers").find(Filters.eq("email", email.toString())).first();
            if (d != null) {
                return fromDoc(Entities.get("customers"), d, null, null);
            }
        }
        Object name = orderDoc.get("customerName");
        if (name != null) {
            Document d = db.getCollection("customers").find(Filters.eq("name", name.toString())).first();
            if (d != null) {
                return fromDoc(Entities.get("customers"), d, null, null);
            }
        }
        return null;
    }

    private Long fallbackCustomerId(Map<String, Object> orderDoc) {
        Map<String, Object> c = fallbackCustomerRow(orderDoc);
        return c == null ? null : (Long) c.get("id");
    }

    private Long fallbackCouponId(Map<String, Object> orderDoc) {
        Object code = orderDoc.get("couponCode");
        if (code == null) {
            return null;
        }
        Document d = db.getCollection("coupons").find(Filters.eq("code", code.toString())).first();
        return d == null ? null : rowIdFor("coupons", d.get("_id"));
    }

    private Long productIdByName(String name) {
        if (name == null) {
            return null;
        }
        Document d = db.getCollection("products").find(Filters.eq("name", name)).first();
        return d == null ? null : rowIdFor("products", d.get("_id"));
    }

    private static Map<String, Object> withId(Map<String, Object> values, long id) {
        Map<String, Object> row = new LinkedHashMap<>(values);
        row.put("id", id);
        return row;
    }

    private List<Map<String, Object>> virtualAll(EntityDef def) {
        Map<Object, Map<String, Object>> docsById = new LinkedHashMap<>();
        for (Document d : orders().find()) {
            Map<String, Object> doc = asMap(d);
            docsById.put(doc.get("_id"), doc);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Document rd : orderRefs.find().sort(Sorts.ascending("_id"))) {
            Map<String, Object> ref = asMap(rd);
            Object oid = ref.get("orderOid");
            Map<String, Object> doc = oid != null ? docsById.get(oid) : null;
            if (doc == null) {
                doc = docsById.get(ref.get("_id"));
            }
            if (doc == null) {
                continue;
            }
            appendVirtualRows(def, doc, ref, rows);
        }

        if (!def.name().equals("orders")) {
            rows.sort(Comparator.comparingLong(r -> (Long) r.get("id")));
        }
        return rows;
    }

    private void appendVirtualRows(EntityDef def, Map<String, Object> doc, Map<String, Object> ref,
            List<Map<String, Object>> rows) {
        switch (def.name()) {
            case "orders":
                rows.add(OrderDocs.orderRow(doc, ref,
                        ref != null && ref.get("customerId") != null ? null : fallbackCustomerId(doc),
                        ref != null && ref.get("couponId") != null ? null : fallbackCouponId(doc)));
                break;
            case "order_items":
                rows.addAll(OrderDocs.itemRows(doc, ref, this::productIdByName));
                break;
            default:
                Map<String, Object> payment = OrderDocs.paymentRow(doc, ref);
                if (payment != null) {
                    rows.add(payment);
                }
                break;
        }
    }

    private Optional<Map<String, Object>> virtualById(EntityDef def, long id) {
        Number mongoId = OrderDocs.mongoInt(id);
        switch (def.name()) {
            case "orders": {
                OrderBundle bundle = loadBundle(id);
                if (bundle == null) {
                    return Optional.empty();
                }
                return Optional.of(OrderDocs.orderRow(bundle.doc(), bundle.ref(),
                        bundle.ref().get("customerId") != null ? null : fallbackCustomerId(bundle.doc()),
                        bundle.ref().get("couponId") != null ? null : fallbackCouponId(bundle.doc())));
            }
            case "order_items": {
                Map<String, Object> ref = asMap(orderRefs.find(Filters.eq("items.itemId", mongoId)).first());
                if (ref == null) {
                    return Optional.empty();
                }
                OrderBundle bundle = loadBundle(OrderDocs.lng(ref.get("_id")));
                if (bundle == null) {
                    return Optional.empty();
                }
                return OrderDocs.itemRows(bundle.doc(), bundle.ref(), this::productIdByName).stream()
                        .filter(r -> Objects.equals(r.get("id"), id))
                        .findFirst();
            }
            default: {
                Map<String, Object> ref = asMap(orderRefs.find(Filters.eq("paymentId", mongoId)).first());
                if (ref == null) {
                    return Optional.empty();
                }
                OrderBundle bundle = loadBundle(OrderDocs.lng(ref.get("_id")));
                return bundle == null ? Optional.empty()
                        : Optional.ofNullable(OrderDocs.paymentRow(bundle.doc(), bundle.ref()));
            }
        }
    }

    private void virtualInsert(EntityDef def, long id, Map<String, Object> values) {
        Map<String, Object> row = withId(values, id);
        switch (def.name()) {
            case "orders": {
                ObjectId oid = getOrCreateOid("orders", id);
                Map<String, Object> doc = OrderDocs.newOrder(oid, row,
                        customerRow(values.get("customer_id")),
                        couponCode(values.get("coupon_id")));
                Map<String, Object> ref = OrderDocs.newOrderRef(oid, row);
                saveOrderPair(id, doc, ref);
                break;
            }
            case "order_items": {
                OrderBundle bundle = requireOrder(values.get("order_id"));
                OrderDocs.putItem(bundle.doc(), bundle.ref(), row, productDetails(values.get("product_id")));
                saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                record("orders", bundle.orderId(), false);
                break;
            }
            default: {
                OrderBundle bundle = requireOrder(values.get("order_id"));
                if (bundle.ref().get("paymentId") != null) {
                    throw new IllegalArgumentException("This order already has a payment");
                }
                OrderDocs.setPayment(bundle.doc(), bundle.ref(), row);
                saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                break;
            }
        }
    }

    private void virtualUpdate(EntityDef def, long id, Map<String, Object> values) {
        Map<String, Object> row = withId(values, id);
        Number mongoId = OrderDocs.mongoInt(id);
        switch (def.name()) {
            case "orders": {
                OrderBundle bundle = requireOrder(id);
                OrderDocs.applyOrder(bundle.doc(), bundle.ref(), row,
                        customerRow(values.get("customer_id")),
                        couponCode(values.get("coupon_id")));
                saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                break;
            }
            case "order_items": {
                Map<String, Object> oldRef = asMap(orderRefs.find(Filters.eq("items.itemId", mongoId)).first());
                if (oldRef != null
                        && !Objects.equals(OrderDocs.lng(oldRef.get("_id")), OrderDocs.lng(values.get("order_id")))) {
                    OrderBundle oldBundle = loadBundle(OrderDocs.lng(oldRef.get("_id")));
                    if (oldBundle != null) {
                        OrderDocs.removeItem(oldBundle.doc(), oldBundle.ref(), id);
                        saveOrderPair(oldBundle.orderId(), oldBundle.doc(), oldBundle.ref());
                        record("orders", oldBundle.orderId(), false);
                    }
                }
                OrderBundle bundle = requireOrder(values.get("order_id"));
                OrderDocs.putItem(bundle.doc(), bundle.ref(), row, productDetails(values.get("product_id")));
                saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                record("orders", bundle.orderId(), false);
                break;
            }
            default: {
                Map<String, Object> oldRef = asMap(orderRefs.find(Filters.eq("paymentId", mongoId)).first());
                if (oldRef != null
                        && !Objects.equals(OrderDocs.lng(oldRef.get("_id")), OrderDocs.lng(values.get("order_id")))) {
                    OrderBundle oldBundle = loadBundle(OrderDocs.lng(oldRef.get("_id")));
                    if (oldBundle != null) {
                        OrderDocs.clearPayment(oldBundle.doc(), oldBundle.ref());
                        saveOrderPair(oldBundle.orderId(), oldBundle.doc(), oldBundle.ref());
                    }
                    oldRef = null;
                }
                OrderBundle bundle = requireOrder(values.get("order_id"));
                if (oldRef == null && bundle.ref().get("paymentId") != null) {
                    throw new IllegalArgumentException("This order already has a payment");
                }
                OrderDocs.setPayment(bundle.doc(), bundle.ref(), row);
                saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                break;
            }
        }
    }

    private void virtualDelete(EntityDef def, long id) {
        Number mongoId = OrderDocs.mongoInt(id);
        switch (def.name()) {
            case "orders": {
                Map<String, Object> ref = loadOrderRef(id);
                if (ref != null && ref.get("orderOid") instanceof ObjectId oid) {
                    orders().deleteOne(Filters.eq("_id", oid));
                }
                ObjectId mapped = oidFor("orders", id);
                if (mapped != null) {
                    orders().deleteOne(Filters.eq("_id", mapped));
                }
                orders().deleteOne(Filters.eq("_id", mongoId));
                orderRefs.deleteOne(Filters.eq("_id", mongoId));
                deleteIdRef("orders", id);
                break;
            }
            case "order_items": {
                Map<String, Object> ref = asMap(orderRefs.find(Filters.eq("items.itemId", mongoId)).first());
                if (ref != null) {
                    OrderBundle bundle = loadBundle(OrderDocs.lng(ref.get("_id")));
                    if (bundle != null) {
                        OrderDocs.removeItem(bundle.doc(), bundle.ref(), id);
                        saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                        record("orders", bundle.orderId(), false);
                    }
                }
                break;
            }
            default: {
                Map<String, Object> ref = asMap(orderRefs.find(Filters.eq("paymentId", mongoId)).first());
                if (ref != null) {
                    OrderBundle bundle = loadBundle(OrderDocs.lng(ref.get("_id")));
                    if (bundle != null) {
                        OrderDocs.clearPayment(bundle.doc(), bundle.ref());
                        saveOrderPair(bundle.orderId(), bundle.doc(), bundle.ref());
                    }
                }
                break;
            }
        }
    }

    private record OrderBundle(long orderId, Map<String, Object> doc, Map<String, Object> ref) {
    }

    // ---------- change log ----------
    private void record(String entity, long id, boolean deleted) {
        String key = entity + ":" + id;
        changes.replaceOne(Filters.eq("_id", key),
                new Document("_id", key).append("entity", entity).append("rowId", OrderDocs.mongoInt(id))
                        .append("op", deleted ? "DELETE" : "SAVE")
                        .append("changedAt", ISO.format(LocalDateTime.now().withNano(0))),
                new ReplaceOptions().upsert(true));
    }

    @Override
    public List<Change> readChanges() {
        List<Change> list = new ArrayList<>();
        for (Document d : changes.find().sort(Sorts.ascending("changedAt"))) {
            list.add(new Change(d.getString("entity"), ((Number) d.get("rowId")).longValue(),
                    "DELETE".equals(d.getString("op"))));
        }
        return list;
    }

    @Override
    public int countChanges() {
        return (int) changes.countDocuments();
    }

    @Override
    public void clearChanges() {
        changes.deleteMany(new Document());
    }

    // ---------- synchronization ----------
    @Override
    public void upsertAll(EntityDef def, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return;
        }
        long max = 0;
        if (virtual(def)) {
            for (Map<String, Object> row : rows) {
                virtualUpsert(def, row);
                max = Math.max(max, (Long) row.get("id"));
            }
        } else {
            Map<Long, ObjectId> existingOids = rowIdToOidMap(def.name());
            List<WriteModel<Document>> ops = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                long id = ((Number) row.get("id")).longValue();
                ObjectId oid = existingOids.get(id);
                if (oid == null) {
                    oid = getOrCreateOid(def.name(), id);
                }
                Document existing = col(def).find(Filters.eq("_id", oid)).first();
                if (existing == null) {
                    existing = col(def).find(Filters.eq("_id", OrderDocs.mongoInt(id))).first();
                }
                Document target = toDoc(def, oid, row);
                if (existing != null && !existing.get("_id").getClass().equals(target.get("_id").getClass())) {
                    saveDoc(col(def), existing, target);
                } else {
                    ops.add(new ReplaceOneModel<>(Filters.eq("_id", oid), target,
                            new ReplaceOptions().upsert(true)));
                }
                max = Math.max(max, id);
            }
            if (!ops.isEmpty()) {
                col(def).bulkWrite(ops);
            }
        }
        bumpCounter(def.name(), max);
    }

    private void virtualUpsert(EntityDef def, Map<String, Object> row) {
        long id = (Long) row.get("id");
        Number mongoId = OrderDocs.mongoInt(id);
        switch (def.name()) {
            case "orders": {
                OrderBundle bundle = loadBundle(id);
                Map<String, Object> customer = customerRow(row.get("customer_id"));
                String code = couponCode(row.get("coupon_id"));
                if (bundle == null) {
                    ObjectId oid = getOrCreateOid("orders", id);
                    Map<String, Object> doc = OrderDocs.newOrder(oid, row, customer, code);
                    Map<String, Object> ref = OrderDocs.newOrderRef(oid, row);
                    saveOrderPair(id, doc, ref);
                } else {
                    OrderDocs.applyOrder(bundle.doc(), bundle.ref(), row, customer, code);
                    saveOrderPair(id, bundle.doc(), bundle.ref());
                }
                break;
            }
            case "order_items": {
                long orderId = (Long) row.get("order_id");
                Map<String, Object> elsewhereRef = asMap(orderRefs.find(Filters.and(
                        Filters.eq("items.itemId", mongoId),
                        Filters.ne("_id", OrderDocs.mongoInt(orderId)))).first());
                if (elsewhereRef != null) {
                    OrderBundle elsewhere = loadBundle(OrderDocs.lng(elsewhereRef.get("_id")));
                    if (elsewhere != null) {
                        OrderDocs.removeItem(elsewhere.doc(), elsewhere.ref(), id);
                        saveOrderPair(elsewhere.orderId(), elsewhere.doc(), elsewhere.ref());
                    }
                }
                OrderBundle bundle = loadBundle(orderId);
                Map<String, Object> doc;
                Map<String, Object> ref;
                if (bundle == null) {
                    ObjectId oid = getOrCreateOid("orders", orderId);
                    doc = OrderDocs.stub(oid);
                    ref = OrderDocs.stubRef(orderId, oid);
                } else {
                    doc = bundle.doc();
                    ref = bundle.ref();
                }
                OrderDocs.putItem(doc, ref, row, productDetails(row.get("product_id")));
                saveOrderPair(orderId, doc, ref);
                break;
            }
            default: {
                long orderId = (Long) row.get("order_id");
                Map<String, Object> elsewhereRef = asMap(orderRefs.find(Filters.and(
                        Filters.eq("paymentId", mongoId),
                        Filters.ne("_id", OrderDocs.mongoInt(orderId)))).first());
                if (elsewhereRef != null) {
                    OrderBundle elsewhere = loadBundle(OrderDocs.lng(elsewhereRef.get("_id")));
                    if (elsewhere != null) {
                        OrderDocs.clearPayment(elsewhere.doc(), elsewhere.ref());
                        saveOrderPair(elsewhere.orderId(), elsewhere.doc(), elsewhere.ref());
                    }
                }
                OrderBundle bundle = loadBundle(orderId);
                Map<String, Object> doc;
                Map<String, Object> ref;
                if (bundle == null) {
                    ObjectId oid = getOrCreateOid("orders", orderId);
                    doc = OrderDocs.stub(oid);
                    ref = OrderDocs.stubRef(orderId, oid);
                } else {
                    doc = bundle.doc();
                    ref = bundle.ref();
                }
                OrderDocs.setPayment(doc, ref, row);
                saveOrderPair(orderId, doc, ref);
                break;
            }
        }
    }

    @Override
    public void deleteIds(EntityDef def, Collection<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        if (virtual(def)) {
            for (Long id : ids) {
                virtualDelete(def, id);
            }
        } else {
            Map<Long, ObjectId> map = rowIdToOidMap(def.name());
            List<ObjectId> oids = new ArrayList<>();
            List<Number> mongoIds = new ArrayList<>();
            for (Long id : ids) {
                ObjectId oid = map.get(id);
                if (oid != null) {
                    oids.add(oid);
                }
                mongoIds.add(OrderDocs.mongoInt(id));
            }
            if (!oids.isEmpty()) {
                col(def).deleteMany(Filters.in("_id", oids));
            }
            col(def).deleteMany(Filters.in("_id", mongoIds));
            deleteIdRefs(def.name(), ids);

        }
    }

    // ---------- state ----------
    @Override
    public Optional<DbState> readState() {
        Document d = state.find(Filters.eq("_id", 1)).first();
        if (d == null) {
            return Optional.empty();
        }
        return Optional.of(new DbState(DbName.parse(d.getString("activeDb")),
                ((Number) d.get("switchSeq")).longValue()));
    }

    @Override
    public void saveState(DbName live, long seq, LocalDateTime at) {
        state.replaceOne(Filters.eq("_id", 1),
                new Document("_id", 1).append("activeDb", live.name()).append("switchSeq", OrderDocs.mongoInt(seq))
                        .append("switchedAt", ISO.format(at)),
                new ReplaceOptions().upsert(true));
    }

    @Override
    public <T> T inTransaction(Supplier<T> work) {
        return work.get();
    }
}
