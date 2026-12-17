package com.example.dbswitch.service;

import com.example.dbswitch.config.DatabaseRouter;
import com.example.dbswitch.model.Coerce;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.Entities;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.Errors;
import com.example.dbswitch.model.Field;
import com.example.dbswitch.store.DataStore;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Generic create / read / update / delete for all 13 tables, with validation and reference checks. */
@Service
public class EntityService {

    private static final Map<String, String> UNIQUE = Map.of(
            "products", "sku", "customers", "email", "coupons", "code");

    private final DatabaseRouter router;
    private final WriteGate gate;

    public EntityService(DatabaseRouter router, WriteGate gate) {
        this.router = router;
        this.gate = gate;
    }

    public List<Map<String, Object>> list(DbName db, String entity) {
        EntityDef def = Entities.get(entity);
        DataStore store = router.store(db);
        List<Map<String, Object>> rows = store.findAll(def);
        return enrichList(store, def, rows);
    }

    public Map<String, Object> get(DbName db, String entity, long id) {
        EntityDef def = Entities.get(entity);
        DataStore store = router.store(db);
        Map<String, Object> row = store.findById(def, id)
                .orElseThrow(() -> new Errors.NotFound(def.label() + " #" + id + " not found"));
        return enrichOne(store, def, row);
    }

    public Map<String, Object> create(String entity, Map<String, Object> body) {
        EntityDef def = Entities.get(entity);
        return gate.write(() -> {
            DataStore store = router.activeStore();
            Map<String, Object> created = store.inTransaction(() -> doCreate(store, def, body));
            return enrichOne(store, def, created);
        });
    }

    public Map<String, Object> update(String entity, long id, Map<String, Object> body) {
        EntityDef def = Entities.get(entity);
        return gate.write(() -> {
            DataStore store = router.activeStore();
            Map<String, Object> updated = store.inTransaction(() -> doUpdate(store, def, id, body));
            return enrichOne(store, def, updated);
        });
    }

    public void delete(String entity, long id) {
        EntityDef def = Entities.get(entity);
        gate.write(() -> {
            DataStore store = router.activeStore();
            return store.inTransaction(() -> {
                doDelete(store, def, id);
                return id;
            });
        });
    }

    // ---- operations ----
    private Map<String, Object> doCreate(DataStore store, EntityDef def, Map<String, Object> body) {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        Map<String, Object> row = Coerce.row(def, body);
        row.remove("id");
        autoFill(def, row, now, true);
        check(store, def, row, 0L);
        long id = store.insert(def, row);
        return store.findById(def, id).orElseThrow();
    }

    private Map<String, Object> doUpdate(DataStore store, EntityDef def, long id, Map<String, Object> body) {
        Map<String, Object> existing = store.findById(def, id)
                .orElseThrow(() -> new Errors.NotFound(def.label() + " #" + id + " not found"));
        Map<String, Object> row = new LinkedHashMap<>(existing);
        Map<String, Object> incoming = Coerce.row(def, body);
        incoming.remove("id");
        row.putAll(incoming);
        autoFill(def, row, LocalDateTime.now().withNano(0), false);
        check(store, def, row, id);
        store.update(def, id, row);
        return store.findById(def, id).orElseThrow();
    }

    private void doDelete(DataStore store, EntityDef def, long id) {
        store.findById(def, id).orElseThrow(() -> new Errors.NotFound(def.label() + " #" + id + " not found"));
        for (EntityDef other : Entities.ALL) {
            for (Field f : other.fields()) {
                if (def.name().equals(f.ref())) {
                    int users = store.findWhere(other, f.name(), id).size();
                    if (users > 0) {
                        throw new Errors.Conflict("Cannot delete this record: it is used by " + users
                                + " record(s) in " + other.label());
                    }
                }
            }
        }
        store.delete(def, id);
    }

    // ---- response enrichment (human-readable names & nested order details for API / UI) ----
    private Map<String, Object> enrichOne(DataStore store, EntityDef def, Map<String, Object> row) {
        List<Map<String, Object>> list = enrichList(store, def, List.of(row), true);
        return list.get(0);
    }

    private List<Map<String, Object>> enrichList(DataStore store, EntityDef def, List<Map<String, Object>> rows) {
        return enrichList(store, def, rows, false);
    }

    private List<Map<String, Object>> enrichList(DataStore store, EntityDef def,
                                                 List<Map<String, Object>> rows, boolean singleRow) {
        if (rows.isEmpty()) {
            return rows;
        }
        Lookup lookup = new Lookup(store, singleRow);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> enriched = new LinkedHashMap<>(row);
            enrichRow(def.name(), enriched, lookup);
            out.add(enriched);
        }
        return out;
    }

    private void enrichRow(String entity, Map<String, Object> row, Lookup lookup) {
        switch (entity) {
            case "products": {
                putField(row, "categoryName", lookup.field("categories", row.get("category_id"), "name"));
                putField(row, "brandName", lookup.field("brands", row.get("brand_id"), "name"));
                putField(row, "supplierName", lookup.field("suppliers", row.get("supplier_id"), "name"));
                break;
            }
            case "addresses": {
                putField(row, "customerName", lookup.field("customers", row.get("customer_id"), "name"));
                break;
            }
            case "reviews": {
                putField(row, "productName", lookup.field("products", row.get("product_id"), "name"));
                putField(row, "customerName", lookup.field("customers", row.get("customer_id"), "name"));
                break;
            }
            case "inventory_movements": {
                putField(row, "productName", lookup.field("products", row.get("product_id"), "name"));
                break;
            }
            case "order_items": {
                putField(row, "productName", lookup.field("products", row.get("product_id"), "name"));
                Map<String, Object> order = lookup.byId("orders", row.get("order_id"));
                if (order != null) {
                    putField(row, "customerName", lookup.field("customers", order.get("customer_id"), "name"));
                }
                break;
            }
            case "payments": {
                Map<String, Object> order = lookup.byId("orders", row.get("order_id"));
                if (order != null) {
                    putField(row, "customerName", lookup.field("customers", order.get("customer_id"), "name"));
                }
                break;
            }
            case "shipments": {
                Object orderId = row.get("order_id");
                Map<String, Object> order = lookup.byId("orders", orderId);
                if (order != null) {
                    Map<String, Object> customer = lookup.byId("customers", order.get("customer_id"));
                    if (customer != null) {
                        putField(row, "customerName", customer.get("name"));
                        putField(row, "email", customer.get("email"));
                    }
                    List<String> productNames = new ArrayList<>();
                    for (Map<String, Object> item : lookup.itemsForOrder(orderId)) {
                        Object pn = lookup.field("products", item.get("product_id"), "name");
                        if (pn != null) {
                            productNames.add(pn.toString());
                        }
                    }
                    if (!productNames.isEmpty()) {
                        row.put("productNames", productNames);
                    }
                }
                break;
            }
            case "orders": {
                Object orderId = row.get("id");
                Map<String, Object> customer = lookup.byId("customers", row.get("customer_id"));
                if (customer != null) {
                    putField(row, "customerName", customer.get("name"));
                    putField(row, "email", customer.get("email"));
                    putField(row, "phone", customer.get("phone"));
                    putField(row, "city", customer.get("city"));
                }
                putField(row, "couponCode", lookup.field("coupons", row.get("coupon_id"), "code"));

                List<Map<String, Object>> enrichedItems = new ArrayList<>();
                List<String> productNames = new ArrayList<>();
                for (Map<String, Object> item : lookup.itemsForOrder(orderId)) {
                    Map<String, Object> it = new LinkedHashMap<>();
                    Map<String, Object> prod = lookup.byId("products", item.get("product_id"));
                    if (prod != null) {
                        putField(it, "sku", prod.get("sku"));
                        putField(it, "productName", prod.get("name"));
                        if (prod.get("name") != null) {
                            productNames.add(prod.get("name").toString());
                        }
                        putField(it, "image_url", prod.get("image_url"));
                        putField(it, "description", prod.get("description"));
                        putField(it, "stock", prod.get("stock"));
                        putField(it, "active", prod.get("active"));
                        putField(it, "updated_at", prod.get("updated_at"));
                        putField(it, "categoryName", lookup.field("categories", prod.get("category_id"), "name"));
                        putField(it, "brandName", lookup.field("brands", prod.get("brand_id"), "name"));
                        putField(it, "supplierName", lookup.field("suppliers", prod.get("supplier_id"), "name"));
                    }
                    it.put("quantity", item.get("quantity"));
                    it.put("price", item.get("unit_price"));
                    it.put("subtotal", item.get("line_total"));
                    enrichedItems.add(it);
                }
                if (!productNames.isEmpty()) {
                    row.put("productName", String.join(", ", productNames));
                }
                row.put("items", enrichedItems);

                List<Map<String, Object>> payments = lookup.paymentsForOrder(orderId);
                if (!payments.isEmpty()) {
                    Map<String, Object> payment = payments.get(0);
                    putField(row, "paymentMethod", payment.get("method"));
                    putField(row, "paymentAmount", payment.get("amount"));
                    putField(row, "paymentStatus", payment.get("status"));
                    putField(row, "paidAt", payment.get("paid_at"));
                }
                break;
            }
            default:
                break;
        }
    }

    private static void putField(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static final class Lookup {
        private final DataStore store;
        private final boolean singleRow;
        private final Map<String, Map<Long, Map<String, Object>>> byEntity = new LinkedHashMap<>();
        private Map<Long, List<Map<String, Object>>> itemsByOrder;
        private Map<Long, List<Map<String, Object>>> paymentsByOrder;

        private Lookup(DataStore store, boolean singleRow) {
            this.store = store;
            this.singleRow = singleRow;
        }

        Map<String, Object> byId(String entity, Object rawId) {
            if (!(rawId instanceof Number n)) {
                return null;
            }
            long id = n.longValue();
            if (singleRow) {
                Map<Long, Map<String, Object>> cache = byEntity.computeIfAbsent(entity, k -> new LinkedHashMap<>());
                return cache.computeIfAbsent(id, k -> store.findById(Entities.get(entity), k).orElse(null));
            }
            Map<Long, Map<String, Object>> all = byEntity.computeIfAbsent(entity, k -> {
                Map<Long, Map<String, Object>> map = new LinkedHashMap<>();
                for (Map<String, Object> r : store.findAll(Entities.get(entity))) {
                    map.put((Long) r.get("id"), r);
                }
                return map;
            });
            return all.get(id);
        }

        Object field(String entity, Object rawId, String fieldName) {
            Map<String, Object> row = byId(entity, rawId);
            return row == null ? null : row.get(fieldName);
        }

        List<Map<String, Object>> itemsForOrder(Object rawOrderId) {
            if (!(rawOrderId instanceof Number n)) {
                return List.of();
            }
            long orderId = n.longValue();
            if (singleRow) {
                return store.findWhere(Entities.get("order_items"), "order_id", orderId);
            }
            if (itemsByOrder == null) {
                itemsByOrder = groupByOrder("order_items");
            }
            return itemsByOrder.getOrDefault(orderId, List.of());
        }

        List<Map<String, Object>> paymentsForOrder(Object rawOrderId) {
            if (!(rawOrderId instanceof Number n)) {
                return List.of();
            }
            long orderId = n.longValue();
            if (singleRow) {
                return store.findWhere(Entities.get("payments"), "order_id", orderId);
            }
            if (paymentsByOrder == null) {
                paymentsByOrder = groupByOrder("payments");
            }
            return paymentsByOrder.getOrDefault(orderId, List.of());
        }

        private Map<Long, List<Map<String, Object>>> groupByOrder(String entity) {
            Map<Long, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
            for (Map<String, Object> r : store.findAll(Entities.get(entity))) {
                Object oid = r.get("order_id");
                if (oid instanceof Number n) {
                    grouped.computeIfAbsent(n.longValue(), k -> new ArrayList<>()).add(r);
                }
            }
            return grouped;
        }
    }

    // ---- rules ----
    private void autoFill(EntityDef def, Map<String, Object> row, LocalDateTime now, boolean creating) {
        if (creating && def.field("created_at") != null && row.get("created_at") == null) {
            row.put("created_at", now);
        }
        if (def.field("updated_at") != null) {
            row.put("updated_at", now);
        }
    }

    private void check(DataStore store, EntityDef def, Map<String, Object> row, long selfId) {
        for (Field f : def.fields()) {
            Object v = row.get(f.name());
            if (f.required() && v == null) {
                throw new IllegalArgumentException(f.name() + " is required");
            }
            if (f.ref() != null && v != null
                    && store.findById(Entities.get(f.ref()), (Long) v).isEmpty()) {
                throw new IllegalArgumentException(f.name() + " refers to a " + f.ref()
                        + " record that does not exist");
            }
        }
        String unique = UNIQUE.get(def.name());
        if (unique != null) {
            for (Map<String, Object> other : store.findWhere(def, unique, row.get(unique))) {
                if (!other.get("id").equals(selfId)) {
                    throw new IllegalArgumentException(unique + " '" + row.get(unique) + "' already exists");
                }
            }
        }
        if (def.name().equals("payments")) {
            for (Map<String, Object> other : store.findWhere(def, "order_id", row.get("order_id"))) {
                if (!other.get("id").equals(selfId)) {
                    throw new IllegalArgumentException("This order already has a payment");
                }
            }
        }
        switch (def.name()) {
            case "products":
                atLeast(row, "price", 0);
                atLeast(row, "stock", 0);
                break;
            case "reviews":
                between(row, "rating", 1, 5);
                break;
            case "coupons":
                between(row, "discount_percent", 0, 100);
                break;
            case "order_items":
                atLeast(row, "quantity", 1);
                break;
            default:
                break;
        }
    }

    private static void atLeast(Map<String, Object> row, String field, int min) {
        Object v = row.get(field);
        if (v != null && new BigDecimal(v.toString()).compareTo(BigDecimal.valueOf(min)) < 0) {
            throw new IllegalArgumentException(field + " must be at least " + min);
        }
    }

    private static void between(Map<String, Object> row, String field, int min, int max) {
        Object v = row.get(field);
        if (v != null) {
            int n = ((Number) v).intValue();
            if (n < min || n > max) {
                throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
            }
        }
    }
}
